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

/** Read access to a configuration object. */
@Stable(since = ApiVersions.V1_0_0)
public interface ReadableConfiguration {
    /**
     * Returns the converted and validated value or the option's default. Returns null for an unset
     * optional option without a default.
     */
    @Nullable
    <T> T get(ConfigOption<T> option);

    /**
     * Returns the stored value as text, or the supplied default if the value is absent or null.
     * This lookup does not apply option defaults or constraints.
     */
    @Nullable
    String getString(String key, @Nullable String defaultValue);
}
