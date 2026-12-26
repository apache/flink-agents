---
title: "Built-in Vector Store Providers"
weight: 1
type: docs
aliases:
  - /docs/development/vector-search/vector_stores_providers/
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

## Built-in Providers

For vector store operations, see
[Vector Stores]({{< ref "docs/development/vector-search/vector_stores" >}});
for registration methods and scopes, see
[Resources]({{< ref "docs/development/create-agent/resources#registering-resources" >}}).
This page describes the built-in implementations and their provider options.

### Get limits

Java's `getByFilters(filters)` requests up to 100 documents. The following defaults apply when you call Java's `get()` with both `ids` and `limit` set to `null`.

| Provider | Default behavior |
| --- | --- |
| Amazon OpenSearch | Requests up to 10,000 documents. |
| Amazon S3 Vectors | Requires explicit IDs. |
| Chroma and Mem0 | The Java bridge omits `limit`, so the Python provider defaults to 100. |
| Elasticsearch | Uses `limit` from `extraArgs` if present, otherwise requests up to 10,000 documents. |
| Milvus | Requests up to 10,000 documents. |
| PostgreSQL pgvector | Returns all matching rows. |

### Amazon OpenSearch

[Amazon OpenSearch](https://docs.aws.amazon.com/opensearch-service/latest/developerguide/) is a managed vector search service available in two flavors: OpenSearch Service (provisioned domains) and OpenSearch Serverless (AOSS). The Flink Agents integration supports both via a single `service_type` parameter, with IAM (SigV4) or basic authentication.

{{< hint info >}}
The Amazon OpenSearch integration currently has a Java implementation only. To use Amazon OpenSearch from Python agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

{{< hint info >}}
Amazon OpenSearch implements `CollectionManageableVectorStore`, enabling [Long-Term Memory]({{< ref "docs/development/memory/long_term_memory" >}}) support. Collections map to OpenSearch indices. OpenSearch indices do not natively support attaching arbitrary metadata, so any `metadata` passed to `createCollectionIfNotExists` is ignored. Callers needing per-document attributes should put them on the documents themselves.
{{< /hint >}}

#### Prerequisites

1. Either an [OpenSearch Service](https://docs.aws.amazon.com/opensearch-service/latest/developerguide/) provisioned domain with KNN enabled (version 2.x+), or an [OpenSearch Serverless](https://docs.aws.amazon.com/opensearch-service/latest/developerguide/serverless.html) collection of type `VECTORSEARCH`
2. For IAM auth: IAM credentials configured via the [AWS Default Credentials Provider](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/credentials-chain.html) with appropriate access policies (or a Serverless data-access policy)
3. For basic auth (Service domains only): username and password for the OpenSearch domain

#### OpenSearchVectorStore Parameters

{{< tabs "OpenSearchVectorStore Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `embedding_model` | String | None     | Model resource for text queries and documents without embeddings |
| `endpoint` | String | Required | HTTP(S) endpoint URL with an optional path prefix (e.g. `https://my-domain.us-east-1.es.amazonaws.com` for a domain, or the `*.aoss.amazonaws.com` endpoint for Serverless) |
| `index` | String | Required | Single index or alias name to use when the caller omits the collection. Wildcards, comma-separated lists and characters that are not valid in a URI path are rejected |
| `service_type` | String | `"serverless"` | OpenSearch flavor: `"serverless"` (AOSS) or `"domain"` (OpenSearch Service) |
| `auth` | String | `"iam"` | Authentication method: `"iam"` (SigV4) or `"basic"`. Basic auth requires `service_type` `"domain"` |
| `username` | String | None | Username for basic authentication. Required with `auth` `"basic"`, rejected with `"iam"` |
| `password` | String | None | Password for basic authentication. Required with `auth` `"basic"`, rejected with `"iam"` |
| `vector_field` | String | `"embedding"` | Name of the KNN vector field in the index |
| `content_field` | String | `"content"` | Name of the text content field in the index |
| `region` | String | `"us-east-1"` | AWS region used to sign IAM requests |
| `dims` | int | `1024` | Vector dimensionality used when this integration creates an index. Must equal the embedding dimension. Minimum: 1 |
| `max_bulk_mb` | int | `5` | Bulk request size in MB at which a write is split into several requests. A single larger document is still sent. Minimum: 1 |

**Collections.** The store uses the configured `index` unchanged, both by default and when a caller passes that name as the collection. It converts any other collection name to a valid index name: `Team.Docs` becomes `team-docs`.

**Fields.** Document metadata is always stored in the `metadata` field, so `vector_field` and `content_field` cannot use that name. They must also differ from each other.

{{< /tab >}}

{{< /tabs >}}

#### Usage Example

{{< tabs "Amazon OpenSearch Usage Example" >}}

{{< tab "Java" >}}

For an OpenSearch Serverless (AOSS) collection with IAM auth (the default):

```java
public class MyAgent extends Agent {

    @EmbeddingModelConnection
    public static ResourceDescriptor bedrockEmbeddingConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.BEDROCK_CONNECTION)
                .addInitialArgument("region", "us-east-1")
                .build();
    }

    @EmbeddingModelSetup
    public static ResourceDescriptor bedrockEmbedding() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.BEDROCK_SETUP)
                .addInitialArgument("connection", "bedrockEmbeddingConnection")
                .addInitialArgument("dimensions", 1024)
                .build();
    }

    @VectorStore
    public static ResourceDescriptor opensearchStore() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.VectorStore.OPENSEARCH_VECTOR_STORE)
                .addInitialArgument("embedding_model", "bedrockEmbedding")
                .addInitialArgument("endpoint", "https://abc123.us-east-1.aoss.amazonaws.com")
                .addInitialArgument("index", "my-vectors")
                // service_type defaults to "serverless"; auth defaults to "iam"
                .addInitialArgument("dims", 1024)
                .build();
    }

    ...
}
```

For an OpenSearch Service provisioned domain with IAM auth:

```java
@VectorStore
public static ResourceDescriptor opensearchDomainStore() {
    return ResourceDescriptor.Builder.newBuilder(ResourceName.VectorStore.OPENSEARCH_VECTOR_STORE)
            .addInitialArgument("embedding_model", "bedrockEmbedding")
            .addInitialArgument("endpoint", "https://my-domain.us-east-1.es.amazonaws.com")
            .addInitialArgument("index", "my-vectors")
            .addInitialArgument("service_type", "domain")
            .addInitialArgument("auth", "iam")
            .addInitialArgument("dims", 1024)
            .build();
}
```

For an OpenSearch Service domain with basic auth:

```java
@VectorStore
public static ResourceDescriptor opensearchDomainBasicAuth() {
    return ResourceDescriptor.Builder.newBuilder(ResourceName.VectorStore.OPENSEARCH_VECTOR_STORE)
            .addInitialArgument("embedding_model", "bedrockEmbedding")
            .addInitialArgument("endpoint", "https://my-domain.us-east-1.es.amazonaws.com")
            .addInitialArgument("index", "my-vectors")
            .addInitialArgument("service_type", "domain")
            .addInitialArgument("auth", "basic")
            .addInitialArgument("username", "admin")
            .addInitialArgument("password", "your-password")
            .addInitialArgument("dims", 1024)
            .build();
}
```

{{< /tab >}}

{{< /tabs >}}

### Amazon S3 Vectors

[Amazon S3 Vectors](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors.html) is a purpose-built vector storage service from Amazon S3 that provides native support for storing and querying vector embeddings with sub-second query performance. It uses the S3 Vectors SDK for PutVectors, QueryVectors, GetVectors, and DeleteVectors operations.

{{< hint info >}}
The Amazon S3 Vectors integration currently has a Java implementation only. To use Amazon S3 Vectors from Python agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

{{< hint warning >}}
Amazon S3 Vectors does **not** implement `CollectionManageableVectorStore`, so it does not support [Long-Term Memory]({{< ref "docs/development/memory/long_term_memory" >}}) features. Get-all and delete-all operations are not supported either: explicit document IDs are required for `get()` and `delete()`.
{{< /hint >}}

#### Prerequisites

1. An [S3 Vectors vector bucket](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-buckets.html) and vector index created in your AWS account
2. IAM credentials configured via the [AWS Default Credentials Provider](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/credentials-chain.html) with appropriate S3 Vectors permissions

#### S3VectorsVectorStore Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `embedding_model` | str | None | Model resource for text queries and documents without embeddings |
| `vector_bucket` | str | Required | S3 Vectors vector bucket name. Must not be blank |
| `vector_index` | str | Required | Vector index used when a call names no collection. Must not be blank |
| `region` | str | AWS SDK default | AWS region of the S3 Vectors endpoint. When omitted, the AWS SDK resolves it from the `aws.region` system property, `AWS_REGION`, the AWS profile or instance metadata; if none of them sets a region, creating the store fails. Must not be blank |
| `max_retries` | int | AWS SDK default | Number of retries the AWS SDK makes after the first attempt, so a request is attempted at most `max_retries + 1` times. Which errors are retried is decided by the retry mode. When omitted, the AWS SDK determines the maximum number of attempts. Must be at least 0 |
| `retry_mode` | str | AWS SDK default | AWS SDK retry mode: `standard`, `adaptive` or `legacy`. When omitted, the AWS SDK resolves it from the `aws.retryMode` system property, `AWS_RETRY_MODE`, the AWS profile or `AWS_DEFAULTS_MODE` |

Unknown parameters are rejected when the store is created. Credentials come only from the AWS
SDK default credentials chain.

A call's collection selects another vector index in the same bucket for that call only. A query
returns at most `limit` results; `limit` is the only result count, and the store ignores extra
request arguments.

The AWS SDK retries failed requests, including PutVectors throttling, according to its retry
mode. For heavy bulk writes, raise `max_retries` or set `retry_mode` to `adaptive`.

#### Usage Example

{{< tabs "Amazon S3 Vectors Usage Example" >}}

{{< tab "Java" >}}

```java
public class MyAgent extends Agent {

    @EmbeddingModelConnection
    public static ResourceDescriptor bedrockEmbeddingConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.BEDROCK_CONNECTION)
                .addInitialArgument("region", "us-east-1")
                .build();
    }

    @EmbeddingModelSetup
    public static ResourceDescriptor bedrockEmbedding() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.BEDROCK_SETUP)
                .addInitialArgument("connection", "bedrockEmbeddingConnection")
                .addInitialArgument("dimensions", 1024)
                .build();
    }

    @VectorStore
    public static ResourceDescriptor s3VectorsStore() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.VectorStore.S3_VECTORS_VECTOR_STORE)
                .addInitialArgument("embedding_model", "bedrockEmbedding")
                .addInitialArgument("vector_bucket", "my-vector-bucket")
                .addInitialArgument("vector_index", "my-index")
                .addInitialArgument("region", "us-east-1")
                .build();
    }

    ...
}
```

{{< /tab >}}

{{< /tabs >}}

### Chroma

[Chroma](https://www.trychroma.com/home) is an open-source vector database that provides efficient storage and querying of embeddings with support for multiple deployment modes.

{{< hint info >}}
The Chroma integration currently has a Python implementation only. To use Chroma from Java agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

#### Prerequisites

1. Install ChromaDB: `pip install chromadb`
2. For server mode, start ChromaDB server: `chroma run --path /db_path`
3. For cloud mode, get API key from [ChromaDB Cloud](https://www.trychroma.com/)

#### ChromaVectorStore Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `embedding_model` | str | `None` | Model resource name for text queries and documents without vectors |
| `persist_directory` | str | `None` | Directory for persistent storage. Mutually exclusive with `host` and `api_key` |
| `host` | str | `None` | Host for ChromaDB server connection. Mutually exclusive with `persist_directory` and `api_key` |
| `port` | int | `8000` | Port for ChromaDB server connection (`1`–`65535`). Requires `host` to be set |
| `api_key` | str | `None` | API key for Chroma Cloud connection. Mutually exclusive with `persist_directory` and `host` |
| `client_settings` | dict | `None` | Dict of `chromadb.config.Settings` fields used to build a fresh `Settings` instance per client in all modes |
| `tenant` | str | `"default_tenant"` | ChromaDB tenant for multi-tenancy support |
| `database` | str | `"default_database"` | ChromaDB database name |
| `collection` | str | `"flink_agents_chroma_collection"` | Default collection used when a caller does not specify one |
| `collection_metadata` | dict | `{}` | Metadata applied when the store automatically creates a collection |
| `auto_create_collection` | bool | `True` | Whether `add()` and `query()` create a missing collection |

Specify at most one of `persist_directory`, `host`, or `api_key`; omitting all three selects in-memory mode.

#### Usage Example

{{< tabs "Chroma Usage Example" >}}

{{< tab "Python" >}}

```python
class MyAgent(Agent):

    @embedding_model_connection
    @staticmethod
    def openai_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OPENAI_CONNECTION,
            api_key="your-api-key-here"
        )

    @embedding_model_setup
    @staticmethod
    def openai_embedding() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OPENAI_SETUP,
            connection="openai_connection",
            model="your-embedding-model-here"
        )

    # Vector store setup
    @vector_store
    @staticmethod
    def chroma_store() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.VectorStore.CHROMA_VECTOR_STORE,
            embedding_model="openai_embedding",
            persist_directory="/path/to/chroma/data",  # For persistent storage
            collection="my_documents",
            auto_create_collection=True
            # Or use other modes:
            # "host": "localhost", "port": 8000  # For server mode
            # "api_key": "your-chroma-cloud-key"  # For cloud mode
        )

    ...
```

{{< /tab >}}

{{< /tabs >}}

#### Deployment Modes

ChromaDB supports multiple deployment modes:

**In-Memory Mode**
```python
@vector_store
@staticmethod
def chroma_store() -> ResourceDescriptor:
    return ResourceDescriptor(
        clazz=ResourceName.VectorStore.CHROMA_VECTOR_STORE,
        embedding_model="your_embedding_model",
        collection="my_documents"
        # No connection configuration needed for in-memory mode
    )
```

**Persistent Mode**
```python
@vector_store
@staticmethod
def chroma_store() -> ResourceDescriptor:
    return ResourceDescriptor(
        clazz=ResourceName.VectorStore.CHROMA_VECTOR_STORE,
        embedding_model="your_embedding_model",
        persist_directory="/path/to/chroma/data",
        collection="my_documents"
    )
```

**Server Mode**
```python
@vector_store
@staticmethod
def chroma_store() -> ResourceDescriptor:
    return ResourceDescriptor(
        clazz=ResourceName.VectorStore.CHROMA_VECTOR_STORE,
        embedding_model="your_embedding_model",
        host="your-chroma-server.com",
        port=8000,
        collection="my_documents"
    )
```

**Cloud Mode**
```python
@vector_store
@staticmethod
def chroma_store() -> ResourceDescriptor:
    return ResourceDescriptor(
        clazz=ResourceName.VectorStore.CHROMA_VECTOR_STORE,
        embedding_model="your_embedding_model",
        api_key="your-chroma-cloud-api-key",
        collection="my_documents"
    )
```

### Elasticsearch

[Elasticsearch](https://www.elastic.co/elasticsearch/) is a distributed, RESTful search and analytics engine that supports vector search through dense vector fields and K-Nearest Neighbors (KNN).

{{< hint info >}}
The Elasticsearch vector store is experimental since 1.0.0. Java and Python agents use the same Java implementation. To use Elasticsearch from Python agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

#### Prerequisites

1. An Elasticsearch cluster (version 8.0 or later for KNN support).

#### ElasticsearchVectorStore Parameters

Use either `host` or `hosts`. Each endpoint accepts an HTTP or HTTPS URL with an optional port, or a bare host and port (HTTP). Supply credentials separately. For authenticated clusters, set exactly one of the following combinations:

- `username` and `password`
- `api_key_base64`
- `api_key_id` and `api_key_secret`

Omit all credentials for an unsecured cluster. The store rejects unknown options, incomplete credentials and conflicting authentication methods during initialization.

| Parameter         | Type | Default                   | Description                                                        |
|-------------------|------|---------------------------|--------------------------------------------------------------------|
| `embedding_model` | str  | None                      | Model resource for text queries and documents without embeddings   |
| `index`           | str  | None                      | Single index or alias. Supply a collection per operation if omitted.                            |
| `vector_field`    | str  | `"_vector"`               | Name of the dense vector field used for KNN                        |
| `dims`            | int  | `768`                     | Positive vector dimensionality                                              |
| `content_field`   | str  | `"_content"`              | Name of the field storing document content                         |
| `metadata_field`  | str  | `"_metadata"`             | Name of the field storing document metadata                        |
| `store_in_content_field` | bool | `true`                | Read content from `content_field`. If false, read the JSON source excluding the vector and metadata fields.            |
| `k`               | int  | Query limit | Number of neighbors to consider (1–10,000) |
| `num_candidates`  | int  | Twice `k`, bounded to 100–10,000 | Candidates per shard, from `k` to 10,000     |
| `filter_query`    | str  | None                      | Raw JSON Elasticsearch filter query (DSL) restricting which documents a KNN query can match |
| `host`            | str  | `"http://localhost:9200"` | Elasticsearch endpoint                                             |
| `hosts`           | str  | None                      | Comma-separated list of Elasticsearch endpoints                    |
| `username`        | str  | None                      | Username for basic authentication                                  |
| `password`        | str  | None                      | Password for basic authentication                                  |
| `api_key_base64`  | str  | None                      | Base64-encoded API key for authentication                          |
| `api_key_id`      | str  | None                      | API key ID for authentication                                      |
| `api_key_secret`  | str  | None                      | API key secret for authentication                                  |

Choose distinct, nonblank names for `vector_field`, `content_field` and `metadata_field`.

Each kNN query can override `k`, `num_candidates` and `filter_query` independently. An omitted option inherits the store setting. An explicit null clears that setting for one query. The store checks the resulting values together and returns at most `min(k, limit)` hits. For example, with the settings below and a limit of 3, Elasticsearch considers 7 neighbors among 20 candidates per shard and returns up to 3 hits.

{{< hint warning >}}
For an index not created by flink-agents, the index must already contain a `dense_vector` field, and the user must specify its name via `vector_field`.
{{< /hint >}}

#### Usage Example

{{< tabs "Elasticsearch Usage Example" >}}

{{< tab "Java" >}}

Here's how to define an Elasticsearch vector store in your Java agent:

```java
@VectorStore
public static ResourceDescriptor vectorStore() {
    return ResourceDescriptor.Builder.newBuilder(ResourceName.VectorStore.ELASTICSEARCH_VECTOR_STORE)
            .addInitialArgument("embedding_model", "embeddingModel")
            .addInitialArgument("host", "http://localhost:9200")
            .addInitialArgument("index", "my_documents")
            .addInitialArgument("vector_field", "content_vector")
            .addInitialArgument("dims", 1536)
            .addInitialArgument("k", 7)
            .addInitialArgument("num_candidates", 20)
            .build();
}
```

{{< /tab >}}

{{< tab "Python" >}}

Use a Java resource descriptor in your Python agent. The Java Elasticsearch integration must be on the job classpath.

```python
from flink_agents.api.agents.agent import Agent
from flink_agents.api.decorators import vector_store
from flink_agents.api.resource import JavaResourceDescriptor, ResourceName


class SearchAgent(Agent):
    @vector_store
    @staticmethod
    def documents() -> JavaResourceDescriptor:
        return JavaResourceDescriptor(
            clazz=ResourceName.VectorStore.Java.ELASTICSEARCH_VECTOR_STORE,
            embedding_model="embeddingModel",
            host="http://localhost:9200",
            index="my_documents",
            vector_field="content_vector",
            dims=1536,
            k=7,
            num_candidates=20,
        )
```

{{< /tab >}}

{{< /tabs >}}

### Mem0

[Mem0](https://docs.mem0.ai/) ships its own ecosystem of vector-store backends (pgvector, Milvus, Qdrant, Redis, Weaviate, ...). `Mem0VectorStore` is a gateway that exposes any of them through Flink Agents' resource system, so you can reach Mem0-supported backends without a dedicated integration for each.

{{< hint info >}}
The Mem0 integration currently has a Python implementation only. To use it from Java agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

{{< hint info >}}
`Mem0VectorStore` implements `CollectionManageableVectorStore`, enabling [Long-Term Memory]({{< ref "docs/development/memory/long_term_memory" >}}) support. Filters use the unified equality-only [Filter DSL]({{< ref "docs/development/vector-search/vector_stores#filter-dsl" >}}) and are forwarded to the underlying Mem0 backend unchanged.
{{< /hint >}}

#### Prerequisites

1. Install Mem0: `pip install mem0ai`
2. Any extra dependency required by the chosen backend (e.g. `pip install qdrant-client` for Qdrant, `pip install pymilvus` for Milvus). See the [Mem0 vector store docs](https://docs.mem0.ai/components/vectordbs/overview) for per-provider requirements.

#### Mem0VectorStore Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `embedding_model` | str | `None` | Model resource name for text queries and documents without vectors. |
| `provider` | str | Required | Mem0 vector store provider name (e.g. `"chroma"`, `"qdrant"`, `"pgvector"`, `"milvus"`) |
| `provider_config` | dict | `{}` | Provider settings, such as `embedding_model_dims` for Qdrant. The selected collection overrides `collection_name` (`table_name` for Baidu). |
| `collection` | str | `"flink_agents_mem0_vs"` | Default collection used when a caller does not specify one |

#### Usage Example

{{< tabs "Mem0 Usage Example" >}}

{{< tab "Python" >}}

```python
class MyAgent(Agent):

    @embedding_model_connection
    @staticmethod
    def openai_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OPENAI_CONNECTION,
            api_key="your-api-key-here"
        )

    @embedding_model_setup
    @staticmethod
    def openai_embedding() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OPENAI_SETUP,
            connection="openai_connection",
            model="your-embedding-model-here"
        )

    # Mem0 vector store backed by Qdrant
    @vector_store
    @staticmethod
    def mem0_store() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.VectorStore.MEM0_VECTOR_STORE,
            embedding_model="openai_embedding",
            provider="qdrant",
            provider_config={"host": "localhost", "port": 6333, "embedding_model_dims": 1536},
            collection="my_documents"
        )

    ...
```

{{< /tab >}}

{{< /tabs >}}

### Milvus

Use `MilvusVectorStore` to search a [Milvus](https://milvus.io/) collection from a Java agent.
Python agents can use the same store through [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).

#### MilvusVectorStore Parameters

| Parameter | Type | Default | Description |
| --- | --- | --- | --- |
| `uri` | str | `"http://localhost:19530"` | HTTP(S) endpoint with an optional database path, e.g. `https://example.com/catalog` |
| `token` | str | None | Access token, mutually exclusive with `username` and `password` |
| `username` | str | None | Username for password authentication |
| `password` | str | None | Password for `username` |
| `collection` | str | `"flink_agents_milvus_collection"` | Collection to use when the caller omits the name |
| `embedding_model` | str | None | Model resource for text queries and documents without embeddings |
| `id_field` | str | `"id"` | VarChar primary key |
| `content_field` | str | `"content"` | VarChar document text |
| `metadata_field` | str | `"metadata"` | JSON document metadata |
| `vector_field` | str | `"embedding"` | FloatVector field to search |
| `dims` | int | `768` | Vector dimension for new collections. Must match the embeddings and be at least 2. |
| `num_shards` | int | `1` | Number of shards for a new collection |
| `index_type` | str | `"AUTOINDEX"` | Vector index type, e.g. `IVF_FLAT` or `HNSW` |
| `metric_type` | str | `"COSINE"` | Metric for a new index (`COSINE`, `IP` or `L2`) |
| `index_params` | map | `{}` | Index settings such as `nlist`. Set `index_type` and `metric_type` separately. |
| `metadata_index_cast_types` | map | `{}` | Top-level metadata keys to index and their cast types, e.g. `{price: DOUBLE}` |
| `consistency_level` | str | `"BOUNDED"` | Read consistency. Use `STRONG` to read writes immediately. |
| `search_params` | map | `{}` | Search defaults such as `nprobe` or `ef`, excluding `metric_type`. A query can replace the map for one call. |

**Collections.** For an existing collection, match the four field names to its schema.
Options passed to `createCollectionIfNotExists` apply only when the store creates a collection.
It indexes `user_id`, `agent_id`, `run_id`, `actor_id` and `category` as `VARCHAR` by default.
Use `metadata_index_cast_types` to add keys or change their types.

**Search.** By default, each search looks up the index metric. If the lookup fails, Milvus chooses the metric and results have no score.
To skip the lookup, specify the matching metric in the query. The query's `search_params.metric_type` takes precedence over its top-level `metric_type`.
`COSINE` and `IP` return similarity scores. For `L2`, the score is `1 / (1 + squared distance)`.

#### Usage Example

The registered `embeddingModel` produces 1,536-dimensional vectors. This example divides a new `IVF_FLAT` index into 128 clusters (`nlist`) and searches 8 per query (`nprobe`).

{{< tabs "Milvus Usage Example" >}}

{{< tab "Java" >}}

```java
@VectorStore
public static ResourceDescriptor vectorStore() {
    return ResourceDescriptor.Builder.newBuilder(ResourceName.VectorStore.MILVUS_VECTOR_STORE)
            .addInitialArgument("embedding_model", "embeddingModel")
            .addInitialArgument("collection", "my_documents")
            .addInitialArgument("dims", 1536)
            .addInitialArgument("index_type", "IVF_FLAT")
            .addInitialArgument("index_params", Map.of("nlist", 128))
            .addInitialArgument("search_params", Map.of("nprobe", 8))
            .build();
}
```

{{< /tab >}}

{{< /tabs >}}

### PostgreSQL pgvector

[pgvector](https://github.com/pgvector/pgvector) adds vector similarity search to PostgreSQL, so an existing PostgreSQL installation can serve as the vector store.

{{< hint info >}}
The pgvector integration currently has a Java implementation only. To use pgvector from Python agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

`PgVectorVectorStore` implements `CollectionManageableVectorStore`, enabling [Long-Term Memory]({{< ref "docs/development/memory/long_term_memory" >}}) support. Collections map to PostgreSQL tables.

#### Prerequisites

1. A PostgreSQL server with the `pgvector` extension installed (PostgreSQL 13 or later, as pgvector requires; iterative index scans need pgvector 0.8). `tools/docker/pgvector/docker-compose.yml` starts one for local development.
2. A role that can create tables in the target schema. `CREATE EXTENSION IF NOT EXISTS vector` is a no-op once the extension is installed; it only needs privileges when the extension is still missing. Set `create_extension` to `false` to skip the statement entirely, for example where DDL is audited or the role may not issue it.

#### PgVectorVectorStore Parameters

| Parameter          | Type | Default                                      | Description                                                                                         |
|--------------------|------|----------------------------------------------|-----------------------------------------------------------------------------------------------------|
| `embedding_model`  | str  | None                                         | Model resource for text queries and documents without embeddings                                    |
| `uri`              | str  | `"jdbc:postgresql://localhost:5432/postgres"` | JDBC URL of the database (any `jdbc:postgresql:` form pgjdbc accepts)                              |
| `username`         | str  | None                                         | Database user                                                                                        |
| `password`         | str  | None                                         | Database password                                                                                    |
| `connect_timeout_s` | int | driver default (`10`)                        | Seconds to wait for a TCP connection and login; when omitted, the `uri` parameters or driver defaults apply |
| `socket_timeout_s` | int  | driver default (`0`, no limit)               | Seconds to wait for any statement reply before dropping the connection; when omitted, the `uri` parameters or driver defaults apply |
| `schema`           | str  | `"public"`                                   | PostgreSQL schema that holds the tables                                                              |
| `collection`       | str  | `"flink_agents_pgvector_collection"`         | Default table name                                                                                   |
| `id_field`         | str  | `"id"`                                       | Name of the text primary key column                                                                  |
| `content_field`    | str  | `"content"`                                  | Name of the text column storing document content                                                     |
| `metadata_field`   | str  | `"metadata"`                                 | Name of the `jsonb` column storing document metadata                                                 |
| `vector_field`     | str  | `"embedding"`                                | Name of the `vector` column used for similarity search                                               |
| `dims`             | int  | `768`                                        | Vector dimensionality of created tables                                                              |
| `metric_type`      | str  | `"COSINE"`                                   | Distance metric: `COSINE`, `L2` or `IP`                                                              |
| `index_type`       | str  | `"HNSW"`                                     | Vector index for created tables: `HNSW`, `IVFFLAT` or `NONE`                                         |
| `index_params`     | map  | `{}`                                         | Index storage parameters, for example `m` and `ef_construction` (HNSW) or `lists` (IVFFlat)          |
| `create_extension` | bool | `true`                                       | Run `CREATE EXTENSION IF NOT EXISTS vector` before creating a table (a no-op once installed)         |
| `iterative_scan`   | str  | `"RELAXED_ORDER"`                            | Iterative index scan mode for similarity searches on pgvector 0.8+: `RELAXED_ORDER`, `STRICT_ORDER` (HNSW only; IVFFlat always scans in relaxed order) or `OFF` |

Column names must be distinct. Table, schema and column names must be plain identifiers (letters, digits and underscores, at most 63 characters); `metadata_field` and `vector_field` are limited to 48 characters so that their index names stay within PostgreSQL's 63-character limit for any table name. Collection names passed per call follow the same rule as tables. `index_params` values must be integers or plain words.

`createCollectionIfNotExists` creates the table with a text primary key, a text content column, a `jsonb` metadata column and a `vector(dims)` column, plus a GIN index on the metadata column and the configured vector index. If the table already exists it is left untouched, and a warning is logged when its vector column width or index operator class does not match the store's `dims` and `metric_type`; `PgVectorVectorStore.schemaMismatches(collection, options)` returns the same findings as a list for callers that prefer to fail fast. A view or other non-table relation occupying the name is rejected with an error. Equality filters compile to a single `jsonb` containment predicate (`metadata @> '{"key": "value"}'`), so they apply to `query`, `get` and `delete` alike and are served by the GIN index. Filter values must be scalars; nested maps and lists are rejected. `add` and `update` both write by primary key (an existing id is replaced, so a replayed batch is idempotent; `add` generates ids that are missing, `update` requires them) and write each batch in one transaction; `get` with `limit: null` returns every matching row, and `delete` with an empty id list is a no-op.

A filtered similarity search on an HNSW or IVFFlat index is post-filtered by PostgreSQL: the index yields its nearest candidates (`hnsw.ef_search`, default 40) and the filter is applied to those, so a selective filter can return fewer rows than requested. On pgvector 0.8 or later the store therefore runs every similarity search with the index's iterative scan enabled (`iterative_scan`, default `RELAXED_ORDER`, applied with `SET LOCAL` in the search's own transaction block), which keeps scanning until `limit` rows match. Set it to `OFF` to keep the server settings, or pass `iterative_scan` in the query's extra arguments to override it for one query. The same setting lets an unfiltered HNSW search return more than `hnsw.ef_search` (default 40) rows. Older pgvector versions fall back to the plain scan.

HNSW and IVFFlat indexes support at most 2000 dimensions, so `createCollectionIfNotExists` rejects wider vectors unless `index_type` is `NONE`; existing tables of any width can be queried. Set `socket_timeout_s` when a job must fail over instead of waiting on an unresponsive server, keeping it above the longest index build you expect. The JDBC driver registers itself with `java.sql.DriverManager` when it is loaded; on a long-lived session cluster that receives many job submissions, put the Flink Agents dist jar in Flink's `lib/` directory rather than in each job jar, as with any JDBC driver, so the driver is loaded once. An IVFFlat index built on an empty table has untrained centroids, so load the data first or run `REINDEX` afterwards; HNSW has no such requirement. Names are quoted as given and therefore matched case-sensitively.

Results are returned nearest first (hits from a relaxed iterative scan are re-sorted before they are returned). The score on each document depends on the metric: the cosine similarity for `COSINE` and the inner product for `IP` (higher is better), and `1 / (1 + Euclidean distance)` for `L2`. A per-query `metric_type` argument overrides the metric, but the vector index is only used when it matches the index's operator class.

#### Usage Example

{{< tabs "pgvector Usage Example" >}}

{{< tab "Java" >}}

```java
@VectorStore
public static ResourceDescriptor vectorStore() {
    return ResourceDescriptor.Builder.newBuilder(ResourceName.VectorStore.PGVECTOR_VECTOR_STORE)
            .addInitialArgument("embedding_model", "embeddingModel")
            .addInitialArgument("uri", "jdbc:postgresql://localhost:5432/postgres")
            .addInitialArgument("username", "postgres")
            .addInitialArgument("password", "postgres")
            .addInitialArgument("collection", "my_documents")
            .addInitialArgument("dims", 1536)
            .addInitialArgument("metric_type", "COSINE")
            .addInitialArgument("index_type", "HNSW")
            .addInitialArgument("index_params", Map.of("m", 16, "ef_construction", 64))
            .build();
}
```

{{< /tab >}}

{{< /tabs >}}
