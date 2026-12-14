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

package org.apache.flink.agents.integrations.embeddingmodels.ollama;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;

/** Initialization parameters for {@link OllamaEmbeddingModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class OllamaEmbeddingConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OLLAMA_CONNECTION;

    /** Largest accepted timeout, one day in seconds. */
    static final long MAX_TIMEOUT_SECONDS = 86_400L;

    public static final ResourceOption<String> HOST =
            ResourceOption.builder("host", String.class)
                    .required()
                    .description("http or https URL of the Ollama server, including the scheme.")
                    .build();

    public static final ResourceOption<Long> TIMEOUT =
            ResourceOption.builder("timeout", Long.class)
                    .defaultValue(60L)
                    .constraint(NumericRange.openClosed(0L, MAX_TIMEOUT_SECONDS))
                    .description(
                            "Request timeout in seconds; greater than 0 and at most 86400 (one"
                                    + " day).")
                    .build();

    private OllamaEmbeddingConnectionConfiguration(Map<String, Object> arguments) {
        super(validateArguments(arguments));
        String host = get(HOST);
        if (host.isBlank()) {
            throw new IllegalArgumentException(HOST.getKey() + ": expected a non-blank URL");
        }
        if (!isHttpUrl(host)) {
            throw new IllegalArgumentException(
                    HOST.getKey()
                            + ": expected a URL such as http://localhost:11434, got '"
                            + host
                            + "'");
        }
    }

    private static boolean isHttpUrl(String host) {
        try {
            URI uri = new URI(host);
            String scheme = uri.getScheme();
            // A query or fragment would swallow the "/api/embed" path appended to the host.
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getRawAuthority() != null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    static OllamaEmbeddingConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        return new OllamaEmbeddingConnectionConfiguration(arguments == null ? Map.of() : arguments);
    }

    private static Map<String, Object> validateArguments(Map<String, Object> arguments) {
        // ResourceConfiguration converts values to strings; a host is a URL, not a number.
        Object host = arguments.get(HOST.getKey());
        if (host != null && !(host instanceof String)) {
            throw new IllegalArgumentException(HOST.getKey() + ": expected a string");
        }
        return arguments;
    }
}
