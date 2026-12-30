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

import java.io.IOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the Java code APIs of the {@code api} module: every public type under {@code
 * org.apache.flink.agenticstreams.api} resolves a stability classification, either its own marker
 * or the nearest enclosing type's, every marker carries valid lifecycle metadata, and only a
 * declaration that is {@code @Stable}, by its own or an enclosing marker, is {@code @Deprecated}.
 * Members inherit their type's classification, so a declaration can only be unmarked when its type
 * is.
 *
 * <p>The class name does not end in {@code Test}, so regular test runs skip it. The {@code
 * api_stability} CI job runs it once: {@code mvn -pl api test -Dtest=ApiStabilityMarkerCheck}.
 */
class ApiStabilityMarkerCheck {

    private static final String API_PACKAGE = "org.apache.flink.agenticstreams.api";
    private static final Pattern VERSION = Pattern.compile("\\d+\\.\\d+\\.\\d+");

    @Test
    void everyApiTypeResolvesAClassification() throws Exception {
        Set<String> unmarked = new TreeSet<>();
        for (Class<?> type : apiTypes()) {
            if (classification(type) == null) {
                unmarked.add(type.getName());
            }
        }
        assertThat(unmarked)
                .as(
                        "API types without a stability marker; mark them @Stable, @Experimental or"
                                + " @Internal (see contribution-guides/api-stability-guidelines.md)")
                .isEmpty();
    }

    @Test
    void everyMarkerCarriesValidMetadata() throws Exception {
        List<String> problems = new ArrayList<>();
        for (Class<?> type : apiTypes()) {
            check(type.getName(), type, classification(type.getEnclosingClass()), problems);
            for (Member member : apiMembers(type)) {
                check(describe(member), (AnnotatedElement) member, classification(type), problems);
            }
        }
        assertThat(problems).as("Invalid stability or deprecation metadata").isEmpty();
    }

    @Test
    void reportsInvalidMetadataAndResolvesEnclosingClassification() {
        assertThat(problems(ValidStable.class)).isEmpty();
        assertThat(problems(InProgress.class)).isEmpty();
        assertThat(problems(TwoMarkers.class)).singleElement().asString().contains("more than one");
        assertThat(problems(ShortVersion.class))
                .singleElement()
                .asString()
                .contains("@Stable(since)");
        assertThat(problems(InProgressWithSince.class))
                .singleElement()
                .asString()
                .contains("must not set since");
        assertThat(problems(ExperimentalWithoutSince.class))
                .singleElement()
                .asString()
                .contains("inProgress = true");
        assertThat(problems(DeprecatedWithoutSince.class))
                .singleElement()
                .asString()
                .contains("@Deprecated(since)");
        assertThat(problems(DeprecatedExperimental.class))
                .singleElement()
                .asString()
                .contains("only a @Stable declaration can be @Deprecated");
        assertThat(problems(ValidStable.Nested.class)).isEmpty();
        assertThat(memberProblems(ValidStable.class)).isEmpty();
        assertThat(memberProblems(ExperimentalWithDeprecatedMember.class))
                .containsExactly(
                        ExperimentalWithDeprecatedMember.class.getName()
                                + "#old(): only a @Stable declaration can be @Deprecated");

        assertThat(classification(ValidStable.Nested.class)).isEqualTo("Stable");
        assertThat(classification(Unmarked.class)).isNull();
    }

    private static List<String> problems(Class<?> type) {
        List<String> problems = new ArrayList<>();
        check(type.getSimpleName(), type, classification(type.getEnclosingClass()), problems);
        return problems;
    }

    private static List<String> memberProblems(Class<?> type) {
        List<String> problems = new ArrayList<>();
        for (Member member : apiMembers(type)) {
            check(describe(member), (AnnotatedElement) member, classification(type), problems);
        }
        return problems;
    }

    @Stable(since = "1.0.0")
    @Deprecated(since = "1.2.0")
    private static class ValidStable {
        @Deprecated(since = "1.2.0")
        private static class Nested {}

        @Deprecated(since = "1.2.0")
        public void old() {}
    }

    @Experimental(since = "1.0.0")
    @Deprecated(since = "1.1.0")
    private static class DeprecatedExperimental {}

    @Experimental(since = "1.0.0")
    private static class ExperimentalWithDeprecatedMember {
        @Deprecated(since = "1.1.0")
        public void old() {}

        @Stable(since = "1.0.0")
        @Deprecated(since = "1.1.0")
        public void promoted() {}
    }

    @Experimental(inProgress = true)
    private static class InProgress {}

    @Stable(since = "1.0.0")
    @Experimental(since = "1.1.0")
    private static class TwoMarkers {}

    @Stable(since = "1.0")
    private static class ShortVersion {}

    @Experimental(since = "1.1.0", inProgress = true)
    private static class InProgressWithSince {}

    @Experimental
    private static class ExperimentalWithoutSince {}

    @Stable(since = "1.0.0")
    @Deprecated
    private static class DeprecatedWithoutSince {}

    private static class Unmarked {}

    /** The type's own classification, else the nearest enclosing type's, else null. */
    static String classification(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
            String own = ownClassification(c);
            if (own != null) {
                return own;
            }
        }
        return null;
    }

    static String ownClassification(AnnotatedElement element) {
        if (element.isAnnotationPresent(Stable.class)) {
            return "Stable";
        }
        if (element.isAnnotationPresent(Experimental.class)) {
            return "Experimental";
        }
        if (element.isAnnotationPresent(Internal.class)) {
            return "Internal";
        }
        return null;
    }

    /**
     * Adds the problems of an element's markers; {@code inherited} is the classification of the
     * enclosing type, or null.
     */
    static void check(
            String name, AnnotatedElement element, String inherited, List<String> problems) {
        Stable stable = element.getAnnotation(Stable.class);
        Experimental experimental = element.getAnnotation(Experimental.class);
        Internal internal = element.getAnnotation(Internal.class);
        long markers = Stream.of(stable, experimental, internal).filter(m -> m != null).count();
        if (markers > 1) {
            problems.add(name + ": more than one of @Stable, @Experimental and @Internal");
        }
        if (stable != null && !VERSION.matcher(stable.since()).matches()) {
            problems.add(name + ": @Stable(since) must be a release version such as 1.0.0");
        }
        if (experimental != null) {
            if (experimental.inProgress() && !experimental.since().isEmpty()) {
                problems.add(name + ": @Experimental(inProgress = true) must not set since");
            }
            if (!experimental.inProgress() && !VERSION.matcher(experimental.since()).matches()) {
                problems.add(
                        name
                                + ": @Experimental needs since as a release version such as"
                                + " 1.0.0, or inProgress = true");
            }
        }
        Deprecated deprecated = element.getAnnotation(Deprecated.class);
        if (deprecated != null && !VERSION.matcher(deprecated.since()).matches()) {
            problems.add(name + ": @Deprecated(since) must be a release version such as 1.0.0");
        }
        String own = ownClassification(element);
        if (deprecated != null && !"Stable".equals(own != null ? own : inherited)) {
            problems.add(name + ": only a @Stable declaration can be @Deprecated");
        }
    }

    /** Public types under the API package, including nested types of public types. */
    private static List<Class<?>> apiTypes() throws IOException {
        return moduleTypes(API_PACKAGE).stream()
                .filter(ApiStabilityMarkerCheck::isApiType)
                .collect(Collectors.toList());
    }

    /** Production types in the current Maven module, loaded without running initializers. */
    static List<Class<?>> moduleTypes(String packageName) throws IOException {
        Path classes = Paths.get(System.getProperty("user.dir"), "target", "classes");
        Path root = classes.resolve(packageName.replace('.', '/'));
        List<Class<?>> types = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file :
                    files.filter(f -> f.toString().endsWith(".class"))
                            .sorted()
                            .collect(Collectors.toList())) {
                String name =
                        classes.relativize(file)
                                .toString()
                                .replace(file.getFileSystem().getSeparator(), ".")
                                .replaceAll("\\.class$", "");
                if (name.endsWith("package-info") || name.endsWith("module-info")) {
                    continue;
                }
                types.add(load(name));
            }
        }
        return types;
    }

    private static Class<?> load(String name) {
        try {
            return Class.forName(name, false, ApiStabilityMarkerCheck.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Cannot load " + name, e);
        }
    }

    private static boolean isApiType(Class<?> type) {
        if (type.isAnonymousClass() || type.isLocalClass() || type.isSynthetic()) {
            return false;
        }
        for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
            if (!Modifier.isPublic(c.getModifiers())) {
                return false;
            }
        }
        return true;
    }

    /** Declared public members, and protected ones that subclasses can reach. */
    private static List<Member> apiMembers(Class<?> type) {
        boolean extendable = !Modifier.isFinal(type.getModifiers());
        List<Member> members = new ArrayList<>();
        Stream.of(
                        type.getDeclaredConstructors(),
                        type.getDeclaredMethods(),
                        type.getDeclaredFields())
                .flatMap(Stream::of)
                .map(m -> (Member) m)
                .filter(m -> !m.isSynthetic())
                .filter(m -> !(m instanceof Method && ((Method) m).isBridge()))
                .filter(
                        m ->
                                Modifier.isPublic(m.getModifiers())
                                        || (extendable && Modifier.isProtected(m.getModifiers())))
                .forEach(members::add);
        return members;
    }

    private static String describe(Member member) {
        String params = "";
        if (member instanceof java.lang.reflect.Executable) {
            params =
                    Stream.of(((java.lang.reflect.Executable) member).getParameterTypes())
                            .map(Class::getTypeName)
                            .collect(Collectors.joining(",", "(", ")"));
        }
        String name = member instanceof java.lang.reflect.Constructor ? "<init>" : member.getName();
        return member.getDeclaringClass().getName() + "#" + name + params;
    }
}
