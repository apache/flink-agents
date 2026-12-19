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

import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.annotation.Internal;
import org.apache.flink.util.Preconditions;

import java.util.Properties;

/**
 * Collects Kafka client properties configured through agent configuration keys with the {@code
 * properties.} prefix, following the Flink Kafka SQL connector convention.
 */
@Internal
final class KafkaClientProperties {

    static final String PREFIX = "properties.";

    private KafkaClientProperties() {}

    /** Returns the configured pass-through Kafka client properties with the prefix removed. */
    static Properties from(AgentConfiguration configuration) {
        Preconditions.checkNotNull(configuration, "Agent configuration must not be null");
        Properties properties = new Properties();
        configuration
                .getConfData()
                .forEach(
                        (key, value) -> {
                            if (!key.startsWith(PREFIX)) {
                                return;
                            }
                            String name = key.substring(PREFIX.length());
                            Preconditions.checkArgument(
                                    !name.trim().isEmpty(),
                                    "Kafka client property name must not be blank: %s",
                                    key);
                            Preconditions.checkArgument(
                                    value != null,
                                    "Kafka client property %s must not be null",
                                    key);
                            properties.setProperty(name, value.toString());
                        });
        return properties;
    }
}
