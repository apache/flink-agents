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

package org.apache.flink.agenticstreams.plan.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolResultUtilsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The result a sub-agent that declares a result type produces. */
    public static class Verdict {
        private boolean approved;
        private String note;
        private double score;

        public Verdict() {}

        public Verdict(boolean approved, String note, double score) {
            this.approved = approved;
            this.note = note;
            this.score = score;
        }

        public boolean isApproved() {
            return approved;
        }

        public void setApproved(boolean approved) {
            this.approved = approved;
        }

        public String getNote() {
            return note;
        }

        public void setNote(String note) {
            this.note = note;
        }

        public double getScore() {
            return score;
        }

        public void setScore(double score) {
            this.score = score;
        }
    }

    @Test
    void normalizeReducesNestedContainersToPlainMapsAndLists() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("items", List.of(1, "two"));
        raw.put("node", MAPPER.createObjectNode().put("flag", true));

        Object normalized = ToolResultUtils.normalizeAgentResult(raw);

        assertThat(normalized)
                .isInstanceOf(Map.class)
                .isEqualTo(Map.of("items", List.of(1, "two"), "node", Map.of("flag", true)));
    }

    @Test
    void normalizeKeepsScalarsAndNull() {
        assertThat(ToolResultUtils.normalizeAgentResult("done")).isEqualTo("done");
        assertThat(ToolResultUtils.normalizeAgentResult(3)).isEqualTo(3);
        assertThat(ToolResultUtils.normalizeAgentResult(null)).isNull();
    }

    @Test
    void normalizeReportsThePathOfAValueJsonCannotExpress() {
        Map<String, Object> raw = Map.of("outer", List.of(new Object()));

        assertThatThrownBy(() -> ToolResultUtils.normalizeAgentResult(raw))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("result.outer[0]")
                .hasMessageContaining("java.lang.Object");
    }

    @Test
    void normalizeRejectsNonStringMapKeys() {
        assertThatThrownBy(
                        () ->
                                ToolResultUtils.normalizeAgentResult(
                                        Collections.singletonMap(1, "one")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Map keys in sub-agent result must be strings at result");
    }

    @Test
    void normalizeRejectsNonFiniteNumbers() {
        assertThatThrownBy(
                        () ->
                                ToolResultUtils.normalizeAgentResult(
                                        Map.of("ratio", Double.POSITIVE_INFINITY)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Non-finite number in sub-agent result at result.ratio");

        assertThatThrownBy(() -> ToolResultUtils.normalizeAgentResult(Float.NaN))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Non-finite number in sub-agent result at result");
    }

    @Test
    void normalizeRejectsAPojoCarriedInsideAJsonTree() {
        JsonNode tree =
                MAPPER.createObjectNode().set("wrapped", MAPPER.getNodeFactory().pojoNode(this));

        assertThatThrownBy(() -> ToolResultUtils.normalizeAgentResult(tree))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("result.wrapped")
                .hasMessageContaining("POJONode is not supported");
    }

    @Test
    void normalizeWalksArrays() {
        Object normalized = ToolResultUtils.normalizeAgentResult(new int[] {1, 2});

        assertThat(normalized).isEqualTo(List.of(1, 2));

        assertThatThrownBy(() -> ToolResultUtils.normalizeAgentResult(new Object[] {new Object()}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("result[0]");
    }

    /**
     * A result that reaches back into itself has no finite JSON form. Walking it without tracking
     * the path taken recurses until the stack gives out, and a {@link StackOverflowError} is an
     * {@link Error}, so it slips past the {@code catch (Exception)} that turns a rejected result
     * into a failed delegation and fails the job instead. The walk must report the cycle as an
     * {@link IllegalArgumentException} while it still can.
     */
    @Test
    void normalizeRejectsACyclicResult() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("self", raw);

        assertThatThrownBy(() -> ToolResultUtils.normalizeAgentResult(raw))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("result")
                .hasMessageContaining("cycle detected");
    }

    /**
     * A value reused by two siblings is a diamond, not a cycle: each path reaches it once and ends.
     * The cycle guard tracks the path currently being walked, so a shared value off the current
     * path is still normalized rather than mistaken for a cycle.
     */
    @Test
    void normalizeAcceptsAValueReusedOutsideTheCurrentPath() {
        Map<String, Object> shared = new LinkedHashMap<>();
        shared.put("leaf", 1);
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("left", shared);
        raw.put("right", shared);

        Object normalized = ToolResultUtils.normalizeAgentResult(raw);

        assertThat(normalized)
                .isEqualTo(Map.of("left", Map.of("leaf", 1), "right", Map.of("leaf", 1)));
    }

    /**
     * A cycle-free result is normalized however deeply it is nested: a deep but finite tree still
     * has a JSON form, so depth on its own is never a reason to refuse it, and only a cycle, which
     * has no finite form, is refused. The stack is the real bound; a result too deep to walk
     * overflows and the caller folds that into a failed delegation, so the walk itself sets no
     * fixed limit on nesting.
     */
    @Test
    void normalizeAcceptsAResultNestedDeeperThanAnyFixedLimit() {
        // Deeper than a real result reaches, yet shallow enough for the stack to walk.
        int depth = 200;
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("leaf", 1);
        for (int i = 0; i < depth; i++) {
            Map<String, Object> parent = new LinkedHashMap<>();
            parent.put("next", node);
            node = parent;
        }

        Object normalized = ToolResultUtils.normalizeAgentResult(node);

        // Walk back down: every level survived and the leaf is intact at the bottom.
        Object cursor = normalized;
        for (int i = 0; i < depth; i++) {
            assertThat(cursor).isInstanceOf(Map.class);
            cursor = ((Map<?, ?>) cursor).get("next");
        }
        assertThat(cursor).isEqualTo(Map.of("leaf", 1));
    }

    /**
     * Declaring a result type is what makes a result JSON cannot express reportable: the type says
     * how to read it, and what comes out is only what the type declares.
     */
    @Test
    void aDeclaredResultTypeReadsAPojoIntoGenericForm() {
        Object normalized =
                ToolResultUtils.normalizeAgentResult(
                        new Verdict(true, "clean", 1.5), Verdict.class);

        assertThat(normalized).isEqualTo(Map.of("approved", true, "note", "clean", "score", 1.5));
    }

    @Test
    void aDeclaredResultTypeNarrowsAWiderResultToWhatItDeclares() {
        Object normalized =
                ToolResultUtils.normalizeAgentResult(
                        Map.of("approved", true, "note", "clean", "score", 1.5, "extra", 1),
                        Verdict.class);

        assertThat(normalized).isEqualTo(Map.of("approved", true, "note", "clean", "score", 1.5));
    }

    /** The undeclared path is unchanged: a POJO is still what it refuses. */
    @Test
    void anUndeclaredResultTypeStillRejectsAPojo() {
        assertThatThrownBy(
                        () -> ToolResultUtils.normalizeAgentResult(new Verdict(true, "clean", 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be JSON-compatible at result");
    }

    @Test
    void declaringObjectIsTheSameAsDeclaringNothing() {
        Map<String, Object> raw = Map.of("items", List.of(1, 2));

        assertThat(ToolResultUtils.normalizeAgentResult(raw, Object.class))
                .isEqualTo(ToolResultUtils.normalizeAgentResult(raw));
        assertThat(ToolResultUtils.normalizeAgentResult(raw, null))
                .isEqualTo(ToolResultUtils.normalizeAgentResult(raw));
    }

    /** A declared type can still render a field JSON cannot express, so the check stays. */
    @Test
    void aDeclaredResultTypeStillRejectsWhatJsonCannotExpress() {
        Map<String, Object> raw =
                Map.of("approved", true, "note", "clean", "score", Double.POSITIVE_INFINITY);

        assertThatThrownBy(() -> ToolResultUtils.normalizeAgentResult(raw, Verdict.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Non-finite number in sub-agent result at result.score");
    }

    @Test
    void chatMessageContentSerializesContainersAndStringifiesScalars() throws Exception {
        assertThat(ToolResultUtils.toChatMessageContent(null)).isEqualTo("null");
        assertThat(ToolResultUtils.toChatMessageContent("done")).isEqualTo("done");
        assertThat(ToolResultUtils.toChatMessageContent(7)).isEqualTo("7");
        assertThat(ToolResultUtils.toChatMessageContent(Map.of("a", 1))).isEqualTo("{\"a\":1}");
        assertThat(ToolResultUtils.toChatMessageContent(List.of(1, 2))).isEqualTo("[1,2]");
        assertThat(ToolResultUtils.toChatMessageContent(new int[] {1, 2})).isEqualTo("[1,2]");
        assertThat(ToolResultUtils.toChatMessageContent(MAPPER.createObjectNode().put("a", 1)))
                .isEqualTo("{\"a\":1}");
    }

    @Test
    void chatMessageContentKeepsNonAsciiTextInContainers() throws Exception {
        assertThat(ToolResultUtils.toChatMessageContent(Map.of("city", "北京")))
                .isEqualTo("{\"city\":\"北京\"}");
        assertThat(ToolResultUtils.toChatMessageContent(List.of("café"))).isEqualTo("[\"café\"]");
    }

    @Test
    void normalizesOrdinaryToolReturnsWithoutSerializingExplicitResponses() {
        ToolResponse response =
                ToolResponse.text("visible")
                        .withMetadata(Map.of("binary", new byte[] {(byte) 0xff}));
        assertThat(ToolResultUtils.toToolResponse(response)).isSameAs(response);
        assertThat(ToolResultUtils.toToolResponse(Map.of("answer", 42)).getText())
                .isEqualTo("{\"answer\":42}");
        assertThat(ToolResultUtils.toToolResponse("hello").getText()).isEqualTo("hello");
        assertThat(ToolResultUtils.toToolResponse(null).getText()).isEqualTo("null");
        assertThat(ToolResultUtils.toToolResponse(false).getText()).isEqualTo("false");
        assertThat(ToolResultUtils.toToolResponse(new byte[] {(byte) 0xff}).getText())
                .isEqualTo("\"/w==\"");
        assertThat(ToolResultUtils.toToolResponse(new byte[] {}).getText()).isEqualTo("\"\"");
        assertThat(
                        ToolResultUtils.toToolResponse(
                                        Map.of(
                                                "data",
                                                List.of(
                                                        new byte[] {(byte) 0xff},
                                                        new byte[] {0, 1})))
                                .getText())
                .isEqualTo("{\"data\":[\"/w==\",\"AAE=\"]}");
    }

    @Test
    void fallsBackToStringWhenJsonSerializationFails() {
        assertThat(ToolResultUtils.toToolResponse(LocalDate.of(2026, 1, 1)).getText())
                .isEqualTo("2026-01-01");
        Object result =
                new Object() {
                    @Override
                    public String toString() {
                        return "custom result";
                    }
                };
        assertThat(ToolResultUtils.toToolResponse(result).getText()).isEqualTo("custom result");
    }

    @Test
    void propagatesStringConversionFailure() {
        RuntimeException failure = new IllegalStateException("Cannot render tool result");
        Object result =
                new Object() {
                    @Override
                    public String toString() {
                        throw failure;
                    }
                };
        assertThatThrownBy(() -> ToolResultUtils.toToolResponse(result)).isSameAs(failure);
    }
}
