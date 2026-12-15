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

package org.apache.flink.agents.runtime.operator.planupdate;

import org.apache.flink.runtime.operators.coordination.CoordinationRequest;
import org.apache.flink.runtime.operators.coordination.CoordinationResponse;
import org.apache.flink.runtime.operators.coordination.ExternalCoordinationRequest;
import org.apache.flink.runtime.operators.coordination.ExternalCoordinationResponse;

import javax.annotation.Nullable;

import java.util.function.Function;

/** Adapts external operator coordination messages for AgentPlan updates. */
public final class ExternalCoordinationSupport {
    private ExternalCoordinationSupport() {}

    /** Returns whether this distribution and runtime support external coordination. */
    public static boolean isAvailable() {
        try {
            return CoordinationRequest.class.isAssignableFrom(ExternalCoordinationRequest.class)
                    && CoordinationResponse.class.isAssignableFrom(
                            ExternalCoordinationResponse.class);
        } catch (NoClassDefFoundError unavailable) {
            return false;
        }
    }

    /** Handles an external message and returns null for unsupported request types. */
    @Nullable
    public static CoordinationResponse handle(
            CoordinationRequest request, Function<String, String> handler) {
        if (request instanceof ExternalCoordinationRequest) {
            return new ExternalCoordinationResponse(
                    handler.apply(((ExternalCoordinationRequest) request).getPayload()));
        }
        return null;
    }
}
