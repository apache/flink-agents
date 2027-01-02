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

package org.apache.flink.agenticstreams.api.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a chat model setup managed by the agent plan.
 *
 * <p>Annotate a public static, zero-argument method returning a {@link
 * org.apache.flink.agenticstreams.api.resource.ResourceDescriptor}. The method name becomes the
 * resource name.
 */
@Stable(since = ApiVersions.V1_0_0)
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ChatModelSetup {

    /** Ordered hook names for each model attempt before execution. */
    @Experimental(since = ApiVersions.V1_0_0)
    String[] preHooks() default {};

    /** Ordered hook names for processing the response from each model attempt. */
    @Experimental(since = ApiVersions.V1_0_0)
    String[] postHooks() default {};
}
