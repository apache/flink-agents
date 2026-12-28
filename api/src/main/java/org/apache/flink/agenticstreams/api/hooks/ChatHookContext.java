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

import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;

import javax.annotation.Nullable;

/** Mutable context for one model attempt. Return the supplied context from the hook. */
@Experimental(inProgress = true)
public interface ChatHookContext extends HookContext {
    ChatCallRequest getRequest();

    /**
     * The current response, or null before a result is supplied. Invocation metadata is read-only.
     */
    @Nullable
    ChatResult getResult();

    /** Replace the arguments before execution, keeping the setup and request constraints. */
    ChatHookContext replaceArguments(ChatCallArguments arguments);

    /**
     * Supply or replace the assistant message. A pre-hook skips the provider calls. A post-hook
     * preserves the provider's invocation metadata, including usage and finish reason.
     */
    ChatHookContext setResultMessage(ChatMessage message);

    /** Reject the request before a result is supplied. */
    ChatHookContext rejectChatCall(String reason);
}
