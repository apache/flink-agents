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
import org.apache.flink.agenticstreams.api.tools.ToolResponse;

import javax.annotation.Nullable;

/**
 * Mutable context for a single tool call. Each operation returns this context. Hooks must return
 * the context they receive.
 */
@Experimental(since = ApiVersions.V1_0_0)
public interface ToolHookContext extends HookContext {
    ToolCallRequest getRequest();

    @Nullable
    ToolResponse getResult();

    /** Replace all arguments before execution, preserving the target tool. */
    ToolHookContext replaceArguments(ToolParameters arguments);

    /** Supply a result before execution or replace the current result. */
    ToolHookContext setResult(ToolResponse result);

    /** Reject the call before a result is set. No further updates are allowed. */
    ToolHookContext rejectToolCall(String reason);
}
