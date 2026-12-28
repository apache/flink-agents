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
package org.apache.flink.agenticstreams.resource.test;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;

import java.util.List;
import java.util.Map;

/**
 * Action body for the YAML-declared Java MCP server e2e tests.
 *
 * <p>The agent declares {@code mcp_servers} with {@code clazz: mcp} and {@code type: java} against
 * a real FastMCP endpoint, so the discovered {@code add} tool and {@code ask_sum} prompt are served
 * by the bundled Java MCP implementation. Both the Java-driven and the Python-driven entry points
 * reference this class from YAML; it emits a {@code PASSED}/{@code FAILED: ...} status instead of
 * throwing so either driver can assert on the output record.
 *
 * <p>Checks are written as explicit {@code IllegalStateException} throws rather than JUnit
 * assertions: the Python-driven job ships this class to the Flink job classpath via the tests jar
 * alone, and no JUnit dependency rides along with it.
 */
public class JavaMCPCrossLanguageAction {

    private JavaMCPCrossLanguageAction() {}

    public static void testJavaMCP(Event event, RunnerContext ctx) {
        String status;
        try {
            Tool add = (Tool) ctx.getResource("add", ResourceType.TOOL);
            check(
                    add.getDescription().contains("Get the detailed information"),
                    "unexpected add tool description: " + add.getDescription());

            ToolResponse response = add.call(new ToolParameters(Map.of("a", 1, "b", 2)));
            check(
                    response.getText().toString().contains("3"),
                    "add(1, 2) returned: " + response.getText());
            System.out.println("[TEST] Java MCP Tools PASSED");

            Prompt askSum = (Prompt) ctx.getResource("ask_sum", ResourceType.PROMPT);
            List<ChatMessage> chatMessages =
                    askSum.formatMessages(MessageRole.USER, Map.of("a", "1", "b", "2"));
            check(chatMessages.size() == 1, "expected 1 prompt message, got " + chatMessages);
            check(
                    "Can you please calculate the sum of 1 and 2?"
                            .equals(chatMessages.get(0).getText()),
                    "unexpected prompt message: " + chatMessages.get(0).getText());
            check(
                    MessageRole.USER == chatMessages.get(0).getRole(),
                    "unexpected prompt role: " + chatMessages.get(0).getRole());

            String content = askSum.formatString(Map.of("a", "3", "b", "4"));
            // The Java MCP implementation renders formatString with a "role: " prefix while the
            // Python implementation returns the bare text; this divergence is tracked separately
            // (not part of the YAML declaration feature), so only the formatted text is asserted.
            check(
                    content.contains("Can you please calculate the sum of 3 and 4?"),
                    "unexpected formatString output: " + content);
            System.out.println("[TEST] Java MCP Prompts PASSED");

            status = "PASSED";
        } catch (Exception e) {
            status = "FAILED: " + e.getMessage();
            System.err.printf("[TEST] YAML Java MCP test FAILED: %s%n", e.getMessage());
        }
        ctx.sendEvent(new OutputEvent(status));
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
