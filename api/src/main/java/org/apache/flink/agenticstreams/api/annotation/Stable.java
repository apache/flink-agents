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
 * Marks a supported API whose source compatibility is maintained under the API compatibility
 * policy.
 *
 * <p>Unmarked members may use the classification and version of their enclosing type. An explicit
 * member marker takes precedence. Newly added members of published types must explicitly use {@link
 * Experimental} instead of inheriting {@code Stable}.
 *
 * <p>This annotation is not inherited by subclasses or overriding methods. Retiring an API adds
 * {@link Deprecated} without replacing this marker. Java binary compatibility is not guaranteed.
 */
@Internal
@Documented
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.FIELD})
@Retention(RetentionPolicy.RUNTIME)
public @interface Stable {
    /** First official release under this classification; must be nonempty. */
    String since();
}
