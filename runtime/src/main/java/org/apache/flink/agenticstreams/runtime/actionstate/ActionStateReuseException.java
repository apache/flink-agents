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
package org.apache.flink.agenticstreams.runtime.actionstate;

/**
 * Reports that stored Action state is known to be unusable: the recovery marker doesn't match the
 * backend, the records it needs are gone, or a record can't be read by this build. A store throws
 * it from {@link ActionStateStore#rebuildState(java.util.List)} after discarding any state it
 * rebuilt, and under {@code STRICT} restore wraps it in one whose message names the reuse mode.
 *
 * <p>Failures that don't show whether the records are usable, such as a timeout or a missing
 * permission, are not reported with this exception and fail the job in every reuse mode.
 */
public class ActionStateReuseException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public ActionStateReuseException(String message) {
        super(message);
    }

    public ActionStateReuseException(String message, Throwable cause) {
        super(message, cause);
    }
}
