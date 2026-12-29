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

package org.apache.flink.agenticstreams.api.skills;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.SerializableResource;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Configuration resource describing where to load agent skills from.
 *
 * <p>The single field {@code sources} holds an ordered list of {@link SkillSourceSpec} entries.
 * Each entry has a {@code scheme} (e.g. {@code "local"}, {@code "url"}, {@code "classpath"}, {@code
 * "package"}) and a scheme-specific {@code params} map. Use one of the factory methods to construct
 * a {@link Skills} resource:
 *
 * <ul>
 *   <li>{@link #fromLocalDir(String...)} for local directories or {@code .zip} files
 *   <li>{@link #fromUrl(String...)} for HTTPS URLs pointing to a {@code .zip}
 *   <li>{@link #fromClasspath(String...)} for resources on the classpath
 *   <li>{@link #fromPackage(String, String)} for resources in installed Python packages
 * </ul>
 *
 * <p>{@link #combine(Skills...)} joins sources built by different factory methods into one
 * resource.
 *
 * <p>Cross-language sources are resolved through the runtime bridge during execution. Declaring a
 * Python package source requires an embedded Python runtime on the task.
 *
 * <p>Multiple {@code @Skills} declarations on the same agent are merged at plan-build time;
 * duplicate {@link SkillSourceSpec} entries (same {@code scheme} and {@code params}) are collapsed.
 */
@Stable(since = ApiVersions.V1_0_0)
@JsonIgnoreProperties(
        ignoreUnknown = true,
        value = {"metricGroup"})
public class Skills extends SerializableResource {

    /** Reserved resource name under which AgentPlan registers the merged Skills config. */
    @Internal public static final String SKILLS_CONFIG = "_skills_config";

    /** Reserved name of the built-in skill loader tool. */
    @Internal public static final String LOAD_SKILL_TOOL = "load_skill";

    private final List<SkillSourceSpec> sources;

    /** Required by Jackson. */
    @Internal
    public Skills() {
        this.sources = Collections.emptyList();
    }

    @JsonCreator
    @Internal
    public Skills(@JsonProperty("sources") List<SkillSourceSpec> sources) {
        this.sources = sources == null ? Collections.emptyList() : List.copyOf(sources);
    }

    /**
     * Create a {@link Skills} resource from one or more local paths.
     *
     * <p>Each path may be a directory whose immediate subdirectories each contain a {@code
     * SKILL.md} file, or a {@code .zip} file whose top-level entries are the skill subdirectories.
     */
    public static Skills fromLocalDir(String... paths) {
        return new Skills(
                Arrays.stream(paths)
                        .map(p -> new SkillSourceSpec("local", Map.of("path", p)))
                        .collect(Collectors.toList()));
    }

    /**
     * Create a {@link Skills} resource from one or more HTTPS URLs.
     *
     * <p>Each URL must point to a {@code .zip} whose top level is the baseDir.
     */
    public static Skills fromUrl(String... urls) {
        return new Skills(
                Arrays.stream(urls)
                        .map(
                                u -> {
                                    SkillUrlUtils.validate(u, false);
                                    return new SkillSourceSpec("url", Map.of("url", u));
                                })
                        .collect(Collectors.toList()));
    }

    /**
     * Create a {@link Skills} resource from an HTTPS URL pinned to a SHA-256 digest.
     *
     * <p>The digest is verified against the downloaded archive before extraction.
     */
    public static Skills fromUrlWithSha256(String url, String sha256) {
        return urlSource(url, sha256, false);
    }

    /**
     * Create a {@link Skills} resource that explicitly permits plain HTTP transport.
     *
     * <p>This compatibility escape hatch should be used only on trusted networks. Prefer {@link
     * #fromUrl(String...)} with HTTPS.
     */
    public static Skills fromUrlUnsafe(String... urls) {
        return new Skills(
                Arrays.stream(urls)
                        .map(
                                u -> {
                                    SkillUrlUtils.validate(u, true);
                                    return new SkillSourceSpec(
                                            "url", Map.of("url", u, "allow_insecure_http", "true"));
                                })
                        .collect(Collectors.toList()));
    }

    /**
     * Create a digest-pinned {@link Skills} resource that explicitly permits plain HTTP transport.
     */
    public static Skills fromUrlUnsafeWithSha256(String url, String sha256) {
        return urlSource(url, sha256, true);
    }

    private static Skills urlSource(String url, String sha256, boolean allowInsecureHttp) {
        SkillUrlUtils.validate(url, allowInsecureHttp);
        if (sha256 == null || !sha256.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException(
                    "sha256 must contain exactly 64 hexadecimal characters");
        }
        Map<String, String> params =
                allowInsecureHttp
                        ? Map.of("url", url, "sha256", sha256, "allow_insecure_http", "true")
                        : Map.of("url", url, "sha256", sha256);
        return new Skills(List.of(new SkillSourceSpec("url", params)));
    }

    /**
     * Create a {@link Skills} resource from one or more classpath resource paths.
     *
     * <p>Each resource may be a directory (e.g. under {@code src/main/resources/skills}) or a
     * {@code .zip} file. When packaged into a JAR, the resource is loaded via the thread context
     * class loader and materialized to a temp directory at runtime.
     */
    public static Skills fromClasspath(String... resources) {
        return new Skills(
                Arrays.stream(resources)
                        .map(r -> new SkillSourceSpec("classpath", Map.of("resource", r)))
                        .collect(Collectors.toList()));
    }

    /**
     * Load a directory or zip resource from an installed Python package. Requires the embedded
     * Python runtime and the package on the task's Python path.
     */
    public static Skills fromPackage(String packageName, String resource) {
        return new Skills(
                List.of(
                        new SkillSourceSpec(
                                "package", Map.of("package", packageName, "resource", resource))));
    }

    /**
     * Combine the sources of several {@link Skills} resources into one, in argument order. Use this
     * to declare sources of different kinds, such as a local directory and a URL, as one value.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public static Skills combine(Skills... skills) {
        return new Skills(
                Arrays.stream(skills)
                        .flatMap(s -> s.getSources().stream())
                        .collect(Collectors.toList()));
    }

    @JsonProperty("sources")
    @Internal
    public List<SkillSourceSpec> getSources() {
        return sources;
    }

    @JsonIgnore
    @Override
    public ResourceType getResourceType() {
        return ResourceType.SKILLS;
    }
}
