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

package org.apache.flink.agenticstreams.api.hooks;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;

import javax.annotation.Nullable;

import java.util.Objects;

/** The tool and the arguments supplied to it. */
@Experimental(since = ApiVersions.V1_0_0)
public interface ToolCallRequest {
    /** The tool's own name, or null for an unnamed tool. */
    @Nullable
    String getToolName();

    ToolParameters getParameters();

    static ToolCallRequest of(@Nullable String name, ToolParameters parameters) {
        Objects.requireNonNull(parameters);
        return new ToolCallRequest() {
            @Override
            @Nullable
            public String getToolName() {
                return name;
            }

            @Override
            public ToolParameters getParameters() {
                return parameters;
            }
        };
    }
}
