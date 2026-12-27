/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.flink.agents.runtime.actionstate;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.util.StdConverter;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.context.MemoryUpdate;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.runtime.operator.ActionTask;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.core.memory.DataInputViewStreamWrapper;
import org.apache.flink.core.memory.DataOutputViewStreamWrapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Backend-agnostic serializer/deserializer for {@link ActionState}.
 *
 * <p>Uses Jackson {@link ObjectMapper} configured with polymorphic type information for the {@link
 * Event} hierarchy and a custom null-serializer for {@link ActionTask}. Both Kafka and Fluss
 * ActionStateStore backends delegate to this class for consistent serialization format.
 */
public final class ActionStateSerde {

    /**
     * Recovery-compat contract for the envelope around {@link MemoryUpdate#getValue()
     * MemoryUpdate.value}, {@link OutputEvent#getOutput() OutputEvent.output} and {@link
     * ChatResponseEvent#getStructuredOutput() ChatResponseEvent.structured_output}.
     *
     * <p>A non-null value is written on disk as {@code
     * {"serde":"kryo","version":1,"payload":<b64>}} where {@code payload} is the base64 of the
     * Flink-native (Kryo) binary of the untyped value. That binary is only guaranteed readable by
     * the same code and same Flink version that wrote it — which is all that ever happens, because
     * the durable-execution journal is checkpoint-scoped and never survives a code or Flink
     * upgrade. Bump {@code version} if the payload encoding ever changes; Kryo is pinned within a
     * Flink major release (supplied by the cluster).
     */
    private static final String ENVELOPE_SERDE = "kryo";

    private static final int ENVELOPE_VERSION = 1;
    private static final String ENVELOPE_SERDE_FIELD = "serde";
    private static final String ENVELOPE_VERSION_FIELD = "version";
    private static final String ENVELOPE_PAYLOAD_FIELD = "payload";

    private static final String STRUCTURED_OUTPUT = "structured_output";

    // The Flink-native serializer for an untyped Object resolves to Kryo
    // (GenericTypeInfo<Object> -> KryoSerializer).
    private static final TypeSerializer<Object> VALUE_SERIALIZER_TEMPLATE =
            TypeInformation.of(Object.class).createSerializer(new SerializerConfigImpl());

    // KryoSerializer is not thread-safe; only duplicate() (which is safe) is ever called on the
    // shared template, giving each thread an independent copy for serialize/deserialize. Because
    // this ThreadLocal is static, a thread's copy can retain (pin) the classes of the values it has
    // serialized for that thread's lifetime — an accepted tradeoff over rebuilding a heavy Kryo
    // instance on every call.
    private static final ThreadLocal<TypeSerializer<Object>> VALUE_SERIALIZER =
            ThreadLocal.withInitial(VALUE_SERIALIZER_TEMPLATE::duplicate);

    private static final ObjectMapper OBJECT_MAPPER = createObjectMapper();

    private ActionStateSerde() {}

    /** Serializes an {@link ActionState} to a JSON byte array. */
    public static byte[] serialize(ActionState state) {
        try {
            return OBJECT_MAPPER.writeValueAsBytes(state);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize ActionState", e);
        }
    }

    /** Deserializes an {@link ActionState} from a JSON byte array. */
    public static ActionState deserialize(byte[] data) {
        try {
            return OBJECT_MAPPER.readValue(data, ActionState.class);
        } catch (Exception e) {
            throw new RuntimeException("Failed to deserialize ActionState", e);
        }
    }

    private static ObjectMapper createObjectMapper() {
        ObjectMapper mapper = JacksonMapperFactory.builder().build();

        // Add type information for polymorphic Event deserialization
        mapper.addMixIn(Event.class, EventTypeInfoMixin.class);
        mapper.addMixIn(ChatRequestEvent.class, ChatRequestMixin.class);

        // Custom serializer for ActionTask - always serialize as null
        SimpleModule module = new SimpleModule();
        module.addSerializer(ActionTask.class, new ActionTaskSerializer());
        mapper.registerModule(module);

        // Preserve the concrete runtime type of the untyped MemoryUpdate.value across durable
        // recovery by wrapping it in a versioned Kryo envelope.
        mapper.addMixIn(MemoryUpdate.class, MemoryUpdateValueMixin.class);

        // An output payload leaves the operator without passing through user code again, so replay
        // must hand back the type the action emitted. The built-in ReAct agent forwards structured
        // chat output straight into an OutputEvent, so it needs the same treatment.
        mapper.addMixIn(OutputEvent.class, OutputEventMixin.class);
        mapper.addMixIn(ChatResponseEvent.class, ChatResponseEventMixin.class);

        return mapper;
    }

    private static byte[] kryoSerialize(Object value) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        VALUE_SERIALIZER.get().serialize(value, new DataOutputViewStreamWrapper(baos));
        return baos.toByteArray();
    }

    private static Object kryoDeserialize(byte[] bytes) throws IOException {
        return VALUE_SERIALIZER
                .get()
                .deserialize(new DataInputViewStreamWrapper(new ByteArrayInputStream(bytes)));
    }

    /**
     * A completed action can replay a chat request without rerunning the code that set its schema.
     * Tag the schema only in the journal, where the untyped attributes would otherwise turn a Class
     * into a string and an OutputSchema into a map.
     */
    abstract static class ChatRequestMixin {
        private static final String SCHEMA = "output_schema";
        private static final String KIND = "@outputSchemaKind";

        @JsonSerialize(converter = WriteAttributes.class)
        @JsonDeserialize(converter = ReadAttributes.class)
        abstract Map<String, Object> getAttributes();

        static class WriteAttributes
                extends StdConverter<Map<String, Object>, Map<String, Object>> {
            @Override
            public Map<String, Object> convert(Map<String, Object> attributes) {
                // Keep the discriminator outside the value. A raw map can have any shape.
                if (attributes.containsKey(KIND)) {
                    throw new IllegalArgumentException("Reserved chat journal attribute: " + KIND);
                }
                Object schema = attributes.get(SCHEMA);
                if (!(schema instanceof Class<?>) && !(schema instanceof OutputSchema)) {
                    return attributes;
                }
                Map<String, Object> copy = new LinkedHashMap<>(attributes);
                copy.put(KIND, schema instanceof Class<?> ? "class" : "row");
                return copy;
            }
        }

        static class ReadAttributes extends StdConverter<Map<String, Object>, Map<String, Object>> {
            @Override
            public Map<String, Object> convert(Map<String, Object> attributes) {
                Object kind = attributes.remove(KIND);
                if (kind == null) {
                    return attributes;
                }
                Object schema = attributes.get(SCHEMA);
                if ("class".equals(kind) && schema instanceof String) {
                    attributes.put(SCHEMA, OBJECT_MAPPER.convertValue(schema, Class.class));
                } else if ("row".equals(kind) && schema instanceof Map) {
                    attributes.put(SCHEMA, OBJECT_MAPPER.convertValue(schema, OutputSchema.class));
                } else {
                    throw new IllegalArgumentException("Invalid tagged chat output schema");
                }
                return attributes;
            }
        }
    }

    /** Mixin to add type information for Event hierarchy. */
    @JsonTypeInfo(
            use = JsonTypeInfo.Id.CLASS,
            include = JsonTypeInfo.As.PROPERTY,
            property = "@class")
    abstract static class EventTypeInfoMixin {
        @JsonIgnore(false)
        @JsonProperty("occurrenceId")
        abstract String getOccurrenceId();

        @JsonIgnore(false)
        @JsonProperty("occurrenceId")
        abstract void setOccurrenceId(String occurrenceId);
    }

    /** Custom serializer for ActionTask that always serializes as null. */
    static class ActionTaskSerializer extends JsonSerializer<ActionTask> {
        @Override
        public void serialize(ActionTask value, JsonGenerator gen, SerializerProvider serializers)
                throws IOException {
            gen.writeNull();
        }
    }

    /**
     * Binds the Kryo envelope (de)serializer to the {@code value} property of {@link MemoryUpdate}.
     */
    abstract static class MemoryUpdateValueMixin {
        @JsonSerialize(using = KryoValueSerializer.class)
        @JsonDeserialize(using = KryoValueDeserializer.class)
        Object value;
    }

    /** Writes a non-null value as the {@code {serde,version,payload}} envelope. */
    static class KryoValueSerializer extends JsonSerializer<Object> {
        @Override
        public void serialize(Object value, JsonGenerator gen, SerializerProvider provider)
                throws IOException {
            gen.writeStartObject();
            gen.writeStringField(ENVELOPE_SERDE_FIELD, ENVELOPE_SERDE);
            gen.writeNumberField(ENVELOPE_VERSION_FIELD, ENVELOPE_VERSION);
            gen.writeStringField(
                    ENVELOPE_PAYLOAD_FIELD,
                    Base64.getEncoder().encodeToString(kryoSerialize(value)));
            gen.writeEndObject();
        }
    }

    /** Binds the output payload envelope to the attribute values of {@link OutputEvent}. */
    abstract static class OutputEventMixin {
        @JsonCreator
        OutputEventMixin(
                @JsonProperty("id") UUID id,
                @JsonProperty("attributes")
                        @JsonDeserialize(contentUsing = KryoValueDeserializer.class)
                        Map<String, Object> attributes) {}

        @JsonSerialize(contentUsing = KryoValueSerializer.class)
        abstract Map<String, Object> getAttributes();
    }

    /** Binds the envelope to the structured output, leaving the other attributes as JSON. */
    abstract static class ChatResponseEventMixin {
        @JsonCreator
        ChatResponseEventMixin(
                @JsonProperty("id") UUID id,
                @JsonProperty("attributes")
                        @JsonDeserialize(converter = StructuredOutputReader.class)
                        Map<String, Object> attributes) {}

        @JsonSerialize(converter = StructuredOutputWriter.class)
        abstract Map<String, Object> getAttributes();
    }

    /** Marks the structured output for the envelope in a copy of the attributes. */
    static class StructuredOutputWriter
            extends StdConverter<Map<String, Object>, Map<String, Object>> {
        @Override
        public Map<String, Object> convert(Map<String, Object> attributes) {
            Map<String, Object> copy = new LinkedHashMap<>(attributes);
            copy.computeIfPresent(STRUCTURED_OUTPUT, (name, value) -> new KryoValue(value));
            return copy;
        }
    }

    /** Restores the structured output from its envelope. */
    static class StructuredOutputReader
            extends StdConverter<Map<String, Object>, Map<String, Object>> {
        @Override
        public Map<String, Object> convert(Map<String, Object> attributes) {
            attributes.computeIfPresent(
                    STRUCTURED_OUTPUT,
                    (name, value) -> OBJECT_MAPPER.convertValue(value, KryoValue.class).value);
            return attributes;
        }
    }

    /** A single attribute value written as the envelope. */
    static class KryoValue {
        @JsonValue
        @JsonSerialize(using = KryoValueSerializer.class)
        final Object value;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        KryoValue(@JsonDeserialize(using = KryoValueDeserializer.class) Object value) {
            this.value = value;
        }
    }

    /** Reads the Kryo envelope back to the concrete value and version-checks it. */
    static class KryoValueDeserializer extends JsonDeserializer<Object> {
        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            JsonNode node = ctxt.readTree(p);
            // Every non-null value this serializer writes is an envelope, and the durable journal
            // never outlives the code that wrote it (see the recovery-compat contract above), so a
            // non-envelope node is an unsupported cross-version restore rather than legacy data to
            // tolerate. Reject it instead of silently binding it to a wrong-typed stock value.
            if (!isEnvelope(node)) {
                throw new IOException(
                        "Expected a Kryo-envelope value but found: " + node.getNodeType());
            }
            int version = node.get(ENVELOPE_VERSION_FIELD).asInt();
            if (version != ENVELOPE_VERSION) {
                throw new IOException("Unsupported value envelope version: " + version);
            }
            return kryoDeserialize(
                    Base64.getDecoder().decode(node.get(ENVELOPE_PAYLOAD_FIELD).asText()));
        }

        private static boolean isEnvelope(JsonNode n) {
            return n.isObject()
                    && ENVELOPE_SERDE.equals(n.path(ENVELOPE_SERDE_FIELD).asText())
                    && n.has(ENVELOPE_VERSION_FIELD)
                    && n.path(ENVELOPE_PAYLOAD_FIELD).isTextual();
        }
    }
}
