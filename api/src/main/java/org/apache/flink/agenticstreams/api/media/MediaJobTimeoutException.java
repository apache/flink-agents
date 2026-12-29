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

package org.apache.flink.agenticstreams.api.media;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.Objects;

/** The polling budget for wait elapsed before a terminal status was observed. */
@Experimental(since = ApiVersions.V1_0_0)
public final class MediaJobTimeoutException extends MediaJobException {
    private final Duration timeout;

    public MediaJobTimeoutException(
            MediaJob job, MediaJobStatus status, Duration timeout, @Nullable String message) {
        super(job, status, null, formatTimeoutMessage(job, status, timeout, message));
        this.timeout = timeout;
    }

    private static String formatTimeoutMessage(
            MediaJob job, MediaJobStatus status, Duration timeout, @Nullable String message) {
        Objects.requireNonNull(job, "job");
        Objects.requireNonNull(status, "status");
        Duration validated = AsyncJobPolling.validatePositiveDuration(timeout, "timeout");
        if (message != null) {
            return message;
        }
        return "Media job "
                + job.getJobId()
                + " timed out after "
                + validated
                + " (last status: "
                + status.getValue()
                + ")";
    }

    public Duration getTimeout() {
        return timeout;
    }
}
