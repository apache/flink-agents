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
package org.apache.flink.agents.runtime.actionstate;

import org.apache.flink.agents.api.configuration.ActionStateStoreOptions;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.annotation.Internal;
import org.apache.flink.util.Preconditions;

import java.util.Map;
import java.util.Properties;

/** Collects the Kafka client properties declared by {@link ActionStateStoreOptions}. */
@Internal
final class KafkaClientProperties {

    private KafkaClientProperties() {}

    /** Returns the configured pass-through Kafka client properties. */
    static Properties from(AgentConfiguration configuration) {
        Preconditions.checkNotNull(configuration, "Agent configuration must not be null");
        Map<String, String> configured =
                configuration.get(ActionStateStoreOptions.KAFKA_PROPERTIES);
        Properties properties = new Properties();
        if (configured == null) {
            return properties;
        }
        configured.forEach(
                (name, value) -> {
                    Preconditions.checkArgument(
                            name != null && !name.trim().isEmpty(),
                            "Kafka client property name must not be blank: %s",
                            name);
                    Preconditions.checkArgument(
                            value != null, "Kafka client property %s must not be null", name);
                    properties.setProperty(name, value);
                });
        return properties;
    }
}
