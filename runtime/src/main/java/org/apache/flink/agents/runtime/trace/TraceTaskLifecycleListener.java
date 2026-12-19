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

package org.apache.flink.agents.runtime.trace;

import org.apache.flink.agents.api.trace.ExecutionReporter;
import org.apache.flink.agents.api.trace.TraceContext;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.apache.flink.agents.api.trace.TraceRecords;
import org.apache.flink.agents.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agents.runtime.operator.ActionTask;
import org.apache.flink.annotation.Internal;

import java.util.HashMap;
import java.util.Map;

/** Records Action lifecycle observations. */
@Internal
public final class TraceTaskLifecycleListener implements TaskLifecycleListener {

    private final TraceRecordSink traceRecordSink;
    private final Map<String, ExecutionTime> starts = new HashMap<>();

    public TraceTaskLifecycleListener(TraceRecordSink traceRecordSink) {
        this.traceRecordSink = traceRecordSink;
    }

    @Override
    public void onActionStarted(ActionTask task) {
        ExecutionTime start = ExecutionTime.now();
        TraceContext context = task.getTraceContext();
        starts.put(context.getExecutionId(), start);
        traceRecordSink.emit(
                task.getKey(),
                new TraceRecord(
                        context, start.timestamp, TraceRecord.Statuses.STARTED, null, null, null));
    }

    @Override
    public void onActionReused(ActionTask task) {
        traceRecordSink.emit(task.getKey(), TraceRecords.reused(task.getTraceContext()));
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
        traceRecordSink.emit(
                task.getKey(),
                new TraceRecord(
                        context,
                        end.timestamp,
                        error == null ? TraceRecord.Statuses.SUCCESS : TraceRecord.Statuses.FAILED,
                        error == null
                                ? null
                                : ExecutionReporter.ProblemCategories.ACTION_EXECUTION_FAILED,
                        end.millisSince(start),
                        error == null ? null : TraceRecords.errorAttributes(error)));
    }
}
