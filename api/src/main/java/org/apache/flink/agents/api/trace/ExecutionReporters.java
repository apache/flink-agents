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
package org.apache.flink.agents.api.trace;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.context.RunnerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.util.Map;
import java.util.UUID;

/**
 * Helpers for reporting the creation, start, and outcome of calls made within an Action through a
 * {@link RunnerContext} that implements {@link ExecutionReporter}.
 *
 * <p>The reserved entity type {@code agent_run} is rejected before delivery. Contexts that do not
 * implement this capability are ignored.
 *
 * <p>Creation and start helpers without an execution ID allocate and return a new call's ID, even
 * when its report is ignored. Retain that ID for subsequent reports about the same call, including
 * repeated observations. Helpers receiving an execution ID preserve it.
 *
 * <p>These helpers are best-effort: reporter failures are ignored so reporting never changes Action
 * success or failure. When reporting a failed call, reporter failures are also attached as
 * suppressed exceptions to the business error so callers that later throw that error can still
 * inspect the reporting failure.
 */
@Experimental(since = ApiVersions.V1_0_0)
public final class ExecutionReporters {

    private static final Logger LOG = LoggerFactory.getLogger(ExecutionReporters.class);

    private static final Map<String, Object> EMPTY_METADATA = Map.of();

    private ExecutionReporters() {}

    /** Reports a new call's creation and returns its execution ID. */
    public static String created(RunnerContext ctx, String entityType, String entityName) {
        return created(ctx, entityType, entityName, EMPTY_METADATA);
    }

    /** Reports a new call's creation and returns its execution ID. */
    public static String created(
            RunnerContext ctx,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata) {
        String executionId = UUID.randomUUID().toString();
        created(ctx, executionId, entityType, entityName, entityMetadata);
        return executionId;
    }

    public static void created(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata) {
        report(
                ctx,
                entityType,
                reporter ->
                        reporter.reportExecutionCreated(
                                executionId, entityType, entityName, entityMetadata),
                null);
    }

    /** Reports a new call's start and returns its execution ID. */
    public static String started(RunnerContext ctx, String entityType, String entityName) {
        return started(ctx, entityType, entityName, EMPTY_METADATA);
    }

    /** Reports a new call's start and returns its execution ID. */
    public static String started(
            RunnerContext ctx,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata) {
        String executionId = UUID.randomUUID().toString();
        started(ctx, executionId, entityType, entityName, entityMetadata);
        return executionId;
    }

    public static void started(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata) {
        report(
                ctx,
                entityType,
                reporter ->
                        reporter.reportExecutionStarted(
                                executionId, entityType, entityName, entityMetadata),
                null);
    }

    /** Reports a new call's start at the supplied timestamp and returns its execution ID. */
    public static String startedAt(
            RunnerContext ctx,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            String timestamp) {
        String executionId = UUID.randomUUID().toString();
        startedAt(ctx, executionId, entityType, entityName, entityMetadata, timestamp);
        return executionId;
    }

    public static void startedAt(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            String timestamp) {
        report(
                ctx,
                entityType,
                reporter ->
                        reporter.reportExecutionStartedAt(
                                executionId, entityType, entityName, entityMetadata, timestamp),
                null);
    }

    public static void succeeded(
            RunnerContext ctx, String executionId, String entityType, String entityName) {
        succeeded(ctx, executionId, entityType, entityName, EMPTY_METADATA);
    }

    public static void succeeded(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata) {
        report(
                ctx,
                entityType,
                reporter ->
                        reporter.reportExecutionSucceeded(
                                executionId, entityType, entityName, entityMetadata),
                null);
    }

    public static void succeededAt(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            String timestamp) {
        report(
                ctx,
                entityType,
                reporter ->
                        reporter.reportExecutionSucceededAt(
                                executionId, entityType, entityName, entityMetadata, timestamp),
                null);
    }

    public static void failed(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            Throwable error,
            @Nullable String problemCategory) {
        failed(ctx, executionId, entityType, entityName, EMPTY_METADATA, error, problemCategory);
    }

    public static void failed(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            Throwable error,
            @Nullable String problemCategory) {
        report(
                ctx,
                entityType,
                reporter ->
                        reporter.reportExecutionFailed(
                                executionId,
                                entityType,
                                entityName,
                                entityMetadata,
                                error,
                                problemCategory),
                error);
    }

    public static void failedAt(
            RunnerContext ctx,
            String executionId,
            String entityType,
            String entityName,
            Map<String, Object> entityMetadata,
            Throwable error,
            @Nullable String problemCategory,
            String timestamp) {
        report(
                ctx,
                entityType,
                reporter ->
                        reporter.reportExecutionFailedAt(
                                executionId,
                                entityType,
                                entityName,
                                entityMetadata,
                                error,
                                problemCategory,
                                timestamp),
                error);
    }

    /** Rejects attempts to impersonate the operator before best-effort report delivery. */
    @Internal
    public static void checkEntityType(String entityType) {
        if (ExecutionReporter.EntityTypes.AGENT_RUN.equals(entityType)) {
            throw new IllegalArgumentException(
                    "Entity type 'agent_run' is reserved for the runtime.");
        }
    }

    private static void report(
            RunnerContext ctx,
            String entityType,
            ReporterCall reporterCall,
            @Nullable Throwable businessError) {
        checkEntityType(entityType);
        if (ctx instanceof ExecutionReporter) {
            try {
                reporterCall.report((ExecutionReporter) ctx);
            } catch (Exception reportError) {
                if (businessError != null && businessError != reportError) {
                    businessError.addSuppressed(reportError);
                }
                LOG.debug("Execution reporting failed and was ignored.", reportError);
            }
        }
    }

    @FunctionalInterface
    private interface ReporterCall {
        void report(ExecutionReporter reporter) throws Exception;
    }
}
