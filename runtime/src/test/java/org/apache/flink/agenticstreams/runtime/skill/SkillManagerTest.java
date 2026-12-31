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

package org.apache.flink.agenticstreams.runtime.skill;

import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.apache.flink.agenticstreams.runtime.skill.SkillTestUtils.defaultLimits;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillManagerTest {

    private static Skills configFromResources() {
        return Skills.fromLocalDir(
                Path.of("src/test/resources/skills").toAbsolutePath().toString());
    }

    @Test
    void sizeAndAllSkillNames() {
        SkillManager manager =
                new SkillManager(
                        configFromResources(),
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        assertEquals(2, manager.size());
        assertEquals(List.of("github", "nano-banana-pro"), manager.getAllSkillNames());
    }

    @Test
    void getSkillThrowsWithAvailableNames() {
        SkillManager manager =
                new SkillManager(
                        configFromResources(),
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        IllegalArgumentException ex =
                assertThrows(IllegalArgumentException.class, () -> manager.getSkill("missing"));
        assertTrue(ex.getMessage().contains("github"));
        assertTrue(ex.getMessage().contains("nano-banana-pro"));
    }

    @Test
    void generateDiscoveryPromptMatchesGoldenFile() throws IOException {
        SkillManager manager =
                new SkillManager(
                        configFromResources(),
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        String prompt = manager.generateDiscoveryPrompt(List.of("github", "nano-banana-pro"));
        String expected =
                Files.readString(
                        Path.of("src/test/resources/skill_discovery_prompt.txt"),
                        StandardCharsets.UTF_8);
        assertEquals(expected, prompt);
    }

    @Test
    void getSkillDirsEmptyArgumentReturnsAllFsBacked() {
        SkillManager manager =
                new SkillManager(
                        configFromResources(),
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        List<String> dirs = manager.getSkillDirs(List.of());
        assertEquals(2, dirs.size());
        assertTrue(dirs.get(0).endsWith("github") || dirs.get(0).endsWith("nano-banana-pro"));
    }

    @Test
    void getSkillDirsReturnsNamedSkillsInOrder() {
        SkillManager manager =
                new SkillManager(
                        configFromResources(),
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        List<String> dirs = manager.getSkillDirs(List.of("github"));
        assertEquals(1, dirs.size());
        assertTrue(dirs.get(0).endsWith("github"));
    }

    @Test
    void getSkillDirsThrowsForUnknownName() {
        SkillManager manager =
                new SkillManager(
                        configFromResources(),
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        IllegalArgumentException ex =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> manager.getSkillDirs(List.of("does-not-exist")));
        assertTrue(ex.getMessage().contains("does-not-exist"));
        assertTrue(ex.getMessage().contains("github"));
    }

    private static void zipDir(Path src, Path dstZip) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(dstZip));
                Stream<Path> walk = Files.walk(src)) {
            walk.filter(Files::isRegularFile)
                    .forEach(
                            file -> {
                                try {
                                    String name = src.relativize(file).toString();
                                    zos.putNextEntry(new ZipEntry(name));
                                    Files.copy(file, zos);
                                    zos.closeEntry();
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            });
        }
    }

    private static HttpServer startZipServer(byte[] zipBytes) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    exchange.getResponseHeaders().add("Content-Type", "application/zip");
                    exchange.sendResponseHeaders(200, zipBytes.length);
                    exchange.getResponseBody().write(zipBytes);
                    exchange.close();
                });
        server.setExecutor(null);
        server.start();
        return server;
    }

    @Test
    void urlOnlyLoadsSkills(@TempDir Path tempDir) throws IOException {
        Path src = Path.of("src/test/resources/skills").toAbsolutePath();
        Path zip = tempDir.resolve("skills.zip");
        zipDir(src, zip);
        HttpServer server = startZipServer(Files.readAllBytes(zip));
        try {
            int port = server.getAddress().getPort();
            Skills config =
                    Skills.fromUrlUnsafeWithSha256(
                            "http://127.0.0.1:" + port + "/skills.zip",
                            sha256(Files.readAllBytes(zip)));
            SkillManager manager =
                    new SkillManager(
                            config,
                            Thread.currentThread().getContextClassLoader(),
                            null,
                            defaultLimits());
            assertEquals(
                    List.of("github", "nano-banana-pro"),
                    manager.getAllSkillNames().stream().sorted().collect(Collectors.toList()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void serializedHttpSourceIsRejectedByDefault() {
        Skills config =
                new Skills(
                        List.of(
                                new SkillSourceSpec(
                                        "url",
                                        Map.of(
                                                "url",
                                                "http://example.com/skills.zip?token=top-secret"))));
        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                new SkillManager(
                                        config,
                                        Thread.currentThread().getContextClassLoader(),
                                        null,
                                        defaultLimits()));
        assertTrue(ex.getMessage().contains("url:http://example.com/skills.zip"));
        assertTrue(ex.getCause().getMessage().contains("disabled by default"));
        assertFalse(ex.getMessage().contains("top-secret"));
        assertFalse(ex.getCause().getMessage().contains("top-secret"));
    }

    @Test
    void unknownSchemeFailsLoud() {
        Skills config = new Skills(List.of(new SkillSourceSpec("future-scheme", Map.of("k", "v"))));
        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                new SkillManager(
                                        config,
                                        Thread.currentThread().getContextClassLoader(),
                                        null,
                                        defaultLimits()));
        assertTrue(ex.getMessage().contains("future-scheme"));
        // The registered-scheme list comes from the wrapped IllegalArgumentException.
        assertTrue(ex.getCause().getMessage().contains("local"));
        assertTrue(ex.getCause().getMessage().contains("classpath"));
    }

    @Test
    void classpathOnlyLoadsSkills() {
        // src/test/resources/skills is on the test classpath.
        Skills config = Skills.fromClasspath("skills");
        SkillManager manager =
                new SkillManager(
                        config,
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        assertEquals(
                List.of("github", "nano-banana-pro"),
                manager.getAllSkillNames().stream().sorted().collect(Collectors.toList()));
    }

    @Test
    void originIsAttachedAfterLoad() {
        SkillManager manager =
                new SkillManager(
                        configFromResources(),
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        String localPath = Path.of("src/test/resources/skills").toAbsolutePath().toString();
        SkillOrigin origin = manager.getSkill("github").getOrigin();
        assertNotNull(origin);
        assertEquals("local", origin.getScheme());
        assertEquals(localPath, origin.getLocation());
    }

    @Test
    void duplicateSkillNameLastWriteWinsWithNewOrigin(@TempDir Path tempDir) throws IOException {
        // Two distinct local source dirs each contain a single skill named "dup".
        Path dirA = tempDir.resolve("a");
        Path dirB = tempDir.resolve("b");
        writeSkillUnder(dirA, "dup", "from-a");
        writeSkillUnder(dirB, "dup", "from-b");
        Skills config =
                new Skills(
                        List.of(
                                new SkillSourceSpec("local", Map.of("path", dirA.toString())),
                                new SkillSourceSpec("local", Map.of("path", dirB.toString()))));
        SkillManager manager =
                new SkillManager(
                        config,
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());
        // Second source wins on collision.
        AgentSkill skill = manager.getSkill("dup");
        assertEquals(dirB.toString(), skill.getOrigin().getLocation());
        // (The duplicate WARN is logged via SLF4J during construction; not asserted here
        //  to avoid a logback test-appender dependency. The origin check above proves
        //  the second registration overwrote the first.)
    }

    private static void writeSkillUnder(Path baseDir, String skillName, String tag)
            throws IOException {
        Path skillDir = baseDir.resolve(skillName);
        Files.createDirectories(skillDir);
        Files.writeString(
                skillDir.resolve("SKILL.md"),
                "---\nname: "
                        + skillName
                        + "\ndescription: dummy skill ("
                        + tag
                        + ")\n---\nbody "
                        + tag);
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void closeReleasesUrlRepoTempDir(@TempDir Path tempDir) throws Exception {
        Path src = Path.of("src/test/resources/skills").toAbsolutePath();
        Path zip = tempDir.resolve("skills.zip");
        zipDir(src, zip);
        HttpServer server = startZipServer(Files.readAllBytes(zip));
        try {
            int port = server.getAddress().getPort();
            Skills config = Skills.fromUrlUnsafe("http://127.0.0.1:" + port + "/skills.zip");
            SkillManager manager =
                    new SkillManager(
                            config,
                            Thread.currentThread().getContextClassLoader(),
                            null,
                            defaultLimits());
            Path dir = manager.getSkillDir("github");
            assertNotNull(dir);
            // The URL repo materializes into a temp dir whose parent is the per-repo extract root.
            Path extractRoot = dir.getParent();
            assertTrue(Files.exists(dir));
            assertTrue(Files.exists(extractRoot));
            manager.close();
            assertTrue(
                    !Files.exists(extractRoot),
                    "SkillManager.close() must release the URL repo's temp dir");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void urlSourceFailuresDoNotLeakParams() {
        for (Map<String, String> params :
                List.of(
                        Map.of("uri", "https://user:password@example.com/x.zip?token=top-secret"),
                        Map.of("url", "https://user:supersecret/x.zip?token=TOPSECRET"))) {
            Skills config = new Skills(List.of(new SkillSourceSpec("url", params)));
            IllegalStateException ex =
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    new SkillManager(
                                            config,
                                            Thread.currentThread().getContextClassLoader(),
                                            null,
                                            defaultLimits()));
            String messages = ex.getMessage() + "\n" + ex.getCause().getMessage();
            assertFalse(messages.contains("password"));
            assertFalse(messages.contains("top-secret"));
            assertFalse(messages.contains("supersecret"));
            assertFalse(messages.contains("TOPSECRET"));
            if (params.containsKey("url")) {
                assertTrue(ex.getMessage().contains("url:<redacted>"));
            }
        }
    }

    @Test
    void mixedSourcesAllBranchesExecute(@TempDir Path tempDir) throws IOException {
        Path src = Path.of("src/test/resources/skills").toAbsolutePath();
        Path zip = tempDir.resolve("skills.zip");
        zipDir(src, zip);
        HttpServer server = startZipServer(Files.readAllBytes(zip));
        try {
            int port = server.getAddress().getPort();
            Skills config =
                    new Skills(
                            List.of(
                                    new SkillSourceSpec("local", Map.of("path", src.toString())),
                                    new SkillSourceSpec(
                                            "url",
                                            Map.of(
                                                    "url",
                                                    "http://127.0.0.1:" + port + "/skills.zip",
                                                    "allow_insecure_http",
                                                    "true")),
                                    new SkillSourceSpec(
                                            "classpath", Map.of("resource", "skills"))));
            SkillManager manager =
                    new SkillManager(
                            config,
                            Thread.currentThread().getContextClassLoader(),
                            null,
                            defaultLimits());
            assertEquals(
                    List.of("github", "nano-banana-pro"),
                    manager.getAllSkillNames().stream().sorted().collect(Collectors.toList()));
            // Dispatch order follows the sources list (local -> url -> classpath); last-wins
            // dispatch makes every final repo a ClasspathSkillRepository if all three
            // branches actually ran. In the test classpath, "skills" resolves to
            // target/test-classes/skills (a directory on disk); the local branch would
            // point at src/test/resources/skills instead. Asserting the resolved dir is
            // under "target/test-classes" proves the classpath branch ran last.
            for (String name : manager.getAllSkillNames()) {
                Path dir = manager.getSkillDir(name);
                assertNotNull(dir);
                assertTrue(
                        dir.toString().contains("target/test-classes"),
                        "expected " + dir + " to be under target/test-classes");
            }
        } finally {
            server.stop(0);
        }
    }

    /**
     * Minimal {@link SkillRepository} for lifecycle tests: each instance owns one fake skill and
     * records whether {@code close()} was invoked. May be configured to fail on close, exercising
     * the cascade logic in {@link SkillManager#close()}, and/or to fail from {@link #getSkills()},
     * which fails the repo's registration after its {@code open()} has already succeeded.
     *
     * <p>{@link SkillRepository} declares no checked exceptions, so a configured failure is either
     * a {@link RuntimeException} or an {@link Error}. Both kinds are needed: they take different
     * paths through the handlers in {@link SkillManager}.
     */
    private static final class FakeRepo implements SkillRepository {
        private final AgentSkill skill;
        final AtomicBoolean closed = new AtomicBoolean();
        @javax.annotation.Nullable private final Throwable closeException;
        @javax.annotation.Nullable private final Throwable getSkillsException;

        FakeRepo(String skillName) {
            this(skillName, null);
        }

        FakeRepo(String skillName, @javax.annotation.Nullable Throwable closeException) {
            this(skillName, closeException, null);
        }

        FakeRepo(
                String skillName,
                @javax.annotation.Nullable Throwable closeException,
                @javax.annotation.Nullable Throwable getSkillsException) {
            this.skill = new AgentSkill(skillName, "fake", "body", null, null, null);
            this.closeException = closeException;
            this.getSkillsException = getSkillsException;
        }

        @Override
        public AgentSkill getSkill(String name) {
            return name.equals(skill.getName()) ? skill : null;
        }

        @Override
        public List<AgentSkill> getSkills() {
            if (getSkillsException != null) {
                throwUnchecked(getSkillsException);
            }
            return List.of(skill);
        }

        @Override
        public Map<String, String> getResources(String name) {
            return Map.of();
        }

        @Override
        public void close() {
            closed.set(true);
            if (closeException != null) {
                throwUnchecked(closeException);
            }
        }

        /**
         * Throw a configured failure. Declaring the fields as {@link Throwable} lets one field
         * carry either kind of unchecked failure; the interface permits nothing else, so a checked
         * exception is a test-setup mistake and fails loudly rather than being smuggled past the
         * compiler.
         */
        private static void throwUnchecked(Throwable failure) {
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
            throw new AssertionError("FakeRepo failures must be unchecked", failure);
        }
    }

    @Test
    void constructorFailureClosesPartiallyLoadedRepos() {
        // Scheme 1 opens one repo successfully; scheme 2 throws on open. The SkillManager
        // constructor must release the first repo before propagating the failure, so the caller
        // (which never receives a SkillManager reference) doesn't leak its temp dir / hook.
        FakeRepo first = new FakeRepo("alpha");
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-leak-ok", (params, cl) -> first);
        handlers.put(
                "test-leak-fail",
                (params, cl) -> {
                    throw new IOException("boom");
                });

        Skills config =
                new Skills(
                        List.of(
                                new SkillSourceSpec("test-leak-ok", Map.of()),
                                new SkillSourceSpec("test-leak-fail", Map.of())));

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () -> new SkillManager(config, handlers, defaultLimits()));
        assertTrue(ex.getMessage().contains("test-leak-fail"));
        assertTrue(first.closed.get(), "Repo registered before the failure must be closed");
    }

    @Test
    void constructorFailureSurfacesCleanupErrorAsSuppressed() {
        // Cleanup itself can fail (e.g. disk error during temp-dir delete). The construction
        // failure must remain the primary exception, with the cleanup error attached as
        // suppressed so neither is lost.
        RuntimeException cleanupBoom = new RuntimeException("cleanup-boom");
        FakeRepo bad = new FakeRepo("alpha", cleanupBoom);
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-leak-ok-then-cleanup-fail", (params, cl) -> bad);
        handlers.put(
                "test-leak-fail-after-bad",
                (params, cl) -> {
                    throw new IOException("primary-boom");
                });

        Skills config =
                new Skills(
                        List.of(
                                new SkillSourceSpec("test-leak-ok-then-cleanup-fail", Map.of()),
                                new SkillSourceSpec("test-leak-fail-after-bad", Map.of())));

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () -> new SkillManager(config, handlers, defaultLimits()));
        assertEquals("primary-boom", ex.getCause().getMessage());
        assertEquals(1, ex.getSuppressed().length);
        assertSame(cleanupBoom, ex.getSuppressed()[0]);
    }

    @Test
    void registrationFailureOfUnwrappedTypeClosesReposAndPropagates() {
        // A failure whose type is neither IOException nor IllegalArgumentException reaches the
        // caller unchanged rather than being wrapped, so only a guard spanning every failure path
        // can release the repos. Two repos are owned by the time registration fails: the earlier
        // source's, and the one whose registration failed (it is recorded before registration
        // runs). Both must be released, and a failure during that release must ride along as
        // suppressed instead of replacing the original.
        IllegalStateException registrationBoom = new IllegalStateException("registration-boom");
        RuntimeException cleanupBoom = new RuntimeException("cleanup-boom");
        FakeRepo first = new FakeRepo("alpha", cleanupBoom);
        FakeRepo failing = new FakeRepo("beta", null, registrationBoom);
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-register-boom-ok", (params, cl) -> first);
        handlers.put("test-register-boom-fail", (params, cl) -> failing);

        Skills config =
                new Skills(
                        List.of(
                                new SkillSourceSpec("test-register-boom-ok", Map.of()),
                                new SkillSourceSpec("test-register-boom-fail", Map.of())));

        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () -> new SkillManager(config, handlers, defaultLimits()));
        // Identity, not just type: IllegalStateException is also what the wrapping catch builds.
        assertSame(registrationBoom, ex);
        assertTrue(first.closed.get(), "repo opened before the failure must be closed");
        assertTrue(failing.closed.get(), "repo whose registration failed must be closed");
        assertEquals(1, ex.getSuppressed().length);
        assertSame(cleanupBoom, ex.getSuppressed()[0]);
    }

    @Test
    void errorDuringRegistrationStillClosesRepoAndSuppressesCloseError() {
        // An Error is not an Exception, so it survives a load failure only if both the guard around
        // the source loop and the guard around that guard's cleanup accept Throwable. This repo
        // fails its registration with one Error and then its close() with another: a load guard
        // narrowed to Exception would skip the cleanup entirely, and a cleanup guard narrowed to
        // Exception would let the close() Error escape and replace the registration failure.
        // One source keeps the assertions deterministic: with a single repo there is no iteration
        // order to depend on. closeRepos() now continues past an Error too — see
        // closeAttemptsEveryRepoWhenAnEarlierRepoThrowsError.
        Error registrationBoom = new Error("registration-error");
        Error closeBoom = new Error("close-error");
        FakeRepo repo = new FakeRepo("alpha", closeBoom, registrationBoom);
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-error-fail", (params, cl) -> repo);

        Skills config = new Skills(List.of(new SkillSourceSpec("test-error-fail", Map.of())));

        Error ex =
                assertThrows(
                        Error.class, () -> new SkillManager(config, handlers, defaultLimits()));
        assertSame(registrationBoom, ex);
        assertTrue(repo.closed.get(), "the repo owned when registration failed must be closed");
        assertEquals(1, ex.getSuppressed().length);
        assertSame(closeBoom, ex.getSuppressed()[0]);
    }

    @Test
    void closeAttemptsEveryRepoAndRethrowsFirstFailure() throws Exception {
        // Three repos: middle one throws on close. SkillManager.close() must (a) attempt all
        // three (no early-exit), (b) rethrow the first failure, (c) carry any additional
        // failures as suppressed.
        FakeRepo good1 = new FakeRepo("good1");
        RuntimeException badBoom = new RuntimeException("bad-close");
        FakeRepo bad = new FakeRepo("bad", badBoom);
        RuntimeException good2Boom = new RuntimeException("good2-close");
        FakeRepo good2 = new FakeRepo("good2", good2Boom);

        AtomicInteger seq = new AtomicInteger();
        List<FakeRepo> ordered = List.of(good1, bad, good2);
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-close-rethrow", (params, cl) -> ordered.get(seq.getAndIncrement()));

        Skills config =
                new Skills(
                        List.of(
                                new SkillSourceSpec("test-close-rethrow", Map.of()),
                                new SkillSourceSpec("test-close-rethrow", Map.of()),
                                new SkillSourceSpec("test-close-rethrow", Map.of())));

        SkillManager manager = new SkillManager(config, handlers, defaultLimits());
        Exception thrown = assertThrows(Exception.class, manager::close);

        assertTrue(good1.closed.get(), "good1 must be closed");
        assertTrue(bad.closed.get(), "bad must be attempted");
        assertTrue(good2.closed.get(), "good2 must still be closed after bad's failure");
        // The first failure encountered surfaces; the other becomes suppressed. Iteration
        // order over the de-dup set is not specified, so accept either ordering.
        List<Throwable> all = new ArrayList<>();
        all.add(thrown);
        for (Throwable s : thrown.getSuppressed()) {
            all.add(s);
        }
        assertTrue(all.contains(badBoom), "bad-close must surface");
        assertTrue(all.contains(good2Boom), "good2-close must surface");
    }

    @Test
    void closeAttemptsEveryRepoWhenAnEarlierRepoThrowsError() throws Exception {
        // An Error from one repo's close() must not strand the repos behind it. Nothing can retry
        // them: ResourceContextImpl.close() clears its SkillManager reference in a finally, so a
        // skipped repo leaks its materialized temp directory for the life of the JVM.
        //
        // Both repos fail so the assertions do not depend on the de-dup set's iteration order,
        // which is unspecified. With a handler narrowed to Exception, whichever repo runs first
        // ends the iteration and the other is left unclosed — that fails here either way round.
        Error firstBoom = new Error("close-error-1");
        Error secondBoom = new Error("close-error-2");
        FakeRepo first = new FakeRepo("alpha", firstBoom);
        FakeRepo second = new FakeRepo("beta", secondBoom);

        AtomicInteger seq = new AtomicInteger();
        List<FakeRepo> ordered = List.of(first, second);
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-close-error", (params, cl) -> ordered.get(seq.getAndIncrement()));

        Skills config =
                new Skills(
                        List.of(
                                new SkillSourceSpec("test-close-error", Map.of()),
                                new SkillSourceSpec("test-close-error", Map.of())));

        SkillManager manager = new SkillManager(config, handlers, defaultLimits());
        // The Error reaches the caller unwrapped rather than boxed in an Exception.
        Error thrown = assertThrows(Error.class, manager::close);

        assertTrue(first.closed.get(), "the first repo must be attempted");
        assertTrue(second.closed.get(), "the repo behind the Error must still be closed");
        List<Throwable> all = new ArrayList<>();
        all.add(thrown);
        for (Throwable s : thrown.getSuppressed()) {
            all.add(s);
        }
        assertTrue(all.contains(firstBoom), "the first Error must surface");
        assertTrue(all.contains(secondBoom), "the second Error must surface");
    }

    @Test
    void closeReleasesRepoDisplacedByDuplicateSkillName() throws Exception {
        // Two sources both contribute a skill named "dup". The skill-name → repo map keeps only
        // the second registration, so iterating it would orphan the first repo. close() must
        // still release it via the openedRepos list.
        FakeRepo first = new FakeRepo("dup");
        FakeRepo second = new FakeRepo("dup");
        AtomicInteger seq = new AtomicInteger();
        List<FakeRepo> ordered = List.of(first, second);
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-dup-close", (params, cl) -> ordered.get(seq.getAndIncrement()));

        Skills config =
                new Skills(
                        List.of(
                                new SkillSourceSpec("test-dup-close", Map.of()),
                                new SkillSourceSpec("test-dup-close", Map.of())));

        SkillManager manager = new SkillManager(config, handlers, defaultLimits());
        manager.close();

        assertTrue(first.closed.get(), "displaced repo must still be closed");
        assertTrue(second.closed.get(), "winning repo must be closed");
    }

    @Test
    void getSkillNamesForSourcesReturnsNamesFromLoadedSpecs() {
        FakeRepo repoA = new FakeRepo("alpha");
        FakeRepo repoB = new FakeRepo("beta");
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-get-spec-a", (params, cl) -> repoA);
        handlers.put("test-get-spec-b", (params, cl) -> repoB);

        SkillSourceSpec specA = new SkillSourceSpec("test-get-spec-a", Map.of());
        SkillSourceSpec specB = new SkillSourceSpec("test-get-spec-b", Map.of());
        Skills config = new Skills(List.of(specA, specB));
        SkillManager manager = new SkillManager(config, handlers, defaultLimits());

        assertEquals(List.of("alpha"), manager.getSkillNamesForSources(List.of(specA)));
        assertEquals(List.of("beta"), manager.getSkillNamesForSources(List.of(specB)));
        assertEquals(
                List.of("alpha", "beta"), manager.getSkillNamesForSources(List.of(specA, specB)));
    }

    @Test
    void getSkillNamesForSourcesPreservesSpecOrder() {
        // Register the same scheme for both — each call creates a new FakeRepo with its own name.
        AtomicInteger seq = new AtomicInteger();
        FakeRepo repoA = new FakeRepo("alpha");
        FakeRepo repoB = new FakeRepo("beta");
        List<FakeRepo> ordered = List.of(repoA, repoB);
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-spec-order", (params, cl) -> ordered.get(seq.getAndIncrement()));

        SkillSourceSpec specA = new SkillSourceSpec("test-spec-order", Map.of("order", "a"));
        SkillSourceSpec specB = new SkillSourceSpec("test-spec-order", Map.of("order", "b"));
        Skills config = new Skills(List.of(specA, specB));
        SkillManager manager = new SkillManager(config, handlers, defaultLimits());

        // specB → specA: the result must follow the argument list order, not load order.
        assertEquals(
                List.of("beta", "alpha"), manager.getSkillNamesForSources(List.of(specB, specA)));
    }

    @Test
    void getSkillNamesForSourcesReturnsEmptyForUnknownSpecs() {
        Skills config =
                Skills.fromLocalDir(
                        Path.of("src/test/resources/skills").toAbsolutePath().toString());
        SkillManager manager =
                new SkillManager(
                        config,
                        Thread.currentThread().getContextClassLoader(),
                        null,
                        defaultLimits());

        List<String> result =
                manager.getSkillNamesForSources(
                        List.of(new SkillSourceSpec("local", Map.of("path", "/nonexistent"))));
        assertTrue(result.isEmpty());
    }

    @Test
    void getSkillNamesForSourcesReturnsAllNamesForMultiSkillRepo() {
        FakeRepo multi = new FakeRepo("alpha");
        // Override getSkills to return two skills from one repo.
        AgentSkill skillA = new AgentSkill("alpha", "a-desc", "a-body", null, null, null);
        AgentSkill skillB = new AgentSkill("beta", "b-desc", "b-body", null, null, null);
        SkillRepository multiSkillRepo =
                new SkillRepository() {
                    @Override
                    public AgentSkill getSkill(String name) {
                        return "alpha".equals(name) ? skillA : "beta".equals(name) ? skillB : null;
                    }

                    @Override
                    public List<AgentSkill> getSkills() {
                        return List.of(skillA, skillB);
                    }

                    @Override
                    public Map<String, String> getResources(String name) {
                        return Map.of();
                    }

                    @Override
                    public void close() {}
                };
        Map<String, SkillSourceHandler> handlers = new java.util.HashMap<>();
        handlers.put("test-multi-skill-repo", (params, cl) -> multiSkillRepo);

        SkillSourceSpec spec = new SkillSourceSpec("test-multi-skill-repo", Map.of());
        Skills config = new Skills(List.of(spec));
        SkillManager manager = new SkillManager(config, handlers, defaultLimits());

        assertEquals(List.of("alpha", "beta"), manager.getSkillNamesForSources(List.of(spec)));
    }
}
