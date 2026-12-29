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
 * Annotation to mark a field or method as a tool resource that should be managed by the agent plan.
 *
 * <p>An annotated field can hold a tool descriptor or a serializable tool instance. Its field name
 * becomes the resource name. Annotated methods must be static and are wrapped as FunctionTool
 * resources.
 */
@Stable(since = ApiVersions.V1_0_0)
@Target({ElementType.FIELD, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface Tool {
    /**
     * Describes a tool declared on a method. The description defaults to an empty string. For
     * fields, the plan uses the tool's own metadata and ignores this attribute.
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
