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

package org.apache.flink.agenticstreams.api.subagent;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

/** External sub-agent whose request is deferred until its handle is resolved. */
@Experimental(since = ApiVersions.V1_0_0)
public abstract class BaseDeferredSubagentSetup extends SubagentSetup {
    protected BaseDeferredSubagentSetup(ResourceDescriptor descriptor, ResourceContext context) {
        super(descriptor, context);
    }

    /**
     * Prepares execution logic for the supplied session and call IDs.
     *
     * <p>Called on the mailbox thread when the handle is first resolved; the returned call runs on
     * an async worker. Ordinary preparation exceptions are recorded as the call's failure. Report
     * service failures from the call in {@link SubagentResult}; exceptions propagate to the caller.
     *
     * <p>Recovery reuses recorded outcomes but may prepare pending calls again. Provide {@link
     * SubagentCall#reconciler()} or make the call idempotent to avoid duplicate side effects.
     */
    public abstract SubagentCall prepare(
            RunnerContext ctx, Object prompt, String sessionId, String callId);
}
