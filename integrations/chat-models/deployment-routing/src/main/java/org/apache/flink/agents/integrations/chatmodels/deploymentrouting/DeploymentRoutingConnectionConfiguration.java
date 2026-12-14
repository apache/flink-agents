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
package org.apache.flink.agents.integrations.chatmodels.deploymentrouting;

import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Initialization parameters for {@link DeploymentRoutingChatModelConnection}.
 *
 * <p>A parameter that is not declared here is rejected. What the parameters mean together, such as
 * which members a map may name, is checked by the connection.
 */
@Experimental(inProgress = true)
public final class DeploymentRoutingConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.DEPLOYMENT_ROUTING_CONNECTION;

    /** How the first member of a call is chosen. */
    public enum Strategy {
        /** The members are tried in the declared order. */
        PRIORITY,
        /** Each call starts at the member after the one the call before tried first. */
        ROUND_ROBIN,
        /** The first member is picked in proportion to the weights. */
        WEIGHTED
    }

    @SuppressWarnings("rawtypes")
    public static final ResourceOption<List> MEMBERS =
            ResourceOption.builder("members", List.class)
                    .required()
                    .description(
                            "Names of the chat model connections to route to. The declared order"
                                    + " is the order of the priority strategy.")
                    .build();

    public static final ResourceOption<Strategy> STRATEGY =
            ResourceOption.builder("strategy", Strategy.class)
                    .defaultValue(Strategy.PRIORITY)
                    .description(
                            "How the first member of a call is chosen: priority, round_robin or"
                                    + " weighted.")
                    .build();

    @SuppressWarnings("rawtypes")
    public static final ResourceOption<Map> WEIGHTS =
            ResourceOption.builder("weights", Map.class)
                    .description(
                            "Map from member name to a positive integer, for the weighted"
                                    + " strategy. A member without an entry has weight 1.")
                    .build();

    @SuppressWarnings("rawtypes")
    public static final ResourceOption<Map> MODELS =
            ResourceOption.builder("models", Map.class)
                    .description(
                            "Map from member name to the model name to send to that member in"
                                    + " place of the model of the request.")
                    .build();

    public static final ResourceOption<Duration> COOLDOWN =
            ResourceOption.builder("cooldown", Duration.class)
                    .defaultValue(Duration.ofSeconds(30))
                    .description(
                            "How long a member that failed while another member answered is"
                                    + " tried last. Zero disables cooldowns.")
                    .build();

    private DeploymentRoutingConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
    }

    static DeploymentRoutingConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        return new DeploymentRoutingConnectionConfiguration(
                arguments == null ? Map.of() : arguments);
    }
}
