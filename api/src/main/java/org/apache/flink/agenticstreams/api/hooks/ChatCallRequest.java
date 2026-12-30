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

package org.apache.flink.agenticstreams.api.hooks;

import org.apache.flink.agenticstreams.api.agents.OutputSchema;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.api.java.typeutils.RowTypeInfo;

import javax.annotation.Nullable;

import java.util.Objects;

import static org.apache.flink.agenticstreams.api.utils.StringValidationUtils.requireNonBlank;

/** The bound setup, request constraints and effective arguments for one model attempt. */
@Experimental(since = ApiVersions.V1_0_0)
public interface ChatCallRequest {
    /** The registered name of the chat model setup. */
    String getSetupName();

    /**
     * The requested POJO class or {@link OutputSchema}, or a read-only {@link PythonOutputSchema}
     * for a Python request. Returns null when no schema was requested.
     */
    @Nullable
    Object getOutputSchema();

    /** Whether this attempt permits tools, even if none are currently selected. */
    boolean areToolsAllowed();

    ChatCallArguments getArguments();

    static ChatCallRequest of(
            String setupName,
            ChatCallArguments arguments,
            @Nullable Object outputSchema,
            boolean toolsAllowed) {
        requireNonBlank(setupName, "setupName");
        Objects.requireNonNull(arguments);
        if (!toolsAllowed && !arguments.getToolNames().isEmpty()) {
            throw new IllegalArgumentException("Tools are disabled for this model attempt");
        }
        Object schema = copySchema(outputSchema);
        return new ChatCallRequest() {
            @Override
            public String getSetupName() {
                return setupName;
            }

            @Override
            @Nullable
            public Object getOutputSchema() {
                return copySchema(schema);
            }

            @Override
            public boolean areToolsAllowed() {
                return toolsAllowed;
            }

            @Override
            public ChatCallArguments getArguments() {
                return arguments;
            }
        };
    }

    @Nullable
    private static Object copySchema(@Nullable Object schema) {
        if (schema == null || schema instanceof Class<?> || schema instanceof PythonOutputSchema) {
            return schema;
        }
        if (!(schema instanceof OutputSchema)) {
            throw new IllegalArgumentException(
                    "Expected a POJO class, OutputSchema or PythonOutputSchema");
        }
        RowTypeInfo row = ((OutputSchema) schema).getSchema();
        return new OutputSchema(
                new RowTypeInfo(row.getFieldTypes().clone(), row.getFieldNames().clone()));
    }
}
