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
package org.apache.flink.agenticstreams.runtime.actionstate;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.SerializationConfig;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.ContainerSerializer;
import com.fasterxml.jackson.databind.ser.Serializers;
import com.fasterxml.jackson.databind.ser.std.CollectionSerializer;
import com.fasterxml.jackson.databind.type.CollectionType;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.utils.RuntimeIdentity;
import org.apache.flink.annotation.Internal;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.core.memory.DataOutputSerializer;
import org.apache.flink.runtime.state.KeyGroupRangeAssignment;
import org.apache.flink.util.Preconditions;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntPredicate;
import java.util.function.LongPredicate;

/** Utility class for action state related operations. */
@Internal
public final class ActionStateUtil {

    private static final JsonMapper MAPPER =
            JacksonMapperFactory.builder()
                    .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                    .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
                    .addModule(new SortedSetModule())
                    .build();
    private static final String KEY_SEPARATOR = "_";

    // Composite key layout:
    // keyGroup_seqNum_eventUUID_actionUUID_businessKeyDigest.
    //
    // The final segment contains a SHA-256 digest of the bytes produced by Flink's key serializer.
    // This preserves the typed identity used by keyed state instead of collapsing distinct keys
    // through Object.toString(), while keeping durable keys bounded in size and avoiding embedding
    // serialized business-key data directly.
    private static final int KEY_GROUP_SEGMENT = 0;
    private static final int SEQ_NUM_SEGMENT = 1;
    private static final int EVENT_UUID_SEGMENT = 2;
    private static final int ACTION_UUID_SEGMENT = 3;
    private static final int BUSINESS_KEY_IDENTITY_SEGMENT = 4;
    static final int KEY_SEGMENT_COUNT = 5;
    // Longest key prefix echoed in recovery errors: legacy keys can embed raw user key text.
    private static final int MAX_KEY_LENGTH_IN_MESSAGES = 256;

    static <K> String generateKey(
            @Nonnull K key,
            long seqNum,
            @Nonnull Action action,
            @Nonnull Event event,
            int maxParallelism,
            @Nonnull TypeSerializer<K> keySerializer)
            throws IOException {
        Preconditions.checkNotNull(key, "key cannot be null.");
        Preconditions.checkNotNull(action, "action cannot be null.");
        Preconditions.checkNotNull(event, "event cannot be null.");
        Preconditions.checkNotNull(keySerializer, "keySerializer cannot be null.");
        Preconditions.checkArgument(seqNum >= 0, "seqNum must be nonnegative but was %s.", seqNum);
        Preconditions.checkArgument(
                maxParallelism > 0,
                "maxParallelism must be positive but was %s; the store's maxParallelism must be"
                        + " set to the operator's max parallelism before writing action state.",
                maxParallelism);
        int keyGroup = KeyGroupRangeAssignment.assignToKeyGroup(key, maxParallelism);
        return String.join(
                KEY_SEPARATOR,
                String.valueOf(keyGroup),
                String.valueOf(seqNum),
                generateUUIDForEvent(event),
                generateUUIDForAction(action),
                generateBusinessKeyIdentity(key, keySerializer));
    }

    /** Returns a stable digest of a Flink key's serialized, type-preserving representation. */
    public static <K> String generateBusinessKeyIdentity(
            @Nonnull K key, @Nonnull TypeSerializer<K> keySerializer) {
        Preconditions.checkNotNull(key, "key cannot be null.");
        Preconditions.checkNotNull(keySerializer, "keySerializer cannot be null.");
        DataOutputSerializer output = new DataOutputSerializer(64);
        try {
            keySerializer.serialize(key, output);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to serialize the Flink key for durable action state", e);
        }
        return sha256Base64(output.getCopyOfBuffer());
    }

    /**
     * Parses a composite state key into its semantic fields, in the order {@code [keyGroup, seqNum,
     * eventUUID, actionUUID, businessKeyIdentity]}. Throws when {@code key} is not in the current
     * format.
     */
    public static List<String> parseKey(String key) {
        Preconditions.checkNotNull(key, "key cannot be null.");
        String[] parts = splitValidatedKey(key);
        Preconditions.checkArgument(parts != null, "Invalid key format.");
        return List.of(
                parts[KEY_GROUP_SEGMENT],
                parts[SEQ_NUM_SEGMENT],
                parts[EVENT_UUID_SEGMENT],
                parts[ACTION_UUID_SEGMENT],
                parts[BUSINESS_KEY_IDENTITY_SEGMENT]);
    }

    /**
     * Extracts the key-group from a composite state key. The key-group was computed from the
     * original typed key via {@link KeyGroupRangeAssignment#assignToKeyGroup}. Throws when {@code
     * key} is not in the current format.
     */
    public static int parseKeyGroup(String key) {
        Preconditions.checkNotNull(key, "key cannot be null.");
        String[] parts = splitValidatedKey(key);
        Preconditions.checkArgument(parts != null, "Invalid key format.");
        return Integer.parseInt(parts[KEY_GROUP_SEGMENT]);
    }

    /**
     * Returns {@code true} when {@code stateKey} is in the current format and its business-key
     * identity segment equals {@code businessKeyIdentity}. The identity occupies its own trailing
     * segment, so the comparison is exact and cannot collide with another record's numeric
     * segments.
     */
    public static boolean matchesBusinessKeyIdentity(String stateKey, String businessKeyIdentity) {
        String[] parts = splitValidatedKey(stateKey);
        return parts != null && parts[BUSINESS_KEY_IDENTITY_SEGMENT].equals(businessKeyIdentity);
    }

    /** Like {@link #matchesBusinessKeyIdentity} with an exact sequence-number segment match. */
    public static boolean matchesBusinessKeyIdentityAndSeqNum(
            String stateKey, String businessKeyIdentity, long seqNum) {
        String[] parts = splitValidatedKey(stateKey);
        return parts != null
                && parts[BUSINESS_KEY_IDENTITY_SEGMENT].equals(businessKeyIdentity)
                && parts[SEQ_NUM_SEGMENT].equals(String.valueOf(seqNum));
    }

    /**
     * Like {@link #matchesBusinessKeyIdentity} with an additional predicate over the parsed
     * sequence-number segment. Returns {@code false} for keys that cannot be attributed (not the
     * current format or an unparsable sequence number): never prune what cannot be attributed.
     */
    public static boolean matchesBusinessKeyIdentityWithSeqNum(
            String stateKey, String businessKeyIdentity, LongPredicate seqNumFilter) {
        String[] parts = splitValidatedKey(stateKey);
        if (parts == null || !parts[BUSINESS_KEY_IDENTITY_SEGMENT].equals(businessKeyIdentity)) {
            return false;
        }
        try {
            return seqNumFilter.test(Long.parseLong(parts[SEQ_NUM_SEGMENT]));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * Returns {@code true} if the composite {@code stateKey}'s key-group is accepted by the given
     * ownership filter. A {@code null} filter retains every valid key (the default for in-memory
     * and test backends).
     *
     * <p>Recovery fails for an unsupported format or invalid key field instead of silently reusing
     * or discarding durable state that cannot be attributed safely.
     */
    static boolean isKeyRetained(
            @Nullable IntPredicate ownershipFilter, String stateKey, int maxParallelism) {
        Preconditions.checkArgument(maxParallelism > 0, "maxParallelism must be positive.");
        String[] parts = splitValidatedKey(stateKey);
        if (parts == null) {
            throw new IllegalStateException(
                    "Malformed action-state key during recovery: expected five fields. Key: "
                            + describeKey(stateKey));
        }
        int keyGroup = parseCanonicalKeyGroup(parts[KEY_GROUP_SEGMENT], stateKey);
        if (keyGroup < 0 || keyGroup >= maxParallelism) {
            throw new IllegalStateException(
                    String.format(
                            "Action-state key-group %s is outside the configured range [0, %s). Key: %s",
                            keyGroup, maxParallelism, describeKey(stateKey)));
        }
        validateRecoveryFields(parts, stateKey);
        return ownershipFilter == null || ownershipFilter.test(keyGroup);
    }

    /**
     * Returns the business-key identity segment of {@code stateKey}, or {@code null} when {@code
     * stateKey} is not in the current format.
     */
    @Nullable
    public static String businessKeyIdentityOf(String stateKey) {
        Preconditions.checkNotNull(stateKey, "stateKey cannot be null.");
        String[] parts = splitValidatedKey(stateKey);
        return parts == null ? null : parts[BUSINESS_KEY_IDENTITY_SEGMENT];
    }

    /**
     * Splits and validates a composite state key. Returns its {@link #KEY_SEGMENT_COUNT} segments
     * when {@code key} has the expected segment count, or {@code null} otherwise. The split is
     * bounded so the trailing business-key identity segment is returned intact.
     */
    @Nullable
    private static String[] splitValidatedKey(String key) {
        if (key == null) {
            return null;
        }
        String[] parts = key.split(KEY_SEPARATOR, KEY_SEGMENT_COUNT);
        if (parts.length != KEY_SEGMENT_COUNT) {
            return null;
        }
        return parts;
    }

    private static int parseCanonicalKeyGroup(String encodedKeyGroup, String stateKey) {
        validateFieldLength(encodedKeyGroup, 11, "key-group", stateKey);
        try {
            int keyGroup = Integer.parseInt(encodedKeyGroup);
            if (!Integer.toString(keyGroup).equals(encodedKeyGroup)) {
                throw new NumberFormatException("noncanonical integer");
            }
            return keyGroup;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "Invalid key-group '"
                            + describeKey(encodedKeyGroup)
                            + "' in action-state key during recovery: "
                            + describeKey(stateKey),
                    e);
        }
    }

    private static void validateRecoveryFields(String[] parts, String stateKey) {
        validateSequenceNumber(parts[SEQ_NUM_SEGMENT], stateKey);
        validateUuid("event UUID", parts[EVENT_UUID_SEGMENT], stateKey);
        validateUuid("action UUID", parts[ACTION_UUID_SEGMENT], stateKey);
        validateDigest(parts[BUSINESS_KEY_IDENTITY_SEGMENT], "business-key identity", stateKey);
    }

    private static void validateSequenceNumber(String encodedSequenceNumber, String stateKey) {
        validateFieldLength(encodedSequenceNumber, 20, "sequence number", stateKey);
        try {
            long sequenceNumber = Long.parseLong(encodedSequenceNumber);
            if (sequenceNumber < 0
                    || !Long.toString(sequenceNumber).equals(encodedSequenceNumber)) {
                throw new NumberFormatException("negative or noncanonical long");
            }
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "Invalid sequence number '"
                            + describeKey(encodedSequenceNumber)
                            + "' in action-state key during recovery: "
                            + describeKey(stateKey),
                    e);
        }
    }

    private static void validateUuid(String fieldName, String encodedUuid, String stateKey) {
        validateFieldLength(encodedUuid, 36, fieldName, stateKey);
        try {
            UUID uuid = UUID.fromString(encodedUuid);
            if (!uuid.toString().equals(encodedUuid)) {
                throw new IllegalArgumentException("noncanonical UUID");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Invalid "
                            + fieldName
                            + " '"
                            + describeKey(encodedUuid)
                            + "' in action-state key during recovery: "
                            + describeKey(stateKey),
                    e);
        }
    }

    private static void validateDigest(String encodedDigest, String fieldName, String stateKey) {
        validateFieldLength(encodedDigest, 44, fieldName, stateKey);
        try {
            byte[] digest = Base64.getDecoder().decode(encodedDigest);
            if (digest.length != 32
                    || !Base64.getEncoder().encodeToString(digest).equals(encodedDigest)) {
                throw new IllegalArgumentException("not a canonical SHA-256 digest");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Invalid "
                            + fieldName
                            + " '"
                            + describeKey(encodedDigest)
                            + "' in action-state key during recovery: "
                            + describeKey(stateKey),
                    e);
        }
    }

    /** Checks length before parsing so parser exceptions also carry bounded input. */
    private static void validateFieldLength(
            String field, int maxLength, String fieldName, String stateKey) {
        if (field.length() > maxLength) {
            throw new IllegalStateException(
                    "Invalid "
                            + fieldName
                            + " '"
                            + describeKey(field)
                            + "' in action-state key during recovery: "
                            + describeKey(stateKey));
        }
    }

    /** Bounds a key or field for error messages; legacy keys can carry raw user key text. */
    private static String describeKey(@Nullable String stateKey) {
        if (stateKey == null || stateKey.length() <= MAX_KEY_LENGTH_IN_MESSAGES) {
            return String.valueOf(stateKey);
        }
        return stateKey.substring(0, MAX_KEY_LENGTH_IN_MESSAGES)
                + "... (truncated, "
                + stateKey.length()
                + " chars)";
    }

    private static String generateUUIDForEvent(Event event) throws IOException {
        // Keep content in the key to detect changed inputs during replay.
        String input =
                RuntimeIdentity.requireOccurrenceId(event)
                        + "#"
                        + MAPPER.writeValueAsString(event.getAttributes());
        return UUID.nameUUIDFromBytes(input.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String generateUUIDForAction(Action action) throws IOException {
        // Action.hashCode() folds in JavaFunction's Class[] parameterTypes, and Class.hashCode()
        // is the per-JVM identity hash — so the hash-derived UUID changes on every process
        // restart and recovery lookups can never hit. Derive from the plan-unique action name,
        // which is stable across restarts.
        return String.valueOf(
                UUID.nameUUIDFromBytes(action.getName().getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha256Base64(byte[] bytes) {
        try {
            return Base64.getEncoder()
                    .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Uses {@link SortedSetSerializer} for every {@link Set} that is written as an array. */
    private static class SortedSetModule extends SimpleModule {
        @Override
        public void setupModule(SetupContext context) {
            super.setupModule(context);
            context.addSerializers(
                    new Serializers.Base() {
                        @Override
                        public JsonSerializer<?> findCollectionSerializer(
                                SerializationConfig config,
                                CollectionType type,
                                BeanDescription beanDesc,
                                com.fasterxml.jackson.databind.jsontype.TypeSerializer
                                        elementTypeSerializer,
                                JsonSerializer<Object> elementSerializer) {
                            return Set.class.isAssignableFrom(type.getRawClass())
                                            && !hasOwnJsonForm(beanDesc)
                                    ? new SortedSetSerializer(
                                            type.getContentType(),
                                            elementTypeSerializer,
                                            elementSerializer)
                                    : null;
                        }
                    });
        }

        /** Whether the class is annotated to be written as something other than an array. */
        private static boolean hasOwnJsonForm(BeanDescription beanDesc) {
            return beanDesc.findJsonValueAccessor() != null
                    || beanDesc.findExpectedFormat(null).getShape() == JsonFormat.Shape.OBJECT;
        }
    }

    /**
     * Writes set elements in a fixed order. Equal sets can iterate differently, for example after
     * one of them was restored from the store, and must still produce the same key.
     *
     * <p>Jackson writes each element, so type information and other annotations stay in the key.
     */
    private static class SortedSetSerializer extends CollectionSerializer {
        private SortedSetSerializer(
                JavaType elementType,
                com.fasterxml.jackson.databind.jsontype.TypeSerializer elementTypeSerializer,
                JsonSerializer<Object> elementSerializer) {
            super(elementType, false, elementTypeSerializer, elementSerializer);
        }

        private SortedSetSerializer(
                SortedSetSerializer source,
                BeanProperty property,
                com.fasterxml.jackson.databind.jsontype.TypeSerializer elementTypeSerializer,
                JsonSerializer<?> elementSerializer,
                Boolean unwrapSingle) {
            super(source, property, elementTypeSerializer, elementSerializer, unwrapSingle);
        }

        @Override
        public CollectionSerializer withResolved(
                BeanProperty property,
                com.fasterxml.jackson.databind.jsontype.TypeSerializer elementTypeSerializer,
                JsonSerializer<?> elementSerializer,
                Boolean unwrapSingle) {
            return new SortedSetSerializer(
                    this, property, elementTypeSerializer, elementSerializer, unwrapSingle);
        }

        @Override
        public ContainerSerializer<?> _withValueTypeSerializer(
                com.fasterxml.jackson.databind.jsontype.TypeSerializer elementTypeSerializer) {
            return new SortedSetSerializer(
                    this, _property, elementTypeSerializer, _elementSerializer, _unwrapSingle);
        }

        @Override
        public void serializeContents(
                Collection<?> value, JsonGenerator gen, SerializerProvider provider)
                throws IOException {
            List<String> elements = new ArrayList<>(value.size());
            for (Object element : value) {
                StringWriter json = new StringWriter();
                try (JsonGenerator elementGen = MAPPER.createGenerator(json)) {
                    super.serializeContents(
                            Collections.singletonList(element), elementGen, provider);
                }
                elements.add(json.toString());
            }
            Collections.sort(elements);
            for (String element : elements) {
                gen.writeRawValue(element);
            }
        }
    }

    private ActionStateUtil() {}
}
