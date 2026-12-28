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

package org.apache.flink.agenticstreams.plan.serializer;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import org.apache.flink.agenticstreams.plan.Function;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.PythonFunction;

import java.io.IOException;

/** Language-tagged function descriptor shared by executable plan resources. */
public final class FunctionJsonSerializer extends JsonSerializer<Function> {
    @Override
    public void serialize(Function function, JsonGenerator gen, SerializerProvider provider)
            throws IOException {
        gen.writeStartObject();
        if (function instanceof JavaFunction) {
            JavaFunction fn = (JavaFunction) function;
            gen.writeStringField("func_type", JavaFunction.class.getSimpleName());
            gen.writeStringField("qualname", fn.getQualName());
            gen.writeStringField("method_name", fn.getMethodName());
            gen.writeArrayFieldStart("parameter_types");
            for (Class<?> type : fn.getParameterTypes()) {
                gen.writeString(type.getName());
            }
            gen.writeEndArray();
        } else if (function instanceof PythonFunction) {
            PythonFunction fn = (PythonFunction) function;
            gen.writeStringField("func_type", PythonFunction.class.getSimpleName());
            gen.writeStringField("module", fn.getModule());
            gen.writeStringField("qualname", fn.getQualName());
        } else {
            throw new IOException("Unsupported function type: " + function.getClass().getName());
        }
        gen.writeEndObject();
    }
}
