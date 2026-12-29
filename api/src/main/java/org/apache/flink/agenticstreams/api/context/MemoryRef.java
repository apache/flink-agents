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
package org.apache.flink.agenticstreams.api.context;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;

import java.io.IOException;
import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * A serializable, persistent reference to a specific data item in a {@link MemoryObject}. It acts
 * as a lightweight pointer, containing the path of the data, allowing for efficient passing of
 * large objects between Actions.
 */
@JsonSerialize(using = MemoryRef.Serializer.class)
@JsonDeserialize(using = MemoryRef.Deserializer.class)
@Stable(since = ApiVersions.V1_0_0)
public final class MemoryRef implements Serializable {
    private static final long serialVersionUID = 1L;

    @Internal public static final String TYPE_FIELD = "@type";
    @Internal public static final String TYPE_VALUE = "memory_ref";
    @Internal public static final String MEMORY_TYPE_FIELD = "memory_type";
    @Internal public static final String PATH_FIELD = "path";

    private final MemoryObject.MemoryType type;

    /** Absolute path from the root of the referenced memory. */
    private final String path;

    private MemoryRef(MemoryObject.MemoryType type, String path) {
        this.type = type;
        this.path = path;
    }

    /**
     * Creates a reference to the slot at {@code path} in the memory of the given type.
     *
     * @param type The memory the referenced data lives in.
     * @param path The absolute path of the data in that memory.
     * @return A new MemoryRef instance.
     * @throws IllegalArgumentException if {@code type} or {@code path} is null
     */
    public static MemoryRef create(MemoryObject.MemoryType type, String path) {
        if (type == null) {
            throw new IllegalArgumentException("MemoryRef requires a memory type.");
        }
        if (path == null) {
            throw new IllegalArgumentException("MemoryRef requires a path.");
        }
        return new MemoryRef(type, path);
    }

    /**
     * Resolves the reference using the provided RunnerContext to get the actual data.
     *
     * @param ctx The current execution context, used to access memory.
     * @return The deserialized, original data object.
     * @throws Exception if the memory cannot be accessed or the data cannot be resolved.
     */
    public MemoryObject resolve(RunnerContext ctx) throws Exception {
        if (type.equals(MemoryObject.MemoryType.SENSORY)) {
            return ctx.getSensoryMemory().get(this);
        } else if (type.equals(MemoryObject.MemoryType.SHORT_TERM)) {
            return ctx.getShortTermMemory().get(this);
        } else {
            throw new RuntimeException(String.format("Unknown memory type %s", type));
        }
    }

    public String getPath() {
        return path;
    }

    public MemoryObject.MemoryType getType() {
        return type;
    }

    /** Serializes a {@link MemoryRef} to JSON. */
    @Internal
    public static final class Serializer extends StdSerializer<MemoryRef> {

        public Serializer() {
            super(MemoryRef.class);
        }

        @Override
        public void serialize(MemoryRef value, JsonGenerator generator, SerializerProvider provider)
                throws IOException {
            Map<String, String> serialized = new LinkedHashMap<>();
            serialized.put(TYPE_FIELD, TYPE_VALUE);
            serialized.put(MEMORY_TYPE_FIELD, value.getType().name().toLowerCase(Locale.ROOT));
            serialized.put(PATH_FIELD, value.getPath());
            generator.writeObject(serialized);
        }
    }

    /** Deserializes a {@link MemoryRef} from JSON. */
    @Internal
    public static final class Deserializer extends StdDeserializer<MemoryRef> {

        public Deserializer() {
            super(MemoryRef.class);
        }

        @Override
        public MemoryRef deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            JsonNode node = parser.getCodec().readTree(parser);
            JsonNode typeNode = node.get(MEMORY_TYPE_FIELD);
            JsonNode pathNode = node.get(PATH_FIELD);
            if (typeNode == null || typeNode.isNull() || pathNode == null || pathNode.isNull()) {
                throw new IllegalArgumentException(
                        "MemoryRef JSON must contain non-null '"
                                + MEMORY_TYPE_FIELD
                                + "' and '"
                                + PATH_FIELD
                                + "' fields.");
            }
            MemoryObject.MemoryType memoryType =
                    MemoryObject.MemoryType.valueOf(typeNode.asText().toUpperCase(Locale.ROOT));
            return create(memoryType, pathNode.asText());
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        MemoryRef memoryRef = (MemoryRef) o;
        // A reference names a slot in one memory: the same path in sensory and short-term memory
        // is two different slots.
        return type == memoryRef.type && path.equals(memoryRef.path);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, path);
    }

    @Override
    public String toString() {
        return "MemoryRef{type=" + type + ", path='" + path + '\'' + '}';
    }
}
