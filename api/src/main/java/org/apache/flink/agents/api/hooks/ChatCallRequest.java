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

package org.apache.flink.agents.api.hooks;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;

import javax.annotation.Nullable;

import java.util.Objects;

/** The configured model and the arguments supplied to its setup. */
@Experimental(since = ApiVersions.V1_0_0)
public interface ChatCallRequest {
    /** The configured model or deployment identifier, or null if unspecified. */
    @Nullable
    String getModelName();

    ChatCallArguments getArguments();

    static ChatCallRequest of(@Nullable String modelName, ChatCallArguments arguments) {
        if (modelName != null && modelName.isBlank()) {
            throw new IllegalArgumentException("Chat hook modelName must not be blank");
        }
        Objects.requireNonNull(arguments);
        return new ChatCallRequest() {
            @Override
            @Nullable
            public String getModelName() {
                return modelName;
            }

            @Override
            public ChatCallArguments getArguments() {
                return arguments;
            }
        };
    }
}
