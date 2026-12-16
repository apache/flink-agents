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

package org.apache.flink.agents.api.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Annotation to mark a field or method as a tool resource that should be managed by the agent plan.
 *
 * <p>Fields annotated with @Tool will be scanned during agent plan creation and corresponding
 * resource providers will be created to manage the tool instances. Methods annotated with @Tool
 * must be static and will be wrapped as FunctionTool resources.
 */
@Target({ElementType.FIELD, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface Tool {
    /**
     * The description of the tool. If not provided, the field/method name will be used.
     *
     * @return the description of the tool
     */
    String description() default "";
    /** Hooks run before each call, in declaration order. */
    @Experimental(since = ApiVersions.V1_0_0)
    String[] preHooks() default {};
    /** Hooks run after a result is available, in declaration order. */
    @Experimental(since = ApiVersions.V1_0_0)
    String[] postHooks() default {};
}
