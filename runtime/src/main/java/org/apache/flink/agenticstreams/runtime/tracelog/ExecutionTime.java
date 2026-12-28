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

package org.apache.flink.agenticstreams.runtime.tracelog;

import org.apache.flink.annotation.Internal;

import javax.annotation.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/** One execution boundary, sampled before delivering observations to any listener. */
@Internal
public final class ExecutionTime {
    public final String timestamp;
    @Nullable private final Long nanos;

    private ExecutionTime(String timestamp, @Nullable Long nanos) {
        this.timestamp = timestamp;
        this.nanos = nanos;
    }

    public static ExecutionTime now() {
        Instant timestamp = Instant.now();
        long nanos = System.nanoTime();
        return new ExecutionTime(timestamp.toString(), nanos);
    }

    /** An externally timed report has no corresponding local monotonic clock reading. */
    public static ExecutionTime at(String timestamp) {
        return new ExecutionTime(timestamp, null);
    }

    @Nullable
    public Double millisSince(@Nullable ExecutionTime start) {
        if (start == null) {
            return null;
        }
        if (nanos != null && start.nanos != null) {
            return (nanos - start.nanos) / 1_000_000.0;
        }
        try {
            Duration duration =
                    Duration.between(Instant.parse(start.timestamp), Instant.parse(timestamp));
            return duration.isNegative()
                    ? null
                    : duration.getSeconds() * 1000.0 + duration.getNano() / 1_000_000.0;
        } catch (DateTimeParseException ignored) {
            // A malformed occurrence time cannot supply a latency sample.
            return null;
        }
    }
}
