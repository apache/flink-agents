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
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.yaml.Language;

import java.util.List;

/** Model setup declaration with reserved hook bindings. */
@Internal
public final class ChatModelSetupSpec extends DescriptorSpec {
    private final List<String> preHooks;
    private final List<String> postHooks;

    @JsonCreator
    public ChatModelSetupSpec(
            @JsonProperty(value = "name", required = true) String name,
            @JsonProperty(value = "clazz", required = true) String clazz,
            @JsonProperty("type") Language type,
            @JsonProperty("pre_hooks") List<String> preHooks,
            @JsonProperty("post_hooks") List<String> postHooks) {
        super(name, clazz, type);
        this.preHooks = preHooks == null ? List.of() : List.copyOf(preHooks);
        this.postHooks = postHooks == null ? List.of() : List.copyOf(postHooks);
    }

    @Override
    @JsonAnySetter
    void putExtra(String key, Object value) {
        super.putExtra(key, value);
    }

    public List<String> getPreHooks() {
        return preHooks;
    }

    public List<String> getPostHooks() {
        return postHooks;
    }
}
