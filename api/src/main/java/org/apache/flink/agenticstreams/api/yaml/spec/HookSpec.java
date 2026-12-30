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

package org.apache.flink.agenticstreams.api.yaml.spec;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.hooks.HookContext;
import org.apache.flink.agenticstreams.api.yaml.Language;

import java.util.List;

/** Named hook function reference. Java methods may declare a specialized context parameter. */
@Internal
public final class HookSpec {
    private final String name;
    private final String function;
    private final Language type;
    private final List<String> parameterTypes;

    @JsonCreator
    public HookSpec(
            @JsonProperty(value = "name", required = true) String name,
            @JsonProperty(value = "function", required = true) String function,
            @JsonProperty("type") Language type,
            @JsonProperty("parameter_types")
                    @JsonSetter(nulls = Nulls.SET, contentNulls = Nulls.FAIL)
                    List<String> parameterTypes) {
        if (parameterTypes != null && (type != Language.JAVA || parameterTypes.size() != 1)) {
            throw new IllegalArgumentException(
                    "Only a Java hook accepts parameter_types, with one context class");
        }
        this.name = name;
        this.function = function;
        this.type = type;
        if (type == Language.JAVA) {
            this.parameterTypes =
                    parameterTypes == null
                            ? List.of(HookContext.class.getName())
                            : List.copyOf(parameterTypes);
        } else {
            this.parameterTypes = null;
        }
    }

    public String getName() {
        return name;
    }

    public String getFunction() {
        return function;
    }

    public Language getType() {
        return type;
    }

    public List<String> getParameterTypes() {
        return parameterTypes;
    }
}
