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

package org.apache.flink.agenticstreams.integrations.vectorstores.opensearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.flink.agenticstreams.api.RetryExecutor;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.CollectionManageableVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.Auth;
import org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.ServiceType;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.signer.Aws4Signer;
import software.amazon.awssdk.auth.signer.params.Aws4SignerParams;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;

import javax.annotation.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.AUTH;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.CONTENT_FIELD;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.DIMS;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.INDEX;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.MAX_BULK_MB;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.PASSWORD;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.REGION;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.SERVICE_TYPE;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.USERNAME;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.VECTOR_FIELD;
import static org.apache.flink.agenticstreams.integrations.vectorstores.opensearch.OpenSearchVectorStoreConfiguration.validateIndex;

/**
 * OpenSearch vector store supporting both OpenSearch Serverless (AOSS) and OpenSearch Service
 * domains, with IAM (SigV4) or basic auth.
 *
 * <p>Implements {@link CollectionManageableVectorStore}: collections map to OpenSearch indices.
 * OpenSearch does not natively support attaching arbitrary metadata to an index, so this
 * implementation does not persist any collection-level metadata — callers needing per-document
 * attributes should put them on the documents themselves.
 *
 * <p>See {@link OpenSearchVectorStoreConfiguration} for the initialization parameters. An embedding
 * model is optional when callers supply vectors.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * @VectorStore
 * public static ResourceDescriptor opensearchStore() {
 *     return ResourceDescriptor.Builder.newBuilder(OpenSearchVectorStore.class.getName())
 *             .addInitialArgument("embedding_model", "bedrockEmbeddingSetup")
 *             .addInitialArgument("endpoint", "https://my-domain.us-east-1.es.amazonaws.com")
 *             .addInitialArgument("index", "my-vectors")
 *             .addInitialArgument("service_type", "domain")
 *             .addInitialArgument("auth", "iam")
 *             .addInitialArgument("dims", 1024)
 *             .build();
 * }
 * }</pre>
 */
public class OpenSearchVectorStore extends BaseVectorStore
        implements CollectionManageableVectorStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final int DEFAULT_GET_LIMIT = 10000;

    private static final ResourceOption<Integer> K =
            ResourceOption.builder("k", Integer.class)
                    .constraint(NumericRange.atLeast(1))
                    .description("Number of nearest neighbors. Defaults to the query limit.")
                    .build();
    private static final ResourceOption<Float> MIN_SCORE =
            ResourceOption.builder("min_score", Float.class)
                    .constraint(NumericRange.greaterThan(0.0f))
                    .description(
                            "Minimum similarity score for radial search. Cannot be combined with"
                                    + " k.")
                    .build();
    private static final ResourceOption<Integer> EF_SEARCH =
            ResourceOption.builder("ef_search", Integer.class)
                    .description("HNSW candidate list size for one query.")
                    .build();

    private final OpenSearchVectorStoreConfiguration config;
    private final String vectorField;
    private final String contentField;
    private final Region region;
    private final boolean serverless;
    private final boolean useIamAuth;
    private final @Nullable String basicAuthHeader;
    private final long maxBulkBytes;

    private final SdkHttpClient httpClient;
    // TODO: Aws4Signer is legacy; migrate to AwsV4HttpSigner from http-auth-aws in a follow-up.
    private final Aws4Signer signer;
    private final DefaultCredentialsProvider credentialsProvider;
    private final RetryExecutor retryExecutor;

    public OpenSearchVectorStore(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                new OpenSearchVectorStoreConfiguration(descriptor.getInitialArguments()),
                resourceContext);
    }

    private OpenSearchVectorStore(
            OpenSearchVectorStoreConfiguration config, ResourceContext resourceContext) {
        super(config, resourceContext);
        this.config = config;
        this.vectorField = config.get(VECTOR_FIELD);
        this.contentField = config.get(CONTENT_FIELD);
        this.region = Region.of(config.get(REGION));
        this.serverless = config.get(SERVICE_TYPE) == ServiceType.SERVERLESS;
        this.useIamAuth = config.get(AUTH) == Auth.IAM;
        this.basicAuthHeader = useIamAuth ? null : basicAuthHeader(config);
        this.maxBulkBytes = config.get(MAX_BULK_MB) * 1024L * 1024L;

        this.httpClient = ApacheHttpClient.create();
        this.signer = Aws4Signer.create();
        this.credentialsProvider = DefaultCredentialsProvider.builder().build();

        this.retryExecutor =
                RetryExecutor.builder()
                        .maxRetries(5)
                        .initialBackoffMs(200)
                        .retryablePredicate(OpenSearchVectorStore::isRetryableStatus)
                        .build();
    }

    private static String basicAuthHeader(OpenSearchVectorStoreConfiguration config) {
        String credentials = config.get(USERNAME) + ":" + config.get(PASSWORD);
        return "Basic "
                + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void close() throws Exception {
        this.httpClient.close();
        this.credentialsProvider.close();
    }

    // ---- CollectionManageableVectorStore ----

    /**
     * Creates the OpenSearch index for the given collection if it does not already exist.
     *
     * <p>OpenSearch does not natively support attaching arbitrary metadata to an index, so any
     * {@code metadata} key in {@code kwargs} is ignored.
     */
    @Override
    public void createCollectionIfNotExists(String name, Map<String, Object> kwargs)
            throws Exception {
        String idx = validateIndex(name);
        if (!indexExists(idx)) {
            createKnnIndex(idx);
        }
    }

    @Override
    public void deleteCollection(String name) throws Exception {
        executeRequest("DELETE", "/" + validateIndex(name), null);
    }

    private boolean indexExists(String idx) {
        try {
            executeRequest("HEAD", "/" + idx, null);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void createKnnIndex(String idx) {
        // Use the FAISS engine with HNSW: it supports both pre-filtered and post-filtered KNN
        // queries (the default NMSLIB engine on AOSS does NOT support filters and rejects
        // queries with "Engine [NMSLIB] does not support filters"), and is the recommended
        // engine for both AOSS VECTORSEARCH collections and OpenSearch Service domains 2.x+.
        String body =
                String.format(
                        "{\"settings\":{\"index\":{\"knn\":true}},"
                                + "\"mappings\":{\"properties\":{\"%s\":{\"type\":\"knn_vector\","
                                + "\"dimension\":%d,"
                                + "\"method\":{\"engine\":\"faiss\",\"name\":\"hnsw\","
                                + "\"space_type\":\"l2\"}},"
                                + "\"%s\":{\"type\":\"text\"},"
                                + "\"metadata\":{\"type\":\"object\"}}}}",
                        vectorField, config.get(DIMS), contentField);
        try {
            executeRequest("PUT", "/" + idx, body);
        } catch (RuntimeException e) {
            if (!e.getMessage().contains("resource_already_exists_exception")) {
                throw e;
            }
        }
        if (serverless) {
            // AOSS index creation is eventually consistent; the index returns 200 on PUT but
            // queries against it can fail with "no such index" for ~5-30s afterward. Give the
            // service a short window to propagate before any read/write hits the index.
            try {
                Thread.sleep(15_000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private String resolveIndex(@Nullable String collection) {
        return collection == null ? getDefaultCollection() : validateIndex(collection);
    }

    // ---- BaseVectorStore ----

    @Override
    public String getDefaultCollection() {
        return config.get(INDEX);
    }

    /** No initialization parameter serves as a default for individual requests. */
    @Override
    public Map<String, Object> getStoreKwargs() {
        return Map.of();
    }

    @Override
    public List<Document> get(
            @Nullable List<String> ids,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            @Nullable Integer limit,
            Map<String, Object> extraArgs)
            throws IOException {
        if (ids != null && ids.isEmpty()) {
            return List.of();
        }
        String idx = resolveIndex(collection);
        ObjectNode body = MAPPER.createObjectNode();
        if (ids != null) {
            ArrayNode idsArray = body.putObject("query").putObject("ids").putArray("values");
            ids.forEach(idsArray::add);
            body.put("size", ids.size());
        } else {
            int effectiveLimit = limit != null ? limit : DEFAULT_GET_LIMIT;
            body.put("size", effectiveLimit);
            JsonNode filterQuery = filtersToBoolQuery(filters);
            if (filterQuery != null) {
                body.set("query", filterQuery);
            } else {
                body.putObject("query").putObject("match_all");
            }
        }
        JsonNode response = executeRequest("POST", "/" + idx + "/_search", body.toString());
        List<Document> docs = new ArrayList<>();
        for (JsonNode hit : response.path("hits").path("hits")) {
            docs.add(documentFromHit(hit, null));
        }
        return docs;
    }

    @Override
    public void delete(
            @Nullable List<String> ids,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> extraArgs)
            throws IOException {
        if (ids != null && ids.isEmpty()) {
            return;
        }
        String idx = resolveIndex(collection);
        ObjectNode body = MAPPER.createObjectNode();
        if (ids != null) {
            ArrayNode idsArray = body.putObject("query").putObject("ids").putArray("values");
            ids.forEach(idsArray::add);
        } else {
            JsonNode filterQuery = filtersToBoolQuery(filters);
            if (filterQuery != null) {
                body.set("query", filterQuery);
            } else {
                body.putObject("query").putObject("match_all");
            }
        }
        executeRequest("POST", "/" + idx + "/_delete_by_query", body.toString());
        refreshIfSupported(idx);
    }

    @Override
    public List<Document> queryEmbedding(
            float[] embedding,
            int limit,
            @Nullable String collection,
            @Nullable Map<String, Object> filters,
            Map<String, Object> args) {
        String idx = resolveIndex(collection);
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive.");
        }
        Integer requestedK = ResourceConfiguration.parse(K, args.get(K.getKey()));
        Float minScore = ResourceConfiguration.parse(MIN_SCORE, args.get(MIN_SCORE.getKey()));
        if (requestedK != null && minScore != null) {
            throw new IllegalArgumentException(
                    "k and min_score cannot both be set in an OpenSearch KNN query.");
        }
        Integer efSearch = ResourceConfiguration.parse(EF_SEARCH, args.get(EF_SEARCH.getKey()));
        try {
            ObjectNode body = MAPPER.createObjectNode();
            body.put(
                    "size",
                    minScore != null || requestedK == null ? limit : Math.min(limit, requestedK));
            ObjectNode knnQuery = body.putObject("query").putObject("knn");
            ObjectNode fieldQuery = knnQuery.putObject(vectorField);
            ArrayNode vectorArray = fieldQuery.putArray("vector");
            for (float v : embedding) {
                vectorArray.add(v);
            }
            // OpenSearch KNN queries require exactly one of k, min_score, or max_distance.
            if (minScore != null) {
                fieldQuery.put("min_score", minScore);
            } else {
                fieldQuery.put("k", requestedK == null ? limit : requestedK);
            }
            if (efSearch != null) {
                fieldQuery.putObject("method_parameters").put("ef_search", efSearch);
            }
            JsonNode rawFilter =
                    args.containsKey("filter_query")
                            ? MAPPER.readTree((String) args.get("filter_query"))
                            : null;
            JsonNode dslFilter = filtersToBoolQuery(filters);
            JsonNode combined = combineQueries(rawFilter, dslFilter);
            if (combined != null) {
                fieldQuery.set("filter", combined);
            }

            JsonNode response = executeRequest("POST", "/" + idx + "/_search", body.toString());
            List<Document> docs = new ArrayList<>();
            for (JsonNode hit : response.path("hits").path("hits")) {
                JsonNode score = hit.path("_score");
                docs.add(documentFromHit(hit, score.isNumber() ? score.floatValue() : null));
            }
            return docs;
        } catch (Exception e) {
            throw new RuntimeException("OpenSearch KNN search failed.", e);
        }
    }

    @Override
    public void updateEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        // OpenSearch's bulk index operation is upsert-by-id, so addEmbedding doubles as update on
        // OpenSearch Service domains. On Amazon OpenSearch Serverless this pattern cannot work:
        // AOSS rejects client-supplied _id in create/index operations, so the addEmbedding path
        // below has to fall back to AOSS-generated ids. With no client-controllable id there is
        // no way to target an existing document, and "updating" would silently insert a new copy
        // instead, which would be worse than failing loudly.
        if (serverless) {
            throw new UnsupportedOperationException(
                    "updateEmbedding is not supported on Amazon OpenSearch Serverless: AOSS does"
                            + " not allow clients to specify document ids, so update-by-id cannot be"
                            + " implemented. Use a provisioned OpenSearch Service domain if you need"
                            + " in-place embedding updates.");
        }
        // BaseVectorStore.update() already enforces that every document carries an id, so
        // addEmbedding will not generate new ones here.
        addEmbedding(documents, collection, extraArgs);
    }

    @Override
    public List<String> addEmbedding(
            List<Document> documents, @Nullable String collection, Map<String, Object> extraArgs)
            throws IOException {
        String idx = resolveIndex(collection);
        if (!indexExists(idx)) {
            createKnnIndex(idx);
        }
        List<String> clientIds = new ArrayList<>();
        // For serverless we accumulate ids returned by AOSS across batches; for provisioned
        // domains we keep returning the client-supplied/generated ids that we sent in _bulk.
        List<String> aossIds = serverless ? new ArrayList<>() : null;
        StringBuilder bulk = new StringBuilder();
        long bulkBytes = 0;

        for (Document doc : documents) {
            String id = doc.getId() != null ? doc.getId() : UUID.randomUUID().toString();
            clientIds.add(id);

            ObjectNode action = MAPPER.createObjectNode();
            ObjectNode indexAction = action.putObject("index").put("_index", idx);
            // Amazon OpenSearch Serverless rejects custom _id in create/index operations
            // ("Document ID is not supported in create/index operation request"). Auto-generated
            // ids are mandatory on AOSS, so for serverless we omit _id here and harvest the
            // AOSS-generated ids out of the _bulk response below.
            if (!serverless) {
                indexAction.put("_id", id);
            }
            String actionLine = action.toString() + "\n";

            ObjectNode source = MAPPER.createObjectNode();
            source.put(contentField, doc.getContent());
            if (doc.getEmbedding() != null) {
                ArrayNode vec = source.putArray(vectorField);
                for (float v : doc.getEmbedding()) {
                    vec.add(v);
                }
            }
            if (doc.getMetadata() != null) {
                source.set("metadata", MAPPER.valueToTree(doc.getMetadata()));
            }
            String sourceLine = source.toString() + "\n";

            long entryBytes = utf8Length(actionLine) + utf8Length(sourceLine);

            if (bulkBytes > 0 && bulkBytes + entryBytes > maxBulkBytes) {
                JsonNode resp = executeRequest("POST", "/_bulk", bulk.toString());
                checkBulkResponse(resp);
                if (aossIds != null) {
                    collectBulkIds(resp, aossIds);
                }
                bulk.setLength(0);
                bulkBytes = 0;
            }

            bulk.append(actionLine).append(sourceLine);
            bulkBytes += entryBytes;
        }

        if (bulkBytes > 0) {
            JsonNode resp = executeRequest("POST", "/_bulk", bulk.toString());
            checkBulkResponse(resp);
            if (aossIds != null) {
                collectBulkIds(resp, aossIds);
            }
        }
        refreshIfSupported(idx);
        return aossIds != null ? aossIds : clientIds;
    }

    private static long utf8Length(String line) {
        return line.getBytes(StandardCharsets.UTF_8).length;
    }

    @SuppressWarnings("unchecked")
    private Document documentFromHit(JsonNode hit, @Nullable Float score) {
        String id = hit.get("_id").asText();
        JsonNode source = hit.get("_source");
        String content = source.has(contentField) ? source.get(contentField).asText() : "";
        Map<String, Object> metadata = new HashMap<>();
        if (source.has("metadata")) {
            metadata = MAPPER.convertValue(source.get("metadata"), Map.class);
        }
        return new Document(content, metadata, id, null, score);
    }

    /**
     * Translate the unified equality-only filter DSL into an OpenSearch {@code bool/must} of {@code
     * term} clauses against {@code metadata.<key>.keyword}, since metadata is stored under the
     * {@code metadata} object and OpenSearch dynamic mapping exposes string fields as {@code
     * <field>.keyword} for exact matching. Returns {@code null} when there is nothing to filter on.
     */
    @Nullable
    private JsonNode filtersToBoolQuery(@Nullable Map<String, Object> filters) {
        if (filters == null || filters.isEmpty()) {
            return null;
        }
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode must = root.putObject("bool").putArray("must");
        for (Map.Entry<String, Object> entry : filters.entrySet()) {
            ObjectNode termWrap = MAPPER.createObjectNode();
            termWrap.putObject("term")
                    .putPOJO("metadata." + entry.getKey() + ".keyword", entry.getValue());
            must.add(termWrap);
        }
        return root;
    }

    /**
     * AND together a raw filter (passed in via {@code extraArgs.filter_query}) and the translated
     * unified-DSL filter under an outer {@code bool/must}. When only one is present it is returned
     * as-is.
     */
    @Nullable
    private JsonNode combineQueries(@Nullable JsonNode raw, @Nullable JsonNode dsl) {
        if (raw == null) {
            return dsl;
        }
        if (dsl == null) {
            return raw;
        }
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode must = root.putObject("bool").putArray("must");
        must.add(raw);
        must.add(dsl);
        return root;
    }

    private JsonNode executeRequest(String method, String path, @Nullable String body) {
        return retryExecutor.execute(
                () -> doExecuteRequest(method, path, body), "OpenSearchRequest");
    }

    /** SHA-256 hex of the given bytes. Required by AOSS as x-amz-content-sha256. */
    private static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }

    /**
     * The OpenSearch _bulk API returns HTTP 200 even when individual items fail (e.g. AOSS
     * rejecting custom _id). The response has {@code errors:true} when any item failed; surface
     * that as an exception so callers don't get silent partial-success behaviour.
     */
    private static void checkBulkResponse(JsonNode resp) {
        if (resp != null && resp.has("errors") && resp.get("errors").asBoolean()) {
            String firstError = "unknown";
            JsonNode items = resp.path("items");
            if (items.isArray()) {
                for (JsonNode it : items) {
                    JsonNode err = it.path("index").path("error");
                    if (!err.isMissingNode()) {
                        firstError = err.toString();
                        break;
                    }
                }
            }
            throw new RuntimeException("OpenSearch _bulk had errors. First: " + firstError);
        }
    }

    /**
     * Extract the {@code _id} from each {@code items[].index} entry of a successful {@code _bulk}
     * response and append to {@code out}. Used on AOSS where ids are server-generated and the
     * caller of {@code add()} needs them in order to later {@code get}/{@code delete} the
     * documents. Caller must invoke {@link #checkBulkResponse(JsonNode)} first.
     */
    private static void collectBulkIds(JsonNode resp, List<String> out) {
        if (resp == null) {
            return;
        }
        JsonNode items = resp.path("items");
        if (!items.isArray()) {
            return;
        }
        for (JsonNode it : items) {
            JsonNode idNode = it.path("index").path("_id");
            if (!idNode.isMissingNode() && !idNode.isNull()) {
                out.add(idNode.asText());
            }
        }
    }

    /**
     * Refreshes the index if the underlying service supports it. Amazon OpenSearch Serverless does
     * NOT expose the {@code _refresh} API and returns 404 — for AOSS we rely on the service's
     * eventual-consistency window (~1-30s) instead.
     */
    private void refreshIfSupported(String idx) {
        if (serverless) {
            return;
        }
        executeRequest("POST", "/" + idx + "/_refresh", null);
    }

    private static boolean isRetryableStatus(Exception e) {
        String msg = e.getMessage();
        return msg != null
                && (msg.contains("(429)") || msg.contains("(503)") || msg.contains("(502)"));
    }

    private JsonNode doExecuteRequest(String method, String path, @Nullable String body) {
        try {
            URI uri = URI.create(config.endpoint() + path);
            SdkHttpFullRequest.Builder reqBuilder =
                    SdkHttpFullRequest.builder()
                            .uri(uri)
                            .method(SdkHttpMethod.valueOf(method))
                            .putHeader("Content-Type", "application/json");

            if (body != null) {
                byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
                reqBuilder.contentStreamProvider(() -> new ByteArrayInputStream(bodyBytes));
                // Amazon OpenSearch Serverless requires both Content-Length and
                // x-amz-content-sha256 on signed write requests. The legacy Aws4Signer
                // does not populate them when the body is supplied via
                // contentStreamProvider, so we set them explicitly. OpenSearch Service
                // domains accept the request with or without these headers.
                reqBuilder.putHeader("Content-Length", String.valueOf(bodyBytes.length));
                if (useIamAuth) {
                    reqBuilder.putHeader("x-amz-content-sha256", sha256Hex(bodyBytes));
                }
            }

            SdkHttpFullRequest request;
            if (useIamAuth) {
                AwsCredentials credentials = credentialsProvider.resolveCredentials();
                Aws4SignerParams signerParams =
                        Aws4SignerParams.builder()
                                .awsCredentials(credentials)
                                .signingName(serverless ? "aoss" : "es")
                                .signingRegion(region)
                                .build();
                request = signer.sign(reqBuilder.build(), signerParams);
            } else {
                request = reqBuilder.putHeader("Authorization", basicAuthHeader).build();
            }

            HttpExecuteRequest.Builder execBuilder = HttpExecuteRequest.builder().request(request);
            if (request.contentStreamProvider().isPresent()) {
                execBuilder.contentStreamProvider(request.contentStreamProvider().get());
            }

            HttpExecuteResponse response = httpClient.prepareRequest(execBuilder.build()).call();
            int statusCode = response.httpResponse().statusCode();

            if ("HEAD".equals(method)) {
                if (statusCode >= 400) {
                    throw new RuntimeException(
                            "OpenSearch HEAD request failed (" + statusCode + ")");
                }
                return MAPPER.createObjectNode().put("status", statusCode);
            }

            String responseBody = new String(response.responseBody().orElseThrow().readAllBytes());

            if (statusCode >= 400) {
                throw new RuntimeException(
                        "OpenSearch request failed (" + statusCode + "): " + responseBody);
            }
            return MAPPER.readTree(responseBody);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("OpenSearch request failed.", e);
        }
    }
}
