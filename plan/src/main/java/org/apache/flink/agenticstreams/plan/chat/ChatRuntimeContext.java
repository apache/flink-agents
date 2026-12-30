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

package org.apache.flink.agenticstreams.plan.chat;

import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.DurableFuture;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;

import java.util.concurrent.Callable;

/** Runtime access to chat hooks and tool resolution in the active agent scope. */
@Internal
public interface ChatRuntimeContext {
    ChatHookChain getChatHooks(String setupName) throws Exception;

    /** Prepare on the action thread after reserving a call, skipping completed records. */
    <T> DurableFuture<T> durableExecuteAsync(
            String id, Class<T> resultClass, Callable<DurableCallable<T>> preparation);

    /** Resolve tools in the active agent scope. */
    ChatToolResolver getChatToolResolver();
}
