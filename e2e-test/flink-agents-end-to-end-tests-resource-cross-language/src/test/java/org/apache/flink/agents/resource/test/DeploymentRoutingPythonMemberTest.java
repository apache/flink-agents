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
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.flink.agents.resource.test;

import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.integrations.chatmodels.deploymentrouting.DeploymentRoutingChatModelConnection;
import org.apache.flink.agents.plan.resource.python.PythonChatModelConnection;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A deployment routing connection takes Java connections as members. Its module does not depend on
 * the plan module, so it recognizes a Python connection by the name of the wrapper interface. This
 * test uses the wrapper that the runtime creates for a Python chat model connection.
 */
public class DeploymentRoutingPythonMemberTest {

    @Test
    void pythonConnectionIsRejectedAsAMember() {
        ResourceDescriptor pythonDescriptor =
                new ResourceDescriptor(
                        ResourceName.ChatModel.Python.OLLAMA_CONNECTION, new HashMap<>());
        PythonChatModelConnection python =
                new PythonChatModelConnection(null, null, pythonDescriptor, null);
        ResourceContext context =
                new ResourceContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        assertThat(name).isEqualTo("python_connection");
                        assertThat(type).isEqualTo(ResourceType.CHAT_MODEL_CONNECTION);
                        return python;
                    }

                    @Override
                    public Tool getSubagentTool(String subagentName) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String generateAvailableSkillsPrompt(List<String> skillNames) {
                        return "";
                    }

                    @Override
                    public List<String> getSkillDirs(List<String> skillNames) {
                        return List.of();
                    }
                };
        DeploymentRoutingChatModelConnection routing =
                new DeploymentRoutingChatModelConnection(
                        new ResourceDescriptor(
                                ResourceName.ChatModel.DEPLOYMENT_ROUTING_CONNECTION,
                                new HashMap<>(Map.of("members", List.of("python_connection")))),
                        context);

        assertThatThrownBy(routing::open)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "Cannot use 'python_connection' as a member of a deployment routing"
                                + " connection: it is a Python connection, and the members have to"
                                + " be Java chat model connections");
    }
}
