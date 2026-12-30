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

import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.api.common.RuntimeExecutionMode;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.api.DataTypes;
import org.apache.flink.table.api.Schema;
import org.apache.flink.table.api.Table;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.apache.flink.types.Row;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Example demonstrating how to integrate Flink Agents with Table API.
 *
 * <p>This example shows how to:
 *
 * <ul>
 *   <li>Create a Table from sample data
 *   <li>Apply an agent to process the table
 *   <li>Extract output as another Table
 *   <li>Execute the pipeline
 * </ul>
 */
public class FlinkIntegrationTest {

    /** Key selector for extracting keys from Row objects. */
    public static class RowKeySelector implements KeySelector<Object, Integer> {
        @Override
        public Integer getKey(Object value) {
            if (value instanceof Row) {
                Row row = (Row) value;
                return (Integer) row.getField(0); // Assuming first field is the ID
            }
            return 0;
        }
    }

    @Test
    public void testBatchExecutionWithMultipleKeys() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setRuntimeMode(RuntimeExecutionMode.BATCH);
        env.setParallelism(1);

        DataStream<FlinkIntegrationAgent.ItemData> inputStream =
                env.fromElements(
                        new FlinkIntegrationAgent.ItemData(1, "item1", 10.0),
                        new FlinkIntegrationAgent.ItemData(2, "item2", 20.0),
                        new FlinkIntegrationAgent.ItemData(3, "item3", 30.0),
                        new FlinkIntegrationAgent.ItemData(4, "item4", 40.0),
                        new FlinkIntegrationAgent.ItemData(5, "item5", 50.0));
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        DataStream<Object> outputStream =
                agentsEnv
                        .fromDataStream(inputStream, new FlinkIntegrationAgent.ItemKeySelector())
                        .apply(new FlinkIntegrationAgent.DataStreamAgent())
                        .toDataStream();

        try (CloseableIterator<Object> results = outputStream.collectAsync()) {
            agentsEnv.execute();

            List<Object> output = new ArrayList<>();
            results.forEachRemaining(output::add);
            Assertions.assertEquals(5, output.size());
            for (int id = 1; id <= 5; id++) {
                String itemName = "item" + id;
                Assertions.assertTrue(
                        output.stream().anyMatch(value -> value.toString().contains(itemName)),
                        "Missing output for " + itemName);
            }
        }
    }

    @Test
    public void testFromDataStreamToDataStream() throws Exception {
        // Create the execution environment
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);

        // Create input DataStream
        DataStream<FlinkIntegrationAgent.ItemData> inputStream =
                env.fromElements(
                        new FlinkIntegrationAgent.ItemData(1, "item1", 10.5),
                        new FlinkIntegrationAgent.ItemData(2, "item2", 20.0),
                        new FlinkIntegrationAgent.ItemData(3, "item3", 15.7),
                        new FlinkIntegrationAgent.ItemData(1, "item1_updated", 12.3),
                        new FlinkIntegrationAgent.ItemData(2, "item2_updated", 22.1),
                        new FlinkIntegrationAgent.ItemData(1, "item1_updated_again", 15.3));

        // Create agents execution environment
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);

        // Apply agent to the DataStream
        DataStream<Object> outputStream =
                agentsEnv
                        .fromDataStream(inputStream, new FlinkIntegrationAgent.ItemKeySelector())
                        .apply(new FlinkIntegrationAgent.DataStreamAgent())
                        .toDataStream();

        // Collect the results
        CloseableIterator<Object> results = outputStream.collectAsync();

        // Execute the pipeline
        agentsEnv.execute();

        checkResult(results, "test_from_datastream_to_datastream.txt");
    }

    @Test
    public void testFromTableToTable() throws Exception {
        // Create the execution environment
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);

        // Create the table environment
        StreamTableEnvironment tableEnv = StreamTableEnvironment.create(env);
        tableEnv.getConfig().set("table.exec.result.display.max-column-width", "100");

        // Create input table from sample data
        Table inputTable =
                tableEnv.fromValues(
                        DataTypes.ROW(
                                DataTypes.FIELD("id", DataTypes.INT()),
                                DataTypes.FIELD("name", DataTypes.STRING()),
                                DataTypes.FIELD("score", DataTypes.DOUBLE())),
                        Row.of(1, "Alice", 85.5),
                        Row.of(2, "Bob", 92.0),
                        Row.of(3, "Charlie", 78.3),
                        Row.of(1, "Alice", 87.2),
                        Row.of(2, "Bob", 94.1),
                        Row.of(1, "Alice", 90.3));

        // Create agents execution environment
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env, tableEnv);

        // Define output schema
        Schema outputSchema = Schema.newBuilder().column("f0", DataTypes.STRING()).build();

        // Apply agent to the Table
        Table outputTable =
                agentsEnv
                        .fromTable(inputTable, new RowKeySelector())
                        .apply(new FlinkIntegrationAgent.TableAgent())
                        .toTable(outputSchema);

        // Collect the results in table format
        CloseableIterator<Row> results = outputTable.execute().collect();

        checkResult(results, "test_from_table_to_table.txt");
    }

    @Test
    public void testFromDataStreamToTable() throws Exception {
        // Create the execution environment
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);

        // Create input DataStream
        DataStream<FlinkIntegrationAgent.ItemData> inputStream =
                env.fromElements(
                        new FlinkIntegrationAgent.ItemData(1, "item1", 10.5),
                        new FlinkIntegrationAgent.ItemData(2, "item2", 20.0),
                        new FlinkIntegrationAgent.ItemData(3, "item3", 15.7),
                        new FlinkIntegrationAgent.ItemData(1, "item1_updated", 12.3),
                        new FlinkIntegrationAgent.ItemData(2, "item2_updated", 22.1),
                        new FlinkIntegrationAgent.ItemData(1, "item1_updated_again", 15.3));

        // Create agents execution environment
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);

        // Define output schema
        Schema outputSchema = Schema.newBuilder().column("f0", DataTypes.STRING()).build();

        // Apply agent to the Table
        Table outputTable =
                agentsEnv
                        .fromDataStream(inputStream, new FlinkIntegrationAgent.ItemKeySelector())
                        .apply(new FlinkIntegrationAgent.DataStreamAgent())
                        .toTable(outputSchema);

        // Collect the results in table format
        CloseableIterator<Row> results = outputTable.execute().collect();

        checkResult(results, "test_from_datastream_to_table.txt");
    }

    @Test
    public void testToDataStreamWithTypeInformation() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);

        DataStream<Integer> inputStream = env.fromData(1, 2, 3);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);

        DataStream<FlinkIntegrationAgent.TypedOutput> outputStream =
                agentsEnv
                        .fromDataStream(inputStream, value -> value)
                        .apply(new FlinkIntegrationAgent.TypedOutputAgent())
                        .toDataStream(TypeInformation.of(FlinkIntegrationAgent.TypedOutput.class));

        CloseableIterator<FlinkIntegrationAgent.TypedOutput> results = outputStream.collectAsync();
        agentsEnv.execute();

        List<String> actual = new ArrayList<>();
        while (results.hasNext()) {
            actual.add(results.next().toString());
        }
        actual.sort(Comparator.naturalOrder());

        List<String> expected =
                new ArrayList<>(
                        List.of(
                                "TypedOutput{value=10, label='item-1'}",
                                "TypedOutput{value=20, label='item-2'}",
                                "TypedOutput{value=30, label='item-3'}"));
        expected.sort(Comparator.naturalOrder());

        Assertions.assertEquals(expected, actual);
    }

    @Test
    public void testToTableWithTypeInformation() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);

        DataStream<Integer> inputStream = env.fromData(1, 2, 3);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);

        Table outputTable =
                agentsEnv
                        .fromDataStream(inputStream, value -> value)
                        .apply(new FlinkIntegrationAgent.TypedOutputAgent())
                        .toTable(TypeInformation.of(FlinkIntegrationAgent.TypedOutput.class));

        // The schema is derived from the POJO type; locate columns by name.
        List<String> columns = outputTable.getResolvedSchema().getColumnNames();
        int valueIdx = columns.indexOf("value");
        int labelIdx = columns.indexOf("label");
        Assertions.assertTrue(valueIdx >= 0 && labelIdx >= 0, "expected value and label columns");

        List<String> actual = collectValueLabel(outputTable, valueIdx, labelIdx);
        Assertions.assertEquals(List.of("10:item-1", "20:item-2", "30:item-3"), actual);
    }

    @Test
    public void testToTableWithMultiColumnSchema() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);

        DataStream<Integer> inputStream = env.fromData(1, 2, 3);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);

        // A POJO output materialized into the named columns declared by the schema.
        Schema outputSchema =
                Schema.newBuilder()
                        .column("value", DataTypes.INT())
                        .column("label", DataTypes.STRING())
                        .build();

        Table outputTable =
                agentsEnv
                        .fromDataStream(inputStream, value -> value)
                        .apply(new FlinkIntegrationAgent.TypedOutputAgent())
                        .toTable(outputSchema);

        Assertions.assertEquals(
                List.of("value", "label"), outputTable.getResolvedSchema().getColumnNames());

        List<String> actual = collectValueLabel(outputTable, 0, 1);
        Assertions.assertEquals(List.of("10:item-1", "20:item-2", "30:item-3"), actual);
    }

    private List<String> collectValueLabel(Table table, int valueIdx, int labelIdx)
            throws Exception {
        List<String> actual = new ArrayList<>();
        try (CloseableIterator<Row> results = table.execute().collect()) {
            while (results.hasNext()) {
                Row row = results.next();
                actual.add(row.getField(valueIdx) + ":" + row.getField(labelIdx));
            }
        }
        actual.sort(Comparator.naturalOrder());
        return actual;
    }

    private void checkResult(CloseableIterator<?> results, String fileName) throws IOException {
        String path =
                Objects.requireNonNull(
                                getClass().getClassLoader().getResource("ground-truth/" + fileName))
                        .getPath();
        List<String> expected = Files.readAllLines(Path.of(path));
        expected.sort(Comparator.naturalOrder());

        List<String> actual = new ArrayList<>();
        while (results.hasNext()) {
            actual.add(results.next().toString());
        }
        actual.sort(Comparator.naturalOrder());

        Assertions.assertEquals(
                expected.size(), actual.size(), "Output messages count is not same as expected");
        for (int i = 0; i < expected.size(); i++) {
            Assertions.assertEquals(expected.get(i), actual.get(i));
        }
    }
}
