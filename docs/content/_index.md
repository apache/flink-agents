---
title: Apache Flink Agentic Streams Documentation 
type: docs
bookToc: false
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

# Apache Flink Agentic Streams Documentation

{{< columns >}}
## Try Flink Agentic Streams

If you’re interested in playing around with Flink Agentic Streams, check out our [get started documentation]({{< ref "docs/get-started/overview" >}}). 
It provides a step by step introduction on how to install Flink Agentic Streams and build agents with it.

### Quickstart

- [Build an Agent]({{< ref "docs/get-started/quickstart/create-agent" >}})
- [Use the Built-in ReAct Agent]({{< ref "docs/get-started/quickstart/react_agent" >}})
- [Define an Agent with YAML]({{< ref "docs/get-started/quickstart/yaml_agent" >}})

### How to Build an Agent

* [Create an Agent]({{< ref "docs/development/create-agent" >}}) and [Built-in ReAct Agent]({{< ref "docs/development/react_agent" >}}) - Define an agent or use the built-in ReAct agent
* [Calling LLMs]({{< ref "docs/development/calling-llms" >}}) - Work with models, prompts, tools, MCP, and runtime Skills
* [Memory]({{< ref "docs/development/memory" >}}) and [Vector Search]({{< ref "docs/development/vector-search" >}}) - Manage context and retrieve relevant information
* [Multi-Agent]({{< ref "docs/development/multi-agent" >}}) and [Integrate with Flink]({{< ref "docs/development/integrate_with_flink" >}}) - Compose agents and connect them to Flink jobs

### How to Operate an Agent

* [Deployment]({{< ref "docs/operations/deployment" >}}), [Consistency]({{< ref "docs/operations/consistency" >}}), [Configuration]({{< ref "docs/operations/configuration" >}}), and [Monitoring]({{< ref "docs/operations/monitoring" >}}) - Deploy, configure, recover, and monitor agents

<--->

## Get Help with Flink Agentic Streams

If you have questions or need support, don't hesitate to ask! We welcome you to join our Slack workspace or attend our weekly Community Sync for real-time interaction and updates.

### Slack

See the [Apache Flink website](https://flink.apache.org/what-is-flink/community/#slack) for how to join the slack workspace.
- [#flink-agentic-streams-user](https://apache-flink.slack.com/archives/C09KP5YUWE8) is for user-facing discussions and trouble-shootings.
- [#flink-agentic-streams-dev](https://apache-flink.slack.com/archives/C097QF5HG8J) is for development related discussions.

### Community Sync

There is a weekly online sync. Everyone is welcome to join. Please find the schedule, agenda for the next sync, and records of previous syncs in this [github discussion page](https://github.com/apache/flink-agentic-streams/discussions/419).

<footer class="docs-home-meta">
<p>Flink Agentic Streams is developed under the umbrella of <a href="https://flink.apache.org/">Apache Flink</a>.</p>
{{< build_time >}}
</footer>

{{< /columns >}}
