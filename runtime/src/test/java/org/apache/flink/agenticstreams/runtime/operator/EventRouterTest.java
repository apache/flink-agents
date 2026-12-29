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
package org.apache.flink.agenticstreams.runtime.operator;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventContext;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.listener.EventListener;
import org.apache.flink.agenticstreams.api.logger.TraceLogLevel;
import org.apache.flink.agenticstreams.api.logger.TraceLogger;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.metrics.BuiltInMetrics;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.operator.queue.SegmentedQueue;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agenticstreams.runtime.tracelog.TraceLogWriter;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.streaming.api.watermark.Watermark;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Contract tests for {@link EventRouter}. */
class EventRouterTest {

    @Test
    void wrapToInputEventReturnsJavaInputEventForJavaInput() throws Exception {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router = new EventRouter<>(plan, /* inputIsJava */ true);

        Event event = router.wrapToInputEvent(42L, /* pythonActionExecutor */ null);

        assertThat(event).isInstanceOf(InputEvent.class);
        assertThat(((InputEvent) event).getInput()).isEqualTo(42L);
    }

    @Test
    void getActionsTriggeredByReturnsActionsForJavaEventClass() throws Exception {
        Action action = TestActions.noopAction();
        Map<String, Action> actions = Map.of(action.getName(), action);
        Map<String, List<Action>> byEvent = Map.of(InputEvent.EVENT_TYPE, List.of(action));
        AgentPlan plan = new AgentPlan(actions);

        EventRouter<Long, Object> router = new EventRouter<>(plan, /* inputIsJava */ true);

        List<Action> triggered = router.getActionsTriggeredBy(new InputEvent(0L));

        assertThat(triggered).containsExactly(action);
    }

    /**
     * Verifies {@code notifyEventProcessed} dispatches {@code onEventProcessed} to every registered
     * {@link EventListener} with the same {@link EventContext} and event payload.
     */
    @Test
    void notifyEventProcessedDispatchesListenersRecordsAndMetrics() throws Exception {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        TraceLogger mockLogger = mock(TraceLogger.class);
        EventRouter<Long, Object> router =
                new EventRouter<>(plan, /* inputIsJava */ true, mockLogger);

        EventListener listener1 = mock(EventListener.class);
        EventListener listener2 = mock(EventListener.class);
        router.addEventListener(listener1);
        router.addEventListener(listener2);

        BuiltInMetrics spyMetrics = spy(makeMetrics());
        router.open(spyMetrics);

        InputEvent inputEvent = new InputEvent(7L);
        TraceContext producerContext =
                TraceContext.forAction(
                        TraceContext.forAgentRun(
                                "run-1", "business-key", "test-agent", "attempt-1", Map.of()),
                        "producer-action",
                        "upstream-event");
        TraceContext eventTraceContext =
                TraceContext.forEvent(
                        producerContext,
                        inputEvent.getType(),
                        inputEvent.getId().toString(),
                        "upstream-event",
                        "producer-action");
        router.notifyEventProcessed(inputEvent, eventTraceContext);

        ArgumentCaptor<TraceRecord> logRecord = ArgumentCaptor.forClass(TraceRecord.class);
        ArgumentCaptor<EventContext> listener1Context = ArgumentCaptor.forClass(EventContext.class);
        ArgumentCaptor<EventContext> listener2Context = ArgumentCaptor.forClass(EventContext.class);
        verify(mockLogger).append(logRecord.capture(), eq(TraceLogLevel.STANDARD));
        verify(listener1).onEventProcessed(listener1Context.capture(), eq(inputEvent));
        verify(listener2).onEventProcessed(listener2Context.capture(), eq(inputEvent));
        assertThat(logRecord.getValue().getContext()).isSameAs(eventTraceContext);
        assertThat(logRecord.getValue().getAttributes()).isEqualTo(inputEvent.getAttributes());
        assertThat(listener1Context.getValue().getEventType()).isEqualTo(InputEvent.EVENT_TYPE);
        assertThat(listener2Context.getValue()).isSameAs(listener1Context.getValue());
        InOrder ordered = inOrder(mockLogger);
        ordered.verify(mockLogger).append(logRecord.getValue(), TraceLogLevel.STANDARD);
        ordered.verify(mockLogger).flush();
        verify(spyMetrics).markEventProcessed();
    }

    @Test
    void notifyEventProcessedIgnoresTraceLogWriteFailure() throws Exception {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        TraceLogger mockLogger = mock(TraceLogger.class);
        EventRouter<Long, Object> router =
                new EventRouter<>(plan, /* inputIsJava */ true, mockLogger);
        EventListener listener = mock(EventListener.class);
        router.addEventListener(listener);
        BuiltInMetrics spyMetrics = spy(makeMetrics());
        router.open(spyMetrics);

        InputEvent inputEvent = new InputEvent(3L);
        TraceContext eventTraceContext =
                TraceContext.forEvent(
                        TraceContext.forAgentRun(
                                "run-1", "business-key", "test-agent", "attempt-1", Map.of()),
                        inputEvent.getType(),
                        inputEvent.getId().toString(),
                        null,
                        null);
        doThrow(new RuntimeException("log failed"))
                .when(mockLogger)
                .append(any(TraceRecord.class), any(TraceLogLevel.class));

        assertThatCode(() -> router.notifyEventProcessed(inputEvent, eventTraceContext))
                .doesNotThrowAnyException();
        verify(listener).onEventProcessed(any(EventContext.class), eq(inputEvent));
        verify(spyMetrics).markEventProcessed();
    }

    /**
     * Verifies watermarks are drained in arrival order — even when the keys ahead of them finish
     * out-of-order. The {@link SegmentedQueue} closes a segment when a watermark is added, so the
     * sequence {@code addKey(k1), addKey(k2), addWatermark(WM1), addKey(k3), addWatermark(WM2)}
     * forms two segments: {@code [{k1,k2} | WM1]} then {@code [{k3} | WM2]}. Even if {@code k2}
     * finishes before {@code k1} and {@code k3} finishes before either, the emitted order must be
     * {@code [WM1, WM2]}.
     */
    @Test
    void pollEligibleWatermarkPreservesArrivalOrder() throws Exception {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router = new EventRouter<>(plan, /* inputIsJava */ true);
        router.open(makeMetrics());

        SegmentedQueue queue = router.getKeySegmentQueue();
        Watermark wm1 = new Watermark(100L);
        Watermark wm2 = new Watermark(200L);

        queue.addKeyToLastSegment("k1");
        queue.addKeyToLastSegment("k2");
        queue.addWatermark(wm1);
        queue.addKeyToLastSegment("k3");
        queue.addWatermark(wm2);

        // Finish keys out of arrival order.
        queue.removeKey("k2");
        queue.removeKey("k3");
        queue.removeKey("k1");

        assertThat(router.pollEligibleWatermark()).isEqualTo(wm1);
        assertThat(router.pollEligibleWatermark()).isEqualTo(wm2);
        assertThat(router.pollEligibleWatermark()).isNull();
    }

    /**
     * Verifies a watermark stays buffered while its preceding segment still has an in-flight key,
     * and is emitted only after the segment drains.
     */
    @Test
    void pollEligibleWatermarkBlocksWhileSegmentHasKeys() throws Exception {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router = new EventRouter<>(plan, /* inputIsJava */ true);
        router.open(makeMetrics());

        SegmentedQueue queue = router.getKeySegmentQueue();
        Watermark wm1 = new Watermark(100L);

        queue.addKeyToLastSegment("k1");
        queue.addWatermark(wm1);

        // k1 is still in flight, so wm1 must be held back.
        assertThat(router.pollEligibleWatermark()).isNull();
        queue.removeKey("k1");
        assertThat(router.pollEligibleWatermark()).isEqualTo(wm1);
    }

    /** Java pipeline + typed OutputEvent — raw payload, no PythonActionExecutor. */
    @Test
    void getOutputFromOutputEventReturnsRawPayloadForTypedOutputEventOnJavaPipeline() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router = new EventRouter<>(plan, /* inputIsJava */ true);
        PythonActionExecutor mockPython = mock(PythonActionExecutor.class);

        Object output = router.getOutputFromOutputEvent(new OutputEvent(42L), mockPython);

        assertThat(output).isEqualTo(42L);
        verify(mockPython, never()).getOutputFromOutputEvent(any());
    }

    /**
     * Java pipeline + unified Event with {@code _output_event} type (e.g. a Python action body
     * emitted it on a Java pipeline) — reconstruct via {@link OutputEvent#fromEvent(Event)}, never
     * round-trip through {@link PythonActionExecutor}.
     */
    @Test
    void getOutputFromOutputEventReturnsRawPayloadForUnifiedEventOnJavaPipeline() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router = new EventRouter<>(plan, /* inputIsJava */ true);
        PythonActionExecutor mockPython = mock(PythonActionExecutor.class);

        Map<String, Object> attrs = new HashMap<>();
        attrs.put("output", 84L);
        Event unified = new Event(OutputEvent.EVENT_TYPE, attrs);

        Object output = router.getOutputFromOutputEvent(unified, mockPython);

        assertThat(output).isEqualTo(84L);
        verify(mockPython, never()).getOutputFromOutputEvent(any());
    }

    /** Python pipeline — re-encode through PythonActionExecutor for the cloudpickle bytes. */
    @Test
    void getOutputFromOutputEventRoundsTripsThroughPythonOnPythonPipeline() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router = new EventRouter<>(plan, /* inputIsJava */ false);
        PythonActionExecutor mockPython = mock(PythonActionExecutor.class);
        byte[] pickled = new byte[] {1, 2, 3};
        when(mockPython.getOutputFromOutputEvent(any())).thenReturn(pickled);

        Object output = router.getOutputFromOutputEvent(new OutputEvent(42L), mockPython);

        assertThat(output).isEqualTo(pickled);
        verify(mockPython).getOutputFromOutputEvent(any());
    }

    @Test
    void explicitByteOutputUsesTypedConversionInsteadOfPickle() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, byte[]> router =
                new EventRouter<>(
                        plan, false, mock(TraceLogWriter.class), TypeInformation.of(byte[].class));
        PythonActionExecutor executor = mock(PythonActionExecutor.class);
        byte[] payload = new byte[] {42};

        assertThat(router.getOutputFromOutputEvent(new OutputEvent(payload), executor))
                .isEqualTo(payload);
        verifyNoInteractions(executor);
    }

    @Test
    void typedOutputConvertsDecodedPayloadWithoutCallingPython() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Row> router =
                new EventRouter<>(
                        plan,
                        false,
                        mock(TraceLogWriter.class),
                        Types.ROW_NAMED(new String[] {"value"}, Types.LONG));
        PythonActionExecutor executor = mock(PythonActionExecutor.class);

        assertThat(router.getOutputFromOutputEvent(new OutputEvent(Map.of("value", 42)), executor))
                .isEqualTo(Row.of(42L));
        verifyNoInteractions(executor);
    }

    /** Java pipeline — an output matching the declared type, including a subtype, passes. */
    @Test
    void getOutputFromOutputEventAcceptsOutputMatchingDeclaredType() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router =
                typedRouter(plan, /* inputIsJava */ true, TypeInformation.of(Number.class));
        PythonActionExecutor mockPython = mock(PythonActionExecutor.class);

        assertThat(router.getOutputFromOutputEvent(new OutputEvent(42L), mockPython))
                .isEqualTo(42L);
        assertThat(router.getOutputFromOutputEvent(new OutputEvent(null), mockPython)).isNull();
    }

    /** Java pipeline — an output not matching the declared type fails with a clear message. */
    @Test
    void getOutputFromOutputEventRejectsOutputNotMatchingDeclaredType() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router =
                typedRouter(plan, /* inputIsJava */ true, TypeInformation.of(String.class));
        PythonActionExecutor mockPython = mock(PythonActionExecutor.class);

        assertThatThrownBy(() -> router.getOutputFromOutputEvent(new OutputEvent(42L), mockPython))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(Long.class.getName())
                .hasMessageContaining(String.class.getName());
    }

    /** {@code Object} as the declared type keeps outputs unrestricted. */
    @Test
    void getOutputFromOutputEventSkipsCheckForObjectOutputType() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router =
                typedRouter(plan, /* inputIsJava */ true, TypeInformation.of(Object.class));
        PythonActionExecutor mockPython = mock(PythonActionExecutor.class);

        assertThat(router.getOutputFromOutputEvent(new OutputEvent("text"), mockPython))
                .isEqualTo("text");
    }

    /**
     * Python pipeline — a declared type converts the payload instead of applying the Java class
     * check, which would reject an {@code Integer} against a declared {@code Long}.
     */
    @Test
    void getOutputFromOutputEventConvertsInsteadOfCheckingOnPythonPipeline() {
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        EventRouter<Long, Object> router = typedRouter(plan, /* inputIsJava */ false, Types.LONG);
        PythonActionExecutor executor = mock(PythonActionExecutor.class);

        assertThat(router.getOutputFromOutputEvent(new OutputEvent(42), executor)).isEqualTo(42L);
        verifyNoInteractions(executor);
    }

    private static EventRouter<Long, Object> typedRouter(
            AgentPlan plan, boolean inputIsJava, TypeInformation<?> declaredOutputType) {
        return new EventRouter<>(
                plan, inputIsJava, TraceLogWriter.create(plan), declaredOutputType);
    }

    private static BuiltInMetrics makeMetrics() {
        FlinkAgentsMetricGroupImpl metricGroup =
                mock(FlinkAgentsMetricGroupImpl.class, RETURNS_DEEP_STUBS);
        AgentPlan plan = new AgentPlan(new HashMap<>(), new HashMap<>());
        return new BuiltInMetrics(metricGroup, plan);
    }
}
