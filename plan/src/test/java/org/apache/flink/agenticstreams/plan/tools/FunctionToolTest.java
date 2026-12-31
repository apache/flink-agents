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

package org.apache.flink.agenticstreams.plan.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.annotation.Tool;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameterInjection;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.plan.ChatFixtures;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.exceptions.UncapturableException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class FunctionToolTest {
    @Test
    void frameworkFaultEscapesTheFunctionToolConversion() throws Exception {
        FunctionTool tool = ChatFixtures.functionTool(FunctionToolTest.class, "frameworkFault");
        assertThatThrownBy(() -> tool.call(new ToolParameters(Map.of())))
                .isInstanceOf(UncapturableException.class)
                .hasRootCauseMessage("state store unavailable");
    }

    public static String frameworkFault() {
        throw UncapturableException.wrap(new IOException("state store unavailable"));
    }

    @Tool(description = "Performs basic arithmetic operations")
    public static double calculate(
            @ToolParam(name = "a") Double a,
            @ToolParam(name = "b") Double b,
            @ToolParam(name = "operation") String operation) {
        switch (operation.toLowerCase()) {
            case "add":
                return a + b;
            case "subtract":
                return a - b;
            case "multiply":
                return a * b;
            case "divide":
                if (b == 0) throw new IllegalArgumentException("Division by zero");
                return a / b;
            default:
                throw new IllegalArgumentException("Unknown operation: " + operation);
        }
    }

    @Test
    public void testToolMetadataSerializable() throws Exception {
        ToolMetadata origin =
                ChatFixtures.functionTool(
                                FunctionToolTest.class,
                                "calculate",
                                Double.class,
                                Double.class,
                                String.class)
                        .getMetadata();
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(origin);
        ToolMetadata deserialize = mapper.readValue(json, ToolMetadata.class);
        Assertions.assertEquals(origin, deserialize);
    }

    @Test
    public void testFunctionToolSerializable() throws Exception {
        Method method =
                FunctionToolTest.class.getMethod(
                        "calculate", Double.class, Double.class, String.class);
        JavaFunction javaFunction =
                new JavaFunction(
                        method.getDeclaringClass(),
                        method.getName(),
                        new Class[] {Double.class, Double.class, String.class});
        FunctionTool tool =
                FunctionTool.forResource(
                        method.getName(),
                        javaFunction,
                        Map.of(
                                "operation",
                                ToolParameterInjection.fromSensoryMemory("request.tenant_id")));
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(tool);
        FunctionTool deserialize = mapper.readValue(json, FunctionTool.class);
        Assertions.assertEquals(tool.getMetadata(), deserialize.getMetadata());
        Assertions.assertEquals(tool.getFunction(), deserialize.getFunction());
        Assertions.assertEquals(tool.getInjectedArgs(), deserialize.getInjectedArgs());
    }

    @Test
    void cancellationEscapesToolResponseConversionAndPreservesCause() throws Exception {
        FunctionTool tool =
                ChatFixtures.functionTool(FunctionToolTest.class, "failingTool", String.class);
        for (String kind :
                java.util.List.of("interrupt", "nio", "wrapped", "cancel", "marked-interrupt")) {
            try {
                RuntimeException failure =
                        Assertions.assertThrows(
                                RuntimeException.class,
                                () ->
                                        tool.call(
                                                new org.apache.flink.agenticstreams.api.tools
                                                        .ToolParameters(Map.of("kind", kind))));
                Assertions.assertTrue(
                        org.apache.flink.agenticstreams.plan.utils.CancellationUtils.isCancellation(
                                failure));
                if (kind.equals("interrupt") || kind.equals("nio")) {
                    Assertions.assertInstanceOf(
                            java.util.concurrent.CancellationException.class, failure);
                    Assertions.assertNotNull(failure.getCause());
                }
                Assertions.assertEquals(!kind.equals("cancel"), Thread.interrupted());
            } finally {
                Thread.interrupted();
            }
        }
        Assertions.assertFalse(
                tool.call(
                                new org.apache.flink.agenticstreams.api.tools.ToolParameters(
                                        Map.of("kind", "timeout")))
                        .isSuccess());
    }

    public static String failingTool(@ToolParam(name = "kind") String kind) throws Exception {
        switch (kind) {
            case "interrupt":
                throw new InterruptedException();
            case "nio":
                throw new java.nio.channels.ClosedByInterruptException();
            case "wrapped":
                throw new RuntimeException(new InterruptedException());
            case "marked-interrupt":
                throw UncapturableException.wrap(new InterruptedException());
            case "cancel":
                throw new java.util.concurrent.CancellationException();
            default:
                throw new java.net.SocketTimeoutException("timeout");
        }
    }
}
