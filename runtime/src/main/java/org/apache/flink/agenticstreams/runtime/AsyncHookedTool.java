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

package org.apache.flink.agenticstreams.runtime;

import org.apache.flink.agenticstreams.api.context.AsyncFuture;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.hooks.ToolCallRequest;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.plan.tools.AsyncTool;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;
import org.apache.flink.agenticstreams.plan.tools.ToolCallContext;
import org.apache.flink.agenticstreams.runtime.context.AsyncFutureImpl;

import java.util.List;
import java.util.function.UnaryOperator;

/** An async view that preserves the delegate's durable boundary. */
final class AsyncHookedTool extends HookedTool implements AsyncTool {
    AsyncHookedTool(
            Tool delegate,
            List<UnaryOperator<ToolHookContext>> pre,
            List<UnaryOperator<ToolHookContext>> post) {
        super(delegate, pre, post);
    }

    @Override
    public AsyncFuture<ToolResponse> callAsync(
            RunnerContext ctx, ToolParameters params, ToolCallContext callContext)
            throws Exception {
        ToolHookContext call = before(params);
        ToolCallRequest snapshot = validateAndSnapshot(call.getRequest());
        if (call.getResult() != null) {
            return AsyncFutureImpl.completed(ctx, after(snapshot, call.getResult()));
        }
        AsyncFuture<ToolResponse> source =
                ((AsyncTool) delegate)
                        .callAsync(ctx, call.getRequest().getParameters(), callContext);
        if (snapshot == null) {
            return source;
        }
        return AsyncFutureImpl.map(ctx, source, result -> after(snapshot, result));
    }
}
