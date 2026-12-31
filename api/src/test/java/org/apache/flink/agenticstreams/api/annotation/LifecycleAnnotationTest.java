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

import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies that declarations expose lifecycle metadata without changing Java inheritance. */
class LifecycleAnnotationTest {

    @Test
    void supportsDocumentedRuntimeMarkersOnTypesAndMembers() throws Exception {
        for (Class<? extends Annotation> marker :
                List.of(Stable.class, Experimental.class, Internal.class)) {
            assertThat(marker.isAnnotationPresent(Documented.class)).isTrue();
            assertThat(marker.getAnnotation(Retention.class).value())
                    .isEqualTo(RetentionPolicy.RUNTIME);
            assertThat(marker.getAnnotation(Target.class).value())
                    .containsExactlyInAnyOrder(
                            ElementType.TYPE,
                            ElementType.METHOD,
                            ElementType.CONSTRUCTOR,
                            ElementType.FIELD);
            assertThat(marker.isAnnotationPresent(Inherited.class)).isFalse();
        }
        assertThat(Example.class.getDeclaredAnnotation(Stable.class).since()).isEqualTo("1.0.0");
        assertThat(
                        Example.class
                                .getDeclaredConstructor()
                                .getDeclaredAnnotation(Stable.class)
                                .since())
                .isEqualTo("1.0.0");
        assertThat(Example.class.getDeclaredField("HELPER").isAnnotationPresent(Internal.class))
                .isTrue();
    }

    @Test
    void preservesExplicitMemberClassificationSeparatelyFromEnclosingType() throws Exception {
        Method existing = Example.class.getDeclaredMethod("existing");
        assertThat(existing.getDeclaredAnnotations()).isEmpty();
        assertThat(existing.getDeclaringClass().getDeclaredAnnotation(Stable.class).since())
                .isEqualTo("1.0.0");

        Field added = Example.class.getDeclaredField("ADDED");
        assertThat(added.getDeclaredAnnotation(Experimental.class).since()).isEqualTo("1.1.0");
        assertThat(added.getDeclaredAnnotation(Experimental.class).inProgress()).isFalse();
        assertThat(added.getDeclaredAnnotation(Stable.class)).isNull();

        Experimental incomplete =
                Example.class
                        .getDeclaredMethod("incomplete")
                        .getDeclaredAnnotation(Experimental.class);
        assertThat(incomplete.inProgress()).isTrue();
        assertThat(incomplete.since()).isEmpty();
    }

    @Test
    void keepsOriginalClassificationWhenDeprecated() throws Exception {
        Method old = Example.class.getDeclaredMethod("old");
        assertThat(old.getDeclaredAnnotation(Stable.class).since()).isEqualTo("1.0.0");
        assertThat(old.getDeclaredAnnotation(Deprecated.class).since()).isEqualTo("1.2.0");
        assertThat(new Example().old()).isEqualTo("still supported");
    }

    @Test
    void doesNotAutomaticallyClassifySubclassesOrOverrides() throws Exception {
        assertThat(Child.class.getAnnotation(Stable.class)).isNull();
        assertThat(Child.class.getDeclaredMethod("old").getDeclaredAnnotations()).isEmpty();
        assertThat(Unmarked.class.getDeclaredAnnotations()).isEmpty();
    }

    @Test
    void nestedTypesExposeTheirLexicalOwner() {
        assertThat(Example.Nested.class.getDeclaredAnnotations()).isEmpty();
        assertThat(
                        Example.Nested.class
                                .getEnclosingClass()
                                .getDeclaredAnnotation(Stable.class)
                                .since())
                .isEqualTo("1.0.0");
    }

    @Stable(since = ApiVersions.V1_0_0)
    private static class Example {
        @Experimental(since = "1.1.0")
        public static final String ADDED = "added";

        @Internal public static final String HELPER = "helper";

        @Stable(since = ApiVersions.V1_0_0)
        public Example() {}

        public void existing() {}

        @Experimental(inProgress = true)
        public void incomplete() {}

        @Stable(since = ApiVersions.V1_0_0)
        @Deprecated(since = "1.2.0")
        public String old() {
            return "still supported";
        }

        public static class Nested {}
    }

    private static class Child extends Example {
        @Override
        public String old() {
            return "overridden";
        }
    }

    private static class Unmarked {}
}
