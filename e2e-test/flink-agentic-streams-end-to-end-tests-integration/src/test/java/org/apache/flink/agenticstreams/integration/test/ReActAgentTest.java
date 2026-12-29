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

package org.apache.flink.agenticstreams.integration.test;

import org.apache.flink.agenticstreams.api.AgentBuilder;
import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.agents.ReActAgent;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.integrations.chatmodels.ollama.OllamaChatModelConnection;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.api.DataTypes;
import org.apache.flink.table.api.Schema;
import org.apache.flink.table.api.Table;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.apache.flink.types.Row;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions.MODEL_MAX_RETRIES;
import static org.apache.flink.agenticstreams.integration.test.OllamaPreparationUtils.pullModel;

@Execution(ExecutionMode.SAME_THREAD)
public class ReActAgentTest {
    public static final String OLLAMA_MODEL = "qwen3.5:2b";
    private static final String SKU = "AX-104";
    private static final Set<String> STOCK_LOOKUPS = ConcurrentHashMap.newKeySet();

    private StreamExecutionEnvironment env;
    private StreamTableEnvironment tableEnv;
    private AgentBuilder inventoryInput;

    @org.apache.flink.agenticstreams.api.annotation.Tool(
            description = "Look up the current stock quantity for a product SKU.")
    public static int getStock(@ToolParam(name = "sku") String sku) {
        STOCK_LOOKUPS.add(sku);
        return SKU.equals(sku) ? 137 : 0;
    }

    @BeforeAll
    static void prepareModel() throws IOException, InterruptedException {
        pullModel(OLLAMA_MODEL);
    }

    @BeforeEach
    void setUp() throws Exception {
        STOCK_LOOKUPS.clear();
        RecordingOllamaChatModelConnection.REQUESTS.clear();
        env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        tableEnv = StreamTableEnvironment.create(env);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env, tableEnv);

        agentsEnv
                .addResource(
                        "ollama",
                        ResourceType.CHAT_MODEL_CONNECTION,
                        ResourceDescriptor.Builder.newBuilder(
                                        RecordingOllamaChatModelConnection.class.getName())
                                .addInitialArgument("host", "http://localhost:11434")
                                .addInitialArgument("timeout", 240)
                                .build())
                .addResource(
                        "getStock",
                        ResourceType.TOOL,
                        Tool.fromMethod(ReActAgentTest.class.getMethod("getStock", String.class)));
        agentsEnv.getConfig().set(MODEL_MAX_RETRIES, 3);

        Table input =
                tableEnv.fromValues(
                        DataTypes.ROW(DataTypes.FIELD("sku", DataTypes.STRING())), Row.of(SKU));
        inventoryInput =
                agentsEnv.fromTable(
                        input,
                        (KeySelector<Object, String>)
                                value -> (String) ((Row) value).getField("sku"));
    }

    @Test
    public void testReActAgent() throws Exception {
        RowTypeInfo rowType =
                new RowTypeInfo(
                        new TypeInformation[] {BasicTypeInfo.INT_TYPE_INFO},
                        new String[] {"result"});
        Schema schema = Schema.newBuilder().column("result", DataTypes.INT()).build();
        Table output = inventoryInput.apply(inventoryAgent(rowType)).toTable(schema);

        Row row = execute(tableEnv.toDataStream(output));
        Assertions.assertEquals(137, row.getField(0));
        for (RecordedRequest request : RecordingOllamaChatModelConnection.REQUESTS) {
            Assertions.assertNull(request.outputSchema, "RowTypeInfo uses prompt-based output.");
        }
    }

    @Test
    public void testReActAgentNativeStructuredOutput() throws Exception {
        DataStream<Object> output =
                inventoryInput.apply(inventoryAgent(StockResult.class)).toDataStream();
        StockResult stock = Assertions.assertInstanceOf(StockResult.class, execute(output));
        Assertions.assertEquals(137, stock.result);

        List<RecordedRequest> requests = RecordingOllamaChatModelConnection.REQUESTS;
        for (RecordedRequest request : requests) {
            if (request.outputSchema == null) {
                Assertions.assertEquals(List.of("getStock"), request.toolNames);
            } else {
                Assertions.assertSame(StockResult.class, request.outputSchema);
                Assertions.assertTrue(
                        request.toolNames.isEmpty(), "Conversion must not bind tools.");
            }
        }
        Assertions.assertSame(
                StockResult.class,
                requests.get(requests.size() - 1).outputSchema,
                "The last request must use the native schema.");
    }

    private <T> T execute(DataStream<T> output) throws Exception {
        try (CloseableIterator<T> results = output.collectAsync()) {
            env.execute();
            Assertions.assertEquals(Set.of(SKU), STOCK_LOOKUPS, "SKUs queried via getStock");
            Assertions.assertTrue(
                    RecordingOllamaChatModelConnection.REQUESTS.stream()
                            .anyMatch(
                                    request ->
                                            request.outputSchema == null && request.requestedStock),
                    "The model must request getStock during the tool loop.");
            Assertions.assertTrue(results.hasNext(), "The agent should emit the stock quantity.");
            return results.next();
        }
    }

    private static ReActAgent inventoryAgent(Object outputSchema) {
        ResourceDescriptor chatModelDescriptor =
                ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                        .addInitialArgument("connection", "ollama")
                        .addInitialArgument("model", OLLAMA_MODEL)
                        .addInitialArgument("tools", List.of("getStock"))
                        .addInitialArgument("think", false)
                        .build();

        String question = "How many units of SKU {sku} are in stock?";
        if (outputSchema instanceof RowTypeInfo) {
            question +=
                    " After the tool returns, reply with only a JSON object. For example, if the"
                            + " quantity is 42, reply with {\"result\":42}.";
        }
        List<ChatMessage> messages =
                List.of(
                        new ChatMessage(
                                MessageRole.SYSTEM,
                                "Use getStock to look up the available quantity. Return the quantity"
                                        + " from the tool in the result field."),
                        new ChatMessage(MessageRole.USER, question));
        return ReActAgent.builder(chatModelDescriptor)
                .prompt(Prompt.fromMessages(messages))
                .outputSchema(outputSchema)
                .build();
    }

    public static class StockResult {
        public int result;
    }

    static final class RecordedRequest {
        final List<String> toolNames;
        final Object outputSchema;
        final boolean requestedStock;

        RecordedRequest(List<Tool> tools, Object outputSchema, ChatResult response) {
            this.toolNames =
                    tools.stream()
                            .map(tool -> tool.getMetadata().getName())
                            .collect(Collectors.toList());
            this.outputSchema = outputSchema;
            this.requestedStock =
                    response.getToolCalls().stream()
                            .anyMatch(call -> "getStock".equals(call.getName()));
        }
    }

    /**
     * Records every request sent to Ollama, so the test can tell the native conversion request
     * apart from a prompt fallback, which never passes a schema to the connection.
     */
    public static class RecordingOllamaChatModelConnection extends OllamaChatModelConnection {
        static final List<RecordedRequest> REQUESTS =
                Collections.synchronizedList(new ArrayList<>());

        public RecordingOllamaChatModelConnection(
                ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
            ChatResult response = super.chat(messages, tools, modelParams);
            REQUESTS.add(new RecordedRequest(tools, null, response));
            return response;
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages,
                List<Tool> tools,
                Map<String, Object> modelParams,
                Object outputSchema) {
            ChatResult response = super.chat(messages, tools, modelParams, outputSchema);
            REQUESTS.add(new RecordedRequest(tools, outputSchema, response));
            return response;
        }
    }
}
