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

package org.apache.flink.agenticstreams.plan.tools.serializer;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import org.apache.flink.agenticstreams.plan.serializer.FunctionJsonSerializer;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;

import java.io.IOException;

/**
 * Custom serializer for {@link FunctionTool} that handles the serialization of the metadata and
 * function.
 */
public class FunctionToolJsonSerializer extends StdSerializer<FunctionTool> {
    private static final FunctionJsonSerializer FUNCTION_SERIALIZER = new FunctionJsonSerializer();

    public FunctionToolJsonSerializer() {
        super(FunctionTool.class);
    }

    @Override
    public void serialize(
            FunctionTool tool, JsonGenerator jsonGenerator, SerializerProvider serializerProvider)
            throws IOException {
        jsonGenerator.writeStartObject();

        jsonGenerator.writeObjectField("metadata", tool.getMetadata());
        jsonGenerator.writeObjectField("injected_args", tool.getInjectedArgs());

        jsonGenerator.writeFieldName("function");
        FUNCTION_SERIALIZER.serialize(tool.getFunction(), jsonGenerator, serializerProvider);
        jsonGenerator.writeEndObject();
    }
}
