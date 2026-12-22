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

/** Shared field names for metadata reported with an LLM request. */
@Experimental(since = ApiVersions.V1_0_0)
public final class LLMExecutionMetadataKeys {

    public static final String MODEL = "model";
    public static final String USAGE = "usage";

    public static final String PROVIDER_ROUTING = "providerRouting";
    public static final String REQUESTED_GROUP = "requestedGroup";
    public static final String REPORTED_GROUP = "reportedGroup";
    public static final String FALLBACK = "fallback";

    private LLMExecutionMetadataKeys() {}
}
