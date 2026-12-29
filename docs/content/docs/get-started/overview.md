---
title: 'Overview'
weight: 1
type: docs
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

## What is Flink Agentic Streams?

**Apache Flink Agentic Streams** (formerly Apache Flink Agents) is a **streaming Agent OS** for enterprise, production-grade scenarios, built as a sub-project of the Apache Flink community. It brings AI agents into the Flink streaming pipeline - an agent becomes a first-class operator in your real-time datastream, making AI decisions in the flow of live events rather than in response to human prompts.

Like any Agent OS, it manages the core building blocks of an agent - orchestration, context, memory, skills, and tool/MCP invocation. Built on Flink's battle-tested streaming engine, it additionally inherits **distributed, at-scale, fault-tolerant** processing and mature state management, so agents run **event-driven, distributed, and reliable** at production scale.

## Features

The key features of Apache Flink Agentic Streams include:
- **Massive Scale and Millisecond Latency**: Processes massive-scale event streams in real time, leveraging Flink's distributed processing engine.
- **Seamless Data and AI Integration**: Agents interact directly with Flink's DataStream and Table APIs for input and output, enabling a smooth integration of structured data processing and semantic AI capabilities within Flink.
- **Reliable Execution**: Builds on Flink checkpointing and supports an external Action State Store to reuse saved Action completions and durable call outcomes during recovery. See [Consistency]({{< ref "docs/operations/consistency" >}}) for setup, guarantees, and limits on external side effects.
- **Familiar Agent Abstractions**: Leverages well-known AI agent concepts - skills, short/long-term memory, prompts, tools, and dynamic orchestration - making it easy for developers experienced with agent-based systems to quickly adopt and build on Apache Flink Agentic Streams without a steep learning curve.
- **Multi-Language Support**: Provides Java, Python, and YAML APIs for defining Agents. Actions and supported Resources can be implemented in Java or Python and used across languages. See [Choose APIs and Languages]({{< ref "docs/development/create-agent/choose-apis-and-languages" >}}).
- **Rich Ecosystem**: Natively integrates mainstream LLMs, vector stores from diverse providers, and tools or prompts hosted on MCP servers into your agents, while enabling customizable extensions.
- **Observability**: Provides structured [Trace Log]({{< ref "docs/operations/monitoring#trace-log" >}}) output for Events, Actions, and component calls, so developers can inspect agent behavior and correlate calls with their triggering Events. Built-in metrics report call outcomes, latency, and model usage independently of log selection.

## Getting Started

Agents use Actions to process Events and Resources to provide reusable, named runtime
components such as models, tools, prompts, and MCP servers. See
[Core Concepts]({{< ref "docs/development/create-agent/overview#core-concepts" >}})
for how these pieces work together, and
[Referencing and Accessing Resources]({{< ref "docs/development/create-agent/resources#referencing-and-accessing-resources" >}})
for how Actions access Resources.

Start with [Setup]({{< ref "docs/get-started/setup" >}}), then choose a Quickstart:

- [Build an Agent]({{< ref "docs/get-started/quickstart/create-agent" >}})
- [Use the Built-in ReAct Agent]({{< ref "docs/get-started/quickstart/react_agent" >}})
- [Define an Agent with YAML]({{< ref "docs/get-started/quickstart/yaml_agent" >}})

To build Flink Agentic Streams applications with a coding agent, see
[Build with a Coding Agent]({{< ref "docs/development/coding-agent-skill" >}}).

## Security

Before deploying an agent, read the
[Security & Threat Model]({{< ref "docs/operations/security" >}}) for trusted-input
and model-service assumptions, tool execution boundaries, and operator
responsibilities.

## Preview Status

{{< hint warning >}}
Apache Flink Agentic Streams 0.x releases are preview versions. They may contain known
or unknown issues, including potential security risks. The APIs and
configuration are experimental and may change in backward-incompatible ways
before 1.0. Review the [publicly disclosed known issues](https://github.com/apache/flink-agentic-streams/issues)
and assess these risks before production use. Report suspected undisclosed
security vulnerabilities privately through the [ASF Security Team](https://www.apache.org/security/)
instead of creating a public GitHub issue.
{{< /hint >}}
