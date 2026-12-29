---
title: "MCP"
weight: 6
type: docs
aliases:
  - /docs/development/mcp/
---
<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

## Overview

MCP (Model Context Protocol) is a standardized protocol for integrating AI applications with external data sources and tools. Flink Agentic Streams provides the support for using prompts and tools from MCP server.

MCP tools and prompts are discovered when the operator starts, including for
internal sub-agents. Building or serializing an agent plan does not contact the
server. This also applies to MCP servers declared in YAML.

Discovery fails startup if a server cannot respond within its configured
timeout (and retry policy), or if it advertises a duplicate tool/prompt
name. Tool names beginning with `_subagent_` are reserved and are rejected.

Tools and prompts share their MCP server. Closing a tool or prompt leaves the
server open. The operator closes each registered server when it stops, even
when the server has no tools or prompts. If you create an `MCPServer` directly
outside the operator, call `server.close()` when you finish using it.

The operator picks up changes to a server's advertised resources the next
time it starts.

## Declare MCP Server in Agent

Register the server as an `MCP_SERVER` Resource. The example below uses the
Declaration API with a Python decorator or Java annotation; see
[Registering Resources]({{< ref "docs/development/create-agent/resources#registering-resources" >}})
for the common registration methods and scopes.

{{< tabs "Use MCP Tools in Agent" >}}

{{< tab "Python" >}}
```python
class ReviewAnalysisAgent(Agent):

    @mcp_server
    @staticmethod
    def my_mcp_server() -> ResourceDescriptor:
        """Define MCP server connection."""
        return ResourceDescriptor(
            clazz=ResourceName.MCP_SERVER,
            endpoint="http://127.0.0.1:8000/mcp",
        )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class ReviewAnalysisAgent extends Agent {

    @MCPServer
    public static ResourceDescriptor myMcp() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.MCP_SERVER)
                    .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                    .addInitialArgument("timeout", Duration.ofSeconds(30))
                    .build();
    }
}
```
{{< /tab >}}

{{< /tabs >}}

In Python, `ResourceName.MCP_SERVER` identifies the Python integration. The Java
annotation uses `ResourceName.MCP_SERVER` as a placeholder. By default it selects
Java on JDK 17 or later and Python on earlier JDKs. The YAML `mcp` alias selects
the Python implementation only.

### Server options

Set these keys on the server descriptor or a Python MCP server in YAML. The
server validates them at construction and opens a connection on first use.
Only `endpoint` is required. Omit optional settings to use their defaults.

| Key | Default | Accepted values and behavior |
| --- | --- | --- |
| `endpoint` | Required | Full HTTP or HTTPS URL with a host. Include the server path, such as `/mcp`. |
| `headers` | None | A map of string names to string values. The server copies the map. |
| `auth` | None | Authentication configuration as described below. Built-in auth replaces a conflicting header regardless of case. Other headers are preserved. |
| `timeout` | 30 s | Positive duration for MCP requests, including initialization, and HTTP requests. Applies to connection establishment too. |
| `sse_read_timeout` | 5 min | Python only. Positive duration for HTTP stream reads, independent of the MCP request deadline. |
| `max_retries` | 3 | Integer or decimal integer string from 0 through 2147483646. Zero disables retries. |
| `initial_backoff` | 100 ms | Non-negative initial retry window in whole milliseconds, below 1,000,000,000 days. |
| `max_backoff` | 10 s | Maximum retry window in whole milliseconds, at least `initial_backoff` and below 1,000,000,000 days. |

Use a Java `Duration`, Python `timedelta`, or a [duration value]({{< ref "docs/operations/configuration#duration-values" >}}).
Integers and bare integer strings mean milliseconds. For example, `1500`,
`"1500"`, `"1500 ms"` and `"PT1.5S"` represent the same duration. Timeouts
allow microsecond precision. Backoff values must be exact whole milliseconds.
Both backoff windows can be zero. If you set only one, the other default
still applies.

Unknown keys, invalid values and conflicting retry spellings fail before the
server connects. Only `headers` and `auth` accept explicit null. In Python, a
descriptor argument overrides the same key in `MCPServer.*` settings. Use
the same spelling in both places so the provider can apply this override.

Before connecting, the server also rejects ASCII control characters other
than tab in the endpoint, in header names and values, and in a bearer token or
API key header. Other URL and header syntax is left to the HTTP client and
fails on first use, for example a space in a header name. The Java client
also rejects restricted headers such as `Host`.

### Authentication

Both languages accept a typed configuration or a mapping with an `authType`
tag, and keep built-in auth in the agent plan. After deployment, Java restores
only `BasicAuth`, `BearerTokenAuth` and `ApiKeyAuth`, so a custom Java `Auth`
implementation fails when the plan is restored. The `auth` option is
Experimental. Protect the agent plan and its configuration because they can
contain credentials.

{{< tabs "MCP Server Authentication" >}}

{{< tab "Python" >}}
```python
import os

from flink_agentic_streams.integrations.mcp.auth import BearerTokenAuth

@mcp_server
@staticmethod
def authenticated_mcp_server() -> ResourceDescriptor:
    """Connect to MCP server with authentication."""
    return ResourceDescriptor(
        clazz=ResourceName.MCP_SERVER,
        endpoint="https://api.example.com/mcp",
        auth=BearerTokenAuth(token=os.environ["MCP_TOKEN"]),
    )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.agenticstreams.api.annotation.MCPServer;
import org.apache.flink.agenticstreams.integrations.mcp.auth.BearerTokenAuth;

@MCPServer
public static ResourceDescriptor authenticatedMcpServer() {
    return ResourceDescriptor.Builder.newBuilder(ResourceName.MCP_SERVER)
            .addInitialArgument("endpoint", "https://api.example.com/mcp")
            .addInitialArgument("auth", new BearerTokenAuth(System.getenv("MCP_TOKEN")))
            .build();
}
```
{{< /tab >}}

{{< /tabs >}}

Both agent plans store built-in auth as plain JSON, with the same field names
as Java server JSON. In Python YAML, place a mapping under
`auth` with an `authType` tag and the corresponding fields. Unknown fields
inside built-in auth fail in both languages, including with a Java
`ObjectMapper` that ignores unknown properties.

| Configuration | `authType` | Required string fields |
| --- | --- | --- |
| `BasicAuth` | `basic` | `username`, `password` |
| `BearerTokenAuth` | `bearer` | `token` |
| `ApiKeyAuth` | `api_key` | `headerName`, `apiKey` |
| `CustomAuth` (Python only) | `custom` | `factory`, with optional JSON keyword `arguments` |

Use `header_name` and `api_key` in the Python `ApiKeyAuth` constructor.
Keep credentials out of source control.

In Python, `CustomAuth` names a factory as `<module>:<qualname>` plus JSON
keyword arguments. The factory must be importable where the agent runs:

```python
# my_pkg/auth.py
import httpx
from mcp.client.auth import OAuthClientProvider

def make_oauth(server_url: str) -> httpx.Auth:
    return OAuthClientProvider(server_url=server_url, ...)

# In the agent
from flink_agentic_streams.integrations.mcp.auth import CustomAuth

auth=CustomAuth(factory="my_pkg.auth:make_oauth",
                arguments={"server_url": "https://mcp.example.com/mcp"})
```

- The factory is imported and called when the server first connects, so it must
  name trusted code, like a resource's `clazz`.
- Each MCP server instance calls the factory once and reuses the returned
  `httpx.Auth` for its later connections. Parallel subtasks build their own
  instances, possibly in different processes, so an OAuth provider that should
  not authorize once per subtask needs token storage outside the process.
- A string `auth` value, or an `httpx.Auth` instance passed directly, is
  rejected.

### Retries

The client retries transient failures with binary exponential backoff. Use
`max_retries`, `initial_backoff` and `max_backoff` in both languages. The
legacy spellings `maxRetries`, `initialBackoff` and `maxBackoff` are also
accepted as inputs. Supplying both names for an option is an error, even
when the values agree. Java's fluent builder methods and server JSON
properties retain their camelCase names.

For example, a Python server in YAML can disable retries while keeping a
separate read timeout.

```yaml
mcp_servers:
  - name: my_mcp
    clazz: mcp
    endpoint: http://127.0.0.1:8000/mcp
    timeout: 30 s
    sse_read_timeout: 5 min
    max_retries: 0
```

{{< tabs "MCP Server Retries" >}}

{{< tab "Python" >}}
```python
from datetime import timedelta


@mcp_server
@staticmethod
def my_mcp_server() -> ResourceDescriptor:
    return ResourceDescriptor(
        clazz=ResourceName.MCP_SERVER,
        endpoint=MCP_ENDPOINT,
        timeout=timedelta(seconds=30),
        max_retries=5,
        initial_backoff=timedelta(milliseconds=200),
        max_backoff=timedelta(seconds=10),
    )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
@MCPServer
public static ResourceDescriptor myMcp() {
    return ResourceDescriptor.Builder.newBuilder(ResourceName.MCP_SERVER)
                .addInitialArgument("endpoint", MCP_ENDPOINT)
                .addInitialArgument("timeout", Duration.ofSeconds(30))
                .addInitialArgument("max_retries", 5)
                .addInitialArgument("initial_backoff", Duration.ofMillis(200))
                .addInitialArgument("max_backoff", Duration.ofSeconds(10))
                .build();
}
```
{{< /tab >}}

{{< /tabs >}}

## Use MCP prompts and tools in Agent


MCP prompts and tools are managed by external MCP servers and automatically discovered when you define an MCP server connection in your agent.

The example assumes that the server at `http://127.0.0.1:8000/mcp` provides a
`review_analysis_prompt` prompt and a `notify_shipping_manager` tool. Reference
the exact names exposed by the server in both Java and Python; Flink Agentic Streams does
not convert them to match language naming conventions.

{{< tabs "Use MCP Prompts and Tools in Agent" >}}

{{< tab "Python" >}}
```python
class ReviewAnalysisAgent(Agent):
  
    @mcp_server
    @staticmethod
    def review_mcp_server() -> ResourceDescriptor:
        """Connect to MCP server."""
        return ResourceDescriptor(
            clazz=ResourceName.MCP_SERVER,
            endpoint="http://127.0.0.1:8000/mcp",
        )

    @chat_model_setup
    @staticmethod
    def review_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_SETUP,
            connection="ollama_server",
            model="qwen3:8b",
            # Reference MCP prompt by name like local prompt
            prompt="review_analysis_prompt",
            # Reference MCP tool by name like function tool
            tools=["notify_shipping_manager"],
        )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class ReviewAnalysisAgent extends Agent {

    @MCPServer
    public static ResourceDescriptor myMcp() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.MCP_SERVER)
                    .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                    .addInitialArgument("timeout", Duration.ofSeconds(30))
                    .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor reviewModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                .addInitialArgument("connection", "ollamaChatModelConnection")
                .addInitialArgument("model", "qwen3:8b")
                // Reference MCP prompt by name like local prompt
                .addInitialArgument("prompt", "review_analysis_prompt") 
                // Reference MCP tool by name like function tool
                .addInitialArgument("tools", Collections.singletonList("notify_shipping_manager"))
                .build();
    }
}
```
{{< /tab >}}

{{< /tabs >}}

**Key points:**
- All tools and prompts from the MCP server are automatically registered.
- [Bind hooks to MCP tools]({{< ref "docs/development/calling-llms/hooks#binding-hooks-to-mcp-tools" >}}) by server, name, or pattern.
- Reference MCP prompts and tools by their names, like reference [local prompt]({{< ref "docs/development/calling-llms/prompts#using-prompts-in-agents" >}}) and [function tool]({{< ref "docs/development/calling-llms/tool_use#define-tool-as-static-method-in-agent-class" >}}) .
- An MCP tool's result reaches the model as text and media blocks, in order. Images and audio become image and audio blocks; a blob resource becomes an image, audio, video or document block according to its media type, and one without a media type fails the tool call. Media requires an integration that accepts it in tool results; see [Representing media returned by tools]({{< ref "docs/development/calling-llms/tool_use#representing-media-returned-by-tools" >}}).

### MCP tool failures

When the MCP server returns an error result (`isError`), its text is shown to the model.
For any other failure, such as a lost connection, the model receives only a generic
message. The reason is always kept in the response's `error`. See
[Reporting failures]({{< ref "docs/development/calling-llms/tool_use#reporting-failures" >}})
for the general behavior.

## Appendix

### MCP SDK

Flink Agentic Streams offers two implementations of MCP support, based on MCP SDKs in different languages (Python and Java). Typically, users do not need to be aware of this, as the framework automatically determines the appropriate implementation based on the language and version. The default behavior is described as follows:

| Agent Language | JDK Version      | Default Implementation |
|----------------|------------------|------------------------|
| Python         | Any              | Python SDK  |
| Java           | JDK 17+          | Java SDK    |
| Java           | JDK 16 and below | Python SDK  |


When the selected implementation uses Python, install its Python dependencies and
configure the Python environment even for a Java Flink job; see
[dependency setup]({{< ref "docs/development/create-agent/choose-apis-and-languages#integrate-the-agent-into-a-flink-job" >}}).

As shown in the table above, for Java agents running on JDK 17+, the framework automatically uses the Java SDK implementation. If you need to use the Python SDK instead (not recommended), you can set the `lang` parameter to `"python"` in the `@MCPServer` annotation:
```java
@MCPServer(lang = "python")
public static ResourceDescriptor myMcp() {
    // ...
}
```
