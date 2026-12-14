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

package org.apache.flink.agents.integrations.mcp;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.integrations.mcp.auth.ApiKeyAuth;
import org.apache.flink.agents.integrations.mcp.auth.Auth;
import org.apache.flink.agents.integrations.mcp.auth.BasicAuth;
import org.apache.flink.agents.integrations.mcp.auth.BearerTokenAuth;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Verify what reaches the MCP client on first use. */
class MCPClientTest {
    @Test
    void builtInAuthReplacesConflictingHeadersOnTheWire() throws Exception {
        checkRequest(new BearerTokenAuth("test"), "Authorization", "Bearer test");
        checkRequest(new BasicAuth("a", "b"), "Authorization", "Basic YTpi");
        checkRequest(new ApiKeyAuth("X-Key", "test"), "X-Key", "test");
    }

    /** One request as the loopback server saw it. */
    private static final class Recorded {
        final String method;
        final String target;
        final Headers headers;
        final String body;

        Recorded(String method, String target, Headers headers, String body) {
            this.method = method;
            this.target = target;
            this.headers = headers;
            this.body = body;
        }
    }

    private void checkRequest(Auth auth, String key, String expected) throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<Recorded> requests = new CopyOnWriteArrayList<>();
        http.createContext(
                "/",
                exchange -> {
                    String body =
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8);
                    requests.add(
                            new Recorded(
                                    exchange.getRequestMethod(),
                                    exchange.getRequestURI().toString(),
                                    exchange.getRequestHeaders(),
                                    body));
                    exchange.sendResponseHeaders(400, -1);
                    exchange.close();
                });
        String endpoint =
                "http://127.0.0.1:" + http.getAddress().getPort() + "/tools/mcp?version=1";
        MCPServer server =
                MCPServer.builder(endpoint)
                        .header(key.toLowerCase(Locale.ROOT), "stale")
                        .header("X-Trace", "1")
                        .auth(auth)
                        .maxRetries(0)
                        .build();
        http.start();
        try {
            assertThat(requests).isEmpty();
            assertThat(server.supportsPrompts()).isFalse();
            // The SDK may also open a GET stream; only the initialize POST is checked here.
            Recorded initialize =
                    requests.stream()
                            .filter(request -> request.method.equals("POST"))
                            .findFirst()
                            .orElseThrow();
            assertThat(initialize.body).contains("\"method\":\"initialize\"");
            assertThat(initialize.target).isEqualTo("/tools/mcp?version=1");
            assertThat(initialize.headers.get("X-Trace")).containsExactly("1");
            assertThat(initialize.headers.get(key)).containsExactly(expected);
            for (Recorded other : requests) {
                assertThat(other.target).isEqualTo("/tools/mcp?version=1");
                assertThat(other.headers.get(key)).containsExactly(expected);
            }
        } finally {
            server.close();
            http.stop(0);
        }
    }

    @Test
    void firstUseForwardsTimeoutsAndHonorsRetryCount() {
        String endpoint = "http://127.0.0.1/mcp";
        checkFirstUse(Map.of("endpoint", endpoint), Duration.ofSeconds(30), 4);
        for (int retries : List.of(0, 2)) {
            checkFirstUse(
                    Map.of(
                            "endpoint",
                            endpoint,
                            "max_retries",
                            String.valueOf(retries),
                            "timeout",
                            "500 us",
                            "initial_backoff",
                            0,
                            "max_backoff",
                            0),
                    Duration.ofNanos(500_000),
                    retries + 1);
        }
    }

    private void checkFirstUse(Map<String, Object> arguments, Duration timeout, int attempts) {
        String endpoint = (String) arguments.get("endpoint");
        var builder = mock(HttpClientStreamableHttpTransport.Builder.class, RETURNS_SELF);
        var transport = mock(HttpClientStreamableHttpTransport.class);
        var spec = mock(McpClient.SyncSpec.class, RETURNS_SELF);
        var client = mock(McpSyncClient.class);
        when(builder.build()).thenReturn(transport);
        when(spec.build()).thenReturn(client);
        when(client.initialize()).thenThrow(new RuntimeException("HTTP 503"));

        try (var transports = mockStatic(HttpClientStreamableHttpTransport.class);
                var clients = mockStatic(McpClient.class)) {
            transports
                    .when(() -> HttpClientStreamableHttpTransport.builder(endpoint))
                    .thenReturn(builder);
            clients.when(() -> McpClient.sync(transport)).thenReturn(spec);
            MCPServer server =
                    new MCPServer(new ResourceDescriptor(ResourceName.MCP_SERVER, arguments), null);
            verifyNoInteractions(builder, spec, client);
            // supportsPrompts invokes lazy initialization without an outer operation retry.
            assertThat(server.supportsPrompts()).isFalse();
            verify(client, times(attempts)).initialize();
            verify(spec, times(attempts)).requestTimeout(timeout);
            verify(spec, times(attempts)).initializationTimeout(timeout);
            verify(builder, times(attempts)).connectTimeout(timeout);
            var requests = ArgumentCaptor.forClass(HttpRequest.Builder.class);
            verify(builder, times(attempts)).requestBuilder(requests.capture());
            for (HttpRequest.Builder request : requests.getAllValues()) {
                assertThat(request.uri(URI.create(endpoint)).build().timeout()).contains(timeout);
            }
        }
    }
}
