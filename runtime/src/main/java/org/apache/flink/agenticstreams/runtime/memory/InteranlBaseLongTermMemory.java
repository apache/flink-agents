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
package org.apache.flink.agenticstreams.runtime.memory;

import org.apache.flink.agenticstreams.api.memory.BaseLongTermMemory;

/** Internal interface extends {@link BaseLongTermMemory} for hiding some interface to user. */
public interface InteranlBaseLongTermMemory extends BaseLongTermMemory {
    /**
     * Configures which long-term-memory operations produce observation records.
     *
     * <p>The configuration is fixed for an agent plan and should be applied once when the backend
     * is wired.
     */
    void configureObservation(
            boolean updateObservationEnabled,
            boolean getObservationEnabled,
            boolean searchObservationEnabled);

    /**
     * Switches the context for the memory operations. This allows the same memory instance to be
     * used for different key by isolating data based on the provided key.
     *
     * @param partitionKey the context key used by the long-term-memory backend
     * @param observationId the action-scoped identifier used only for observation isolation
     * @param observationSuppressed whether observation records are suppressed for this action
     */
    void switchContext(String partitionKey, String observationId, boolean observationSuppressed);

    /**
     * Drains the LTM observation records buffered for one action scope, returning them as a JSON
     * array string. Called on the mailbox thread at the action finish boundary.
     *
     * @param partitionKey the partition whose records to drain
     * @param observationId the action whose records to drain
     * @return JSON array string of drained records
     */
    String drainObservationRecordsJson(String partitionKey, String observationId);
}
