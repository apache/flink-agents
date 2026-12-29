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
package org.apache.flink.agents.plan;

import org.apache.flink.agents.api.configuration.ConfigOption;
import org.apache.flink.agents.api.configuration.Configuration;
import org.apache.flink.agents.api.configuration.ConfigurationValueConverter;
import org.apache.flink.agents.api.configuration.DurationUtils;
import org.apache.flink.agents.api.logger.TraceLogOptions;
import org.apache.flink.agents.api.logger.TraceLogTarget;
import org.apache.flink.configuration.ConfigurationUtils;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** Agent configuration which stores key/value pairs. */
public class AgentConfiguration implements Configuration {
    private final Map<String, Object> confData;

    public AgentConfiguration() {
        this.confData = new HashMap<>();
    }

    /**
     * Copies configuration entries keyed by their full option names. Map and list values are
     * retained as option values; YAML key expansion belongs to the configuration loader.
     */
    public AgentConfiguration(Map<String, Object> confData) {
        this.confData = new HashMap<>();
        for (Map.Entry<String, Object> entry : confData.entrySet()) {
            this.confData.put(entry.getKey(), normalizeDurationValue(entry.getValue()));
        }
        String targetsKey = TraceLogOptions.TARGETS.getKey();
        if (this.confData.containsKey(targetsKey)) {
            this.confData.put(targetsKey, traceLogTargetConfig(this.confData.get(targetsKey)));
        }
    }

    public Map<String, Object> getConfData() {
        return confData;
    }

    @Override
    public void setString(String key, String value) {
        confData.put(key, value);
    }

    @Override
    public <T> void set(ConfigOption<T> option, T value) {
        if (TraceLogOptions.TARGETS.equals(option)) {
            confData.put(option.getKey(), traceLogTargetConfig(value));
            return;
        }
        if (value == null && option.getDefaultValue() != null) {
            return;
        }
        if (Map.class.isAssignableFrom(ConfigurationValueConverter.boxedType(option.getType()))) {
            String prefix = option.getKey() + ".";
            confData.keySet().removeIf(key -> key != null && key.startsWith(prefix));
            if (value == null) {
                confData.put(option.getKey(), null);
            } else if (!(value instanceof Map)) {
                throw new IllegalArgumentException(
                        option.getKey() + ": expected " + Map.class.getTypeName());
            } else {
                confData.put(option.getKey(), stringMap(option.getKey(), (Map<?, ?>) value));
            }
            return;
        }
        if (Duration.class.equals(option.getType())) {
            final Duration parsed;
            try {
                parsed = DurationUtils.parseValueFree(value);
            } catch (IllegalArgumentException e) {
                throw invalidDuration(option.getKey(), e);
            }
            confData.put(option.getKey(), DurationUtils.format(parsed));
            return;
        }
        confData.put(option.getKey(), value);
    }

    @Override
    @Nullable
    public String getString(String key, @Nullable String defaultValue) {
        return Optional.ofNullable(confData.get(key)).map(Object::toString).orElse(defaultValue);
    }

    @Override
    @Nullable
    public <T> T get(ConfigOption<T> option) {
        return option.validate(readValue(option));
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private <T> T readValue(ConfigOption<T> option) {
        if (TraceLogOptions.TARGETS.equals(option)) {
            return (T)
                    TraceLogTarget.parseTargets(
                            confData.getOrDefault(option.getKey(), option.getDefaultValue()));
        }
        Class<T> type = ConfigurationValueConverter.boxedType(option.getType());
        if (Map.class.isAssignableFrom(type)) {
            return (T) readMapValue(option);
        }
        Object rawValue = confData.get(option.getKey());
        if (rawValue == null) {
            return option.getDefaultValue();
        }

        try {
            return type.cast(
                    ConfigurationValueConverter.convert(
                            rawValue, type, AgentConfiguration::convertOtherValue));
        } catch (IllegalArgumentException e) {
            if (type == Duration.class) {
                throw invalidDuration(option.getKey(), e);
            }
            throw e;
        }
    }

    /**
     * Reads a Map-valued option from an explicit map value or from flattened entries stored under
     * {@code <option-key>.}. Entry values are exposed as strings.
     */
    @SuppressWarnings("unchecked")
    @Nullable
    private <T> T readMapValue(ConfigOption<T> option) {
        Object exactValue = confData.get(option.getKey());
        if (exactValue != null) {
            if (!(exactValue instanceof Map)) {
                throw new IllegalArgumentException(
                        option.getKey() + ": expected " + Map.class.getTypeName());
            }
            return (T) stringMap(option.getKey(), (Map<?, ?>) exactValue);
        }
        String prefix = option.getKey() + ".";
        Map<String, String> collected = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : confData.entrySet()) {
            String key = entry.getKey();
            if (key != null && key.startsWith(prefix)) {
                collected.put(key.substring(prefix.length()), stringValue(entry.getValue()));
            }
        }
        if (collected.isEmpty()) {
            return option.getDefaultValue();
        }
        return (T) collected;
    }

    private static Map<String, String> stringMap(String optionKey, Map<?, ?> source) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            Object key = entry.getKey();
            if (key == null) {
                throw new IllegalArgumentException(optionKey + ": map keys must not be null");
            }
            result.put(key.toString(), stringValue(entry.getValue()));
        }
        return result;
    }

    @Nullable
    private static String stringValue(@Nullable Object value) {
        return value == null ? null : value.toString();
    }

    private static Object convertOtherValue(Object rawValue, Class<?> type) {
        if (type == Boolean.class) {
            return Boolean.parseBoolean(rawValue.toString());
        }
        if (type.isEnum()) {
            try {
                return ConfigurationUtils.convertValue(rawValue, type);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "expected one of "
                                + Arrays.stream(type.getEnumConstants())
                                        .map(constant -> ((Enum<?>) constant).name())
                                        .collect(Collectors.joining(", ", "[", "]")));
            }
        }
        throw new ClassCastException(
                "Unsupported type conversion from "
                        + rawValue.getClass().getName()
                        + " to "
                        + type.getName());
    }

    private static Object normalizeDurationValue(Object value) {
        if (value instanceof Duration) {
            return DurationUtils.format(DurationUtils.parseValueFree(value));
        }
        return value;
    }

    private static IllegalArgumentException invalidDuration(
            String key, IllegalArgumentException cause) {
        return new IllegalArgumentException(
                "Invalid duration for '" + key + "': " + cause.getMessage());
    }

    private static List<Map<String, Object>> traceLogTargetConfig(Object value) {
        return TraceLogTarget.parseTargets(value).stream()
                .map(TraceLogTarget::toConfig)
                .collect(Collectors.toList());
    }
}
