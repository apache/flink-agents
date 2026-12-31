/*
 *
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.flink.agenticstreams.api.annotation;

import org.apache.flink.agenticstreams.api.tools.ToolParameterSource;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Stable(since = ApiVersions.V1_0_0)
@Target({ElementType.PARAMETER, ElementType.FIELD, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ToolParam {

    /**
     * Whether the argument must be supplied when no {@link #defaultValue()} is declared. If false
     * and no default is declared, {@link #nullable()} must be true and an omitted argument receives
     * {@code null}.
     */
    boolean required() default true;

    /**
     * The name of the tool argument.
     *
     * @return a string representing the name of the argument, which can be used to identify it in
     *     the tool's context.
     */
    String name() default "";

    /**
     * The description of the tool argument.
     *
     * @return a string describing the argument, which can be used to provide context or usage
     *     information.
     */
    String description() default "";

    /** Sentinel indicating that no default was declared. */
    @Internal String NO_DEFAULT = "\u0000";

    /**
     * JSON value used when the argument is omitted, including quotes for strings. Declaring a
     * default makes the argument optional even when {@link #required()} is true.
     */
    String defaultValue() default NO_DEFAULT;

    /**
     * Whether the argument accepts an explicit {@code null}. This alone does not allow omission.
     * Primitive parameters cannot be nullable.
     */
    boolean nullable() default false;

    /** Inclusive numeric bounds, expressed as decimal numbers. */
    String minimum() default "";

    String maximum() default "";

    /** String and array size bounds. A negative bound means unspecified. */
    int minLength() default -1;

    int maxLength() default -1;

    int minItems() default -1;

    int maxItems() default -1;

    /**
     * Whether this argument is injected by the framework at tool execution time.
     *
     * <p>Injected arguments are hidden from the model-facing tool schema.
     *
     * @return true if the argument is injected by the framework
     */
    @Experimental(since = ApiVersions.V1_0_0)
    boolean injected() default false;

    /**
     * Source used to resolve an injected argument.
     *
     * <p>Defaults to sensory memory so omitted sources read from the current request context.
     *
     * <p>Ignored unless {@link #injected()} is true.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    ToolParameterSource source() default ToolParameterSource.SENSORY_MEMORY;

    /**
     * Key or path used by {@link #source()} to resolve an injected argument. When empty, the tool
     * parameter name is used.
     *
     * <p>Ignored unless {@link #injected()} is true.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    String key() default "";
}
