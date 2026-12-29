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
package org.apache.flink.agenticstreams.api.configuration;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;

import javax.annotation.Nullable;

/** A typed initialization parameter of a Resource. */
@Stable(since = ApiVersions.V1_0_0)
public final class ResourceOption<T> extends ConfigOption<T> {

    private ResourceOption(
            String key,
            Class<T> type,
            @Nullable T defaultValue,
            boolean required,
            String description,
            @Nullable ValueConstraint<T> constraint) {
        super(key, type, defaultValue, required, description, constraint);
    }

    public static <T> Builder<T> builder(String key, Class<T> type) {
        return new Builder<>(key, type);
    }

    /** Builds a resource option with the same value contract as a configuration option. */
    public static final class Builder<T> extends ConfigOption.Builder<T> {
        private Builder(String key, Class<T> type) {
            super(key, type);
        }

        @Override
        public Builder<T> required() {
            super.required();
            return this;
        }

        @Override
        public Builder<T> description(String description) {
            super.description(description);
            return this;
        }

        @Override
        public Builder<T> defaultValue(@Nullable T value) {
            super.defaultValue(value);
            return this;
        }

        @Override
        public Builder<T> constraint(ValueConstraint<T> constraint) {
            super.constraint(constraint);
            return this;
        }

        @Override
        public ResourceOption<T> build() {
            return new ResourceOption<>(key, type, defaultValue, required, description, constraint);
        }
    }
}
