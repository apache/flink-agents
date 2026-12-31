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

import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.api.trace.TraceRecords;
import org.apache.flink.agenticstreams.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agenticstreams.runtime.operator.ActionTask;
import org.apache.flink.annotation.Internal;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Records Action lifecycle observations. */
@Internal
public final class TraceTaskLifecycleListener implements TaskLifecycleListener {

    private final Consumer<TraceRecord> traceRecordSink;
    private final Map<String, ExecutionTime> starts = new HashMap<>();

    public TraceTaskLifecycleListener(Consumer<TraceRecord> traceRecordSink) {
        this.traceRecordSink = traceRecordSink;
    }

    @Override
    public void onActionStarted(ActionTask task) {
        ExecutionTime start = ExecutionTime.now();
        TraceContext context = task.getTraceContext();
        starts.put(context.getExecutionId(), start);
        traceRecordSink.accept(TraceRecords.started(context, start.timestamp));
    }

    @Override
    public void onActionReused(ActionTask task) {
        traceRecordSink.accept(TraceRecords.reused(task.getTraceContext()));
    }

    @Override
    public void onActionFinished(ActionTask task) {
        finish(task, null);
    }

    @Override
    public void onActionFailed(ActionTask task, Throwable error) {
        finish(task, error);
    }

    private void finish(ActionTask task, Throwable error) {
        ExecutionTime end = ExecutionTime.now();
        TraceContext context = task.getTraceContext();
        ExecutionTime start = starts.remove(context.getExecutionId());
        if (start == null) {
            // Preparation or durable replay can fail before the Action starts.
            return;
        }
        traceRecordSink.accept(
                error == null
                        ? TraceRecords.succeeded(context, end.timestamp, end.millisSince(start))
                        : TraceRecords.failed(
                                context,
                                end.timestamp,
                                end.millisSince(start),
                                error,
                                ExecutionReporter.ProblemCategories.ACTION_EXECUTION_FAILED));
    }
}
