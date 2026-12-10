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
import org.apache.flink.agents.api.chat.messages.ChatResult;

import javax.annotation.Nullable;

/**
 * Mutable context for one setup call. Return the supplied context from the hook. Post-hooks may
 * only replace the result.
 */
@Experimental(since = ApiVersions.V1_0_0)
public interface ChatHookContext extends HookContext {
    ChatCallRequest getRequest();

    @Nullable
    ChatResult getResult();

    /** Replace all arguments before calling the same setup. */
    ChatHookContext replaceArguments(ChatCallArguments arguments);

    ChatHookContext setResult(ChatResult result);

    ChatHookContext rejectChatCall(String reason);
}
