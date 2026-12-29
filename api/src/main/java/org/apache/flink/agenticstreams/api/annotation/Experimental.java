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

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a public API that may change incompatibly in minor or major releases.
 *
 * <p>Patch releases within the same minor series maintain compatibility. New user-facing APIs and
 * new members of published types must explicitly use this classification.
 *
 * <p>Use {@code @Experimental(inProgress = true)} without {@code since} for incomplete features.
 * Once complete and consistent across applicable Java/Python/YAML interfaces, remove {@code
 * inProgress} and set {@code since} to that release. An unmarked member may use its enclosing
 * type's classification and lifecycle metadata; an explicit marker replaces that whole
 * classification. Subclasses and overriding methods do not inherit this annotation.
 */
@Internal
@Documented
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.FIELD})
@Retention(RetentionPolicy.RUNTIME)
public @interface Experimental {
    /** First official release under this classification; required unless {@link #inProgress()}. */
    String since() default "";

    /** Whether the feature is incomplete. When true, {@link #since()} must be empty. */
    boolean inProgress() default false;
}
