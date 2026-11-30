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
package org.apache.flink.agents.api.configuration;

import javax.annotation.Nullable;

import java.util.Map;
import java.util.Objects;

/** A {@code ConfigOption} describes a configuration parameter. */
public class ConfigOption<T> {
    private static final Map<Class<?>, Class<?>> PRIMITIVE_WRAPPERS =
            Map.of(
                    boolean.class, Boolean.class,
                    byte.class, Byte.class,
                    short.class, Short.class,
                    int.class, Integer.class,
                    long.class, Long.class,
                    char.class, Character.class,
                    float.class, Float.class,
                    double.class, Double.class);

    private final String key;
    private final Class<T> type;
    @Nullable private final T defaultValue;
    private final boolean required;
    private final String description;
    @Nullable private final ValueConstraint<T> constraint;

    /**
     * Constructs a new configuration option.
     *
     * @param key The configuration key name
     * @param type The expected type of the configuration value
     * @param defaultValue The default value for this configuration option (can be null)
     */
    public ConfigOption(String key, Class<T> type, @Nullable T defaultValue) {
        this(key, type, defaultValue, false, "", null);
    }

    private ConfigOption(
            String key,
            Class<T> type,
            @Nullable T defaultValue,
            boolean required,
            String description,
            @Nullable ValueConstraint<T> constraint) {
        this.key = Objects.requireNonNull(key);
        this.type = Objects.requireNonNull(type);
        this.defaultValue = defaultValue;
        this.required = required;
        this.description = Objects.requireNonNull(description);
        this.constraint = constraint;
        if (constraint != null) {
            constraint.checkType(key, boxedType());
        }
        if (defaultValue != null) {
            if (required) {
                throw new IllegalArgumentException(key + ": required options cannot have defaults");
            }
            validate(defaultValue);
        }
    }

    /** Starts a declaration with the type expected after value conversion. */
    public static <T> Builder<T> builder(String key, Class<T> type) {
        return new Builder<>(key, type);
    }

    /**
     * Gets the configuration key.
     *
     * @return the key
     */
    public String getKey() {
        return key;
    }

    /**
     * Gets the expected type of the configuration value.
     *
     * @return the type
     */
    public Class<T> getType() {
        return type;
    }

    /**
     * Gets the expected type name of the configuration value.
     *
     * @return the type name
     */
    public String getTypeName() {
        return type.getTypeName();
    }

    /**
     * Gets the default value of this configuration option.
     *
     * @return the default value, or null if not set
     */
    @Nullable
    public T getDefaultValue() {
        return defaultValue;
    }

    public boolean isRequired() {
        return required;
    }

    public String getDescription() {
        return description;
    }

    @Nullable
    public ValueConstraint<T> getConstraint() {
        return constraint;
    }

    /**
     * Returns the converted value after checking its type and constraint. A null value is returned
     * for an optional option and rejected for a required option.
     */
    @Nullable
    public final T validate(@Nullable T value) {
        if (value == null) {
            if (required) {
                throw new IllegalArgumentException(key + ": required option is missing");
            }
            return null;
        }
        if (!boxedType().isInstance(value)) {
            throw new IllegalArgumentException(key + ": expected " + type.getTypeName());
        }
        if (constraint != null) {
            constraint.validate(key, value);
        }
        return value;
    }

    private Class<?> boxedType() {
        return PRIMITIVE_WRAPPERS.getOrDefault(type, type);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ConfigOption<?> that = (ConfigOption<?>) o;
        return key.equals(that.key);
    }

    @Override
    public int hashCode() {
        return key.hashCode();
    }

    @Override
    public String toString() {
        return "ConfigOption{"
                + "key='"
                + key
                + '\''
                + ", type="
                + type.getName()
                + ", defaultValue="
                + defaultValue
                + '}';
    }

    /** Builds a typed option with an optional constraint and default. */
    public static final class Builder<T> {
        private final String key;
        private final Class<T> type;
        private boolean required;
        private String description = "";
        @Nullable private T defaultValue;
        @Nullable private ValueConstraint<T> constraint;

        private Builder(String key, Class<T> type) {
            this.key = Objects.requireNonNull(key);
            this.type = Objects.requireNonNull(type);
        }

        /**
         * Requires an explicit non-null value. Required options cannot declare a non-null default.
         */
        public Builder<T> required() {
            this.required = true;
            return this;
        }

        public Builder<T> description(String description) {
            this.description = Objects.requireNonNull(description);
            return this;
        }

        public Builder<T> defaultValue(@Nullable T value) {
            this.defaultValue = value;
            return this;
        }

        /** Sets the single rule checked on non-null defaults at build time and values on read. */
        public Builder<T> constraint(ValueConstraint<T> constraint) {
            if (this.constraint != null) {
                throw new IllegalStateException(key + ": option already has a constraint");
            }
            this.constraint = Objects.requireNonNull(constraint);
            return this;
        }

        public ConfigOption<T> build() {
            return new ConfigOption<>(key, type, defaultValue, required, description, constraint);
        }
    }
}
