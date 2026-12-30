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

import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.api.annotation.ApiStabilityMarkerCheck.check;
import static org.apache.flink.agenticstreams.api.annotation.ApiStabilityMarkerCheck.classification;
import static org.apache.flink.agenticstreams.api.annotation.ApiStabilityMarkerCheck.moduleTypes;
import static org.apache.flink.agenticstreams.api.annotation.ApiStabilityMarkerCheck.ownClassification;
import static org.assertj.core.api.Assertions.assertThat;

/** Run from the API test jar in each integration module by the API stability job. */
class ResourceOptionMarkerCheck {

    @Test
    void everyInitializationOptionHasValidMarkers() throws Exception {
        List<String> problems = new ArrayList<>();
        for (Class<?> type : moduleTypes("org.apache.flink.agenticstreams.integrations")) {
            checkOptions(type, problems);
        }
        assertThat(problems).as("Invalid ResourceOption stability markers").isEmpty();
    }

    private static void checkOptions(Class<?> type, List<String> problems) {
        if (!ResourceConfiguration.class.isAssignableFrom(type)) {
            return;
        }
        // Check inherited options once, where they were declared, with that class's default.
        String inherited = classification(type);
        boolean hasOptions = false;
        for (Field field : type.getDeclaredFields()) {
            if (field.getType() != ResourceOption.class
                    || !Modifier.isPublic(field.getModifiers())) {
                continue;
            }
            hasOptions = true;
            String name = type.getName() + "#" + field.getName();
            if (inherited == null && ownClassification(field) == null) {
                problems.add(name + ": missing stability marker");
            }
            check(name, field, inherited, problems);
        }
        if (hasOptions) {
            for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
                check(c.getName(), c, classification(c.getEnclosingClass()), problems);
                if (ownClassification(c) != null) {
                    break;
                }
            }
        }
    }

    @Test
    void checksDeclarationsAndOverridesOnlyOnConfigurations() {
        List<String> problems = new ArrayList<>();
        checkOptions(DefaultOptions.class, problems);
        checkOptions(UnmarkedOptions.class, problems);
        checkOptions(InvalidDefault.class, problems);
        checkOptions(Provider.class, problems);
        assertThat(problems)
                .containsExactlyInAnyOrder(
                        DefaultOptions.class.getName()
                                + "#INVALID: only a @Stable declaration can be @Deprecated",
                        UnmarkedOptions.class.getName() + "#MISSING: missing stability marker",
                        InvalidDefault.class.getName()
                                + ": @Stable(since) must be a release version such as 1.0.0");
    }

    @Experimental(since = "1.0.0")
    private static class DefaultOptions extends ResourceConfiguration {
        public static final ResourceOption<String> INHERITED = null;

        @Stable(since = "1.0.0")
        @Deprecated(since = "1.1.0")
        public static final ResourceOption<String> PROMOTED = null;

        @Deprecated(since = "1.1.0")
        public static final ResourceOption<String> INVALID = null;

        DefaultOptions() {
            super(Map.of());
        }
    }

    private static class UnmarkedOptions extends DefaultOptions {
        public static final ResourceOption<String> MISSING = null;

        @Internal public static final ResourceOption<String> EXPLICIT = null;

        private static final ResourceOption<String> PRIVATE = null;
    }

    @Stable(since = "1")
    private static class InvalidDefault extends DefaultOptions {
        public static final ResourceOption<String> OPTION = null;
    }

    private static class Provider {
        public static final ResourceOption<String> PER_CALL = null;
    }
}
