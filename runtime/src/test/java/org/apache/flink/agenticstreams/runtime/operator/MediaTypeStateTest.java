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
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.chat.messages.AudioBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.media.ImageGenerationRequest;
import org.apache.flink.agenticstreams.api.media.MediaJob;
import org.apache.flink.agenticstreams.api.media.MediaJobState;
import org.apache.flink.agenticstreams.api.media.MediaJobStatus;
import org.apache.flink.agenticstreams.api.media.MediaResult;
import org.apache.flink.agenticstreams.api.media.SpeechSynthesisRequest;
import org.apache.flink.agenticstreams.api.media.TranscriptionRequest;
import org.apache.flink.agenticstreams.api.media.VideoGenerationRequest;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.runtime.checkpoint.OperatorSubtaskState;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks that media values in a queued task can be read back from keyed state. */
class MediaTypeStateTest {

    private static final ImageBlock IMAGE =
            ImageBlock.fromUrl("image/png", "https://example.com/a.png");
    private static final AudioBlock AUDIO =
            AudioBlock.fromUrl("audio/wav", "https://example.com/a.wav");
    private static final Map<String, Object> PARAMS = Map.of("size", "small");

    public static void handle(Event event, RunnerContext context) {}

    static Stream<Arguments> mediaValues() {
        MediaResult<ImageBlock> result =
                new MediaResult<>(
                        List.of(IMAGE), 5L, Map.of("images", 1), "req", Map.of("seed", 7));
        MediaJob job = new MediaJob("job", 1L, null);
        return Stream.of(
                        result,
                        new MediaResult<>(List.of(), null, null, null, null),
                        new MediaJobState<>(job, MediaJobStatus.SUCCEEDED, result, null, null),
                        ImageGenerationRequest.of("cat"),
                        ImageGenerationRequest.builder("cat")
                                .images(List.of(IMAGE))
                                .modelParameters(PARAMS)
                                .build(),
                        VideoGenerationRequest.of("cat"),
                        VideoGenerationRequest.builder("cat")
                                .media(List.of(IMAGE))
                                .modelParameters(PARAMS)
                                .build(),
                        SpeechSynthesisRequest.of("hi"),
                        SpeechSynthesisRequest.builder("hi").modelParameters(PARAMS).build(),
                        TranscriptionRequest.of(AUDIO),
                        TranscriptionRequest.builder(AUDIO).modelParameters(PARAMS).build())
                .flatMap(value -> Stream.of(Arguments.of(false, value), Arguments.of(true, value)));
    }

    @ParameterizedTest(name = "rocksDb={0}, {1}")
    @MethodSource("mediaValues")
    void queuedMediaValueSurvivesPollAndRestore(boolean rocksDb, Object value) throws Exception {
        Action action =
                new Action(
                        "handle",
                        new JavaFunction(
                                MediaTypeStateTest.class,
                                "handle",
                                new Class<?>[] {Event.class, RunnerContext.class}),
                        List.of(InputEvent.EVENT_TYPE));
        AgentPlan plan = new AgentPlan(Map.of(action.getName(), action));
        // Keep the restored task in the queue so that the test can read it.
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, false);

        OperatorSubtaskState snapshot;
        try (var harness = harness(plan, rocksDb)) {
            harness.open();
            OperatorStateManager state = stateManager(harness);
            state.addActionTask(new JavaActionTask("k", new InputEvent(value), action, 1L));
            snapshot = harness.snapshot(1L, 1L);
            assertThat(polledInput(state)).isEqualTo(value);
        }
        try (var harness = harness(plan, rocksDb)) {
            harness.initializeState(snapshot);
            harness.open();
            assertThat(polledInput(stateManager(harness))).isEqualTo(value);
        }
    }

    private static Object polledInput(OperatorStateManager state) throws Exception {
        return InputEvent.fromEvent(state.pollNextActionTask().getEvent()).getInput();
    }

    private static OperatorStateManager stateManager(
            KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness) {
        var operator = (ActionExecutionOperator<String, Object>) harness.getOperator();
        operator.setCurrentKey("k");
        return operator.getOperatorStateManager();
    }

    private static KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness(
            AgentPlan plan, boolean rocksDb) throws Exception {
        var harness =
                new KeyedOneInputStreamOperatorTestHarness<String, String, Object>(
                        new ActionExecutionOperatorFactory<>(plan, true),
                        (KeySelector<String, String>) value -> value,
                        TypeInformation.of(String.class));
        harness.setStateBackend(
                rocksDb ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
        return harness;
    }
}
