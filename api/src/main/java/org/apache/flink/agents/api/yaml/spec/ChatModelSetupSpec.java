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

package org.apache.flink.agents.api.yaml.spec;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.agents.api.yaml.Language;

import java.util.ArrayList;
import java.util.List;

/** Model setup declaration with reserved hook bindings. */
public final class ChatModelSetupSpec extends DescriptorSpec {
    @JsonCreator
    public ChatModelSetupSpec(
            @JsonProperty(value = "name", required = true) String name,
            @JsonProperty(value = "clazz", required = true) String clazz,
            @JsonProperty("type") Language type,
            @JsonProperty("pre_hooks") JsonNode preHooks,
            @JsonProperty("post_hooks") JsonNode postHooks) {
        super(name, clazz, type);
        putExtra("pre_hooks", hooks(preHooks));
        putExtra("post_hooks", hooks(postHooks));
    }

    private static List<String> hooks(JsonNode value) {
        if (value == null) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new IllegalArgumentException("Chat hooks must be a list of non-blank names");
        }
        List<String> names = new ArrayList<>();
        for (JsonNode name : value) {
            if (!name.isTextual() || name.asText().isBlank()) {
                throw new IllegalArgumentException("Chat hooks must be a list of non-blank names");
            }
            names.add(name.asText());
        }
        return List.copyOf(names);
    }

    @Override
    @JsonAnySetter
    void putExtra(String key, Object value) {
        super.putExtra(key, value);
    }
}
