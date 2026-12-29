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
import org.apache.flink.agenticstreams.api.skills.SkillOptions;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.runtime.skill.repository.SkillMaterializer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.AbstractConfiguration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.annotation.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.apache.flink.agenticstreams.runtime.skill.SkillTestUtils.defaultLimits;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillMaterializerTest {

    private static void writeZip(Path zipPath, Map<String, String> entries) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
    }

    @Test
    void extractsTopLevelEntries(@TempDir Path tempDir) throws IOException {
        Path zip = tempDir.resolve("skills.zip");
        writeZip(
                zip,
                Map.of(
                        "skill-a/SKILL.md", "---\nname: skill-a\n---\nbody",
                        "skill-b/SKILL.md", "---\nname: skill-b\n---\nbody"));

        try (SkillMaterializer.Materialized m =
                SkillMaterializer.extractZipSafely(zip, defaultLimits())) {
            Path extracted = m.getDir();
            assertTrue(Files.isDirectory(extracted));
            assertTrue(Files.isRegularFile(extracted.resolve("skill-a/SKILL.md")));
            assertTrue(Files.isRegularFile(extracted.resolve("skill-b/SKILL.md")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"../evil.txt", "/etc/evil.txt"})
    void rejectsZipSlipAndCleansUp(String entry, @TempDir Path tempDir) throws IOException {
        Path zip = tempDir.resolve("evil.zip");
        writeZip(zip, Map.of(entry, "pwn"));
        long before = countSkillTempDirs();
        IOException error =
                assertThrows(
                        IOException.class,
                        () -> SkillMaterializer.extractZipSafely(zip, defaultLimits()));
        assertTrue(error.getMessage().contains("Unsafe zip entry"));
        assertEquals(before, countSkillTempDirs());
    }

    private static HttpServer startServer(int status, byte[] body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.setExecutor(null);
        server.start();
        return server;
    }

    @Test
    void downloadsBytes() throws IOException {
        byte[] body = "hello-zip-bytes".getBytes(StandardCharsets.UTF_8);
        HttpServer server = startServer(200, body);
        try {
            int port = server.getAddress().getPort();
            String url = "http://127.0.0.1:" + port + "/anything";

            Path file = SkillMaterializer.downloadToTempFile(url, 5_000, true, defaultLimits());
            try {
                assertTrue(Files.isRegularFile(file));
                byte[] read = Files.readAllBytes(file);
                assertEquals("hello-zip-bytes", new String(read, StandardCharsets.UTF_8));
            } finally {
                Files.deleteIfExists(file);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void raisesOnHttpError() throws IOException {
        HttpServer server = startServer(404, new byte[0]);
        try {
            int port = server.getAddress().getPort();
            String url = "http://127.0.0.1:" + port + "/missing";

            assertThrows(
                    IOException.class,
                    () -> SkillMaterializer.downloadToTempFile(url, 5_000, true, defaultLimits()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsPlainHttpByDefault() {
        IOException ex =
                assertThrows(
                        IOException.class,
                        () ->
                                SkillMaterializer.downloadToTempFile(
                                        "http://127.0.0.1:1/anything",
                                        5_000,
                                        false,
                                        defaultLimits()));
        assertTrue(ex.getMessage().contains("disabled by default"));
    }

    @Test
    void malformedUrlDoesNotLeakRawInput() {
        IOException ex =
                assertThrows(
                        IOException.class,
                        () ->
                                SkillMaterializer.downloadToTempFile(
                                        "not-a-url?token=top-secret",
                                        5_000,
                                        true,
                                        defaultLimits()));
        assertTrue(!ex.getMessage().contains("top-secret"));
        assertTrue(ex.getCause() == null);
    }

    @Test
    void rejectsScopedIpv6BeforeConnection() {
        IOException ex =
                assertThrows(
                        IOException.class,
                        () ->
                                SkillMaterializer.downloadToTempFile(
                                        "https://[fe80::1%25lo0]/skills.zip",
                                        5_000, false, defaultLimits()));
        assertTrue(ex.getMessage().contains("must not include an IPv6 zone identifier"));
        assertTrue(ex.getCause() == null);
    }

    @Test
    void unfollowedCrossProtocolRedirectFailsClearly() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", "https://example.com/skills.zip");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.start();
        try {
            int port = server.getAddress().getPort();
            IOException ex =
                    assertThrows(
                            IOException.class,
                            () ->
                                    SkillMaterializer.downloadToTempFile(
                                            "http://127.0.0.1:" + port + "/redirect",
                                            5_000,
                                            true,
                                            defaultLimits()));
            assertTrue(ex.getMessage().contains("unsupported redirect"));
            assertTrue(ex.getMessage().contains("https://example.com/skills.zip"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void redirectWithoutLocationFailsClearly() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.start();
        try {
            int port = server.getAddress().getPort();
            IOException ex =
                    assertThrows(
                            IOException.class,
                            () ->
                                    SkillMaterializer.downloadToTempFile(
                                            "http://127.0.0.1:" + port + "/redirect",
                                            5_000,
                                            true,
                                            defaultLimits()));
            assertTrue(ex.getMessage().contains("invalid redirect"));
            assertTrue(ex.getMessage().contains("<redacted>"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void follows308Redirect() throws IOException {
        byte[] body = "redirected-zip-bytes".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", baseUrl + "/skills.zip");
                    exchange.sendResponseHeaders(308, -1);
                    exchange.close();
                });
        server.createContext(
                "/skills.zip",
                exchange -> {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try {
            Path file =
                    SkillMaterializer.downloadToTempFile(
                            baseUrl + "/redirect", 5_000, true, defaultLimits());
            try {
                assertEquals("redirected-zip-bytes", Files.readString(file));
            } finally {
                Files.deleteIfExists(file);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsRedirectUserInfoBeforeRequestWithoutLeakingSecrets() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        AtomicInteger targetRequests = new AtomicInteger();
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders()
                            .add(
                                    "Location",
                                    "http://user:password@127.0.0.1:"
                                            + port
                                            + "/skills.zip?token=top-secret");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/skills.zip",
                exchange -> {
                    targetRequests.incrementAndGet();
                    exchange.sendResponseHeaders(200, 0);
                    exchange.close();
                });
        server.start();
        try {
            IOException ex =
                    assertThrows(
                            IOException.class,
                            () ->
                                    SkillMaterializer.downloadToTempFile(
                                            baseUrl + "/redirect", 5_000, true, defaultLimits()));
            assertTrue(ex.getMessage().contains("must not include user info"));
            assertTrue(!ex.getMessage().contains("password"));
            assertTrue(!ex.getMessage().contains("top-secret"));
            assertEquals(0, targetRequests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsEleventhDistinctRedirect() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        AtomicInteger requests = new AtomicInteger();
        server.createContext(
                "/chain",
                exchange -> {
                    requests.incrementAndGet();
                    String path = exchange.getRequestURI().getPath();
                    int step = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
                    exchange.getResponseHeaders().add("Location", "/chain/" + (step + 1));
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.start();
        try {
            IOException ex =
                    assertThrows(
                            IOException.class,
                            () ->
                                    SkillMaterializer.downloadToTempFile(
                                            baseUrl + "/chain/0", 5_000, true, defaultLimits()));
            assertTrue(ex.getMessage().contains("too many redirects"));
            assertEquals(11, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsRedirectLocationWithRawSpace() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        AtomicInteger targetRequests = new AtomicInteger();
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", baseUrl + "/skills archive.zip");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/",
                exchange -> {
                    targetRequests.incrementAndGet();
                    exchange.sendResponseHeaders(200, 0);
                    exchange.close();
                });
        server.start();
        try {
            IOException ex =
                    assertThrows(
                            IOException.class,
                            () ->
                                    SkillMaterializer.downloadToTempFile(
                                            baseUrl + "/redirect", 5_000, true, defaultLimits()));
            assertTrue(ex.getMessage().contains("Invalid skill URL"));
            assertEquals(0, targetRequests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void respectsJvmWideDisabledRedirects() throws IOException {
        byte[] body = "redirected-zip-bytes".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", "/skills.zip");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/skills.zip",
                exchange -> {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();

        boolean redirectsOriginallyEnabled = HttpURLConnection.getFollowRedirects();
        HttpURLConnection.setFollowRedirects(false);
        try {
            IOException ex =
                    assertThrows(
                            IOException.class,
                            () ->
                                    SkillMaterializer.downloadToTempFile(
                                            baseUrl + "/redirect", 5_000, true, defaultLimits()));
            assertTrue(ex.getMessage().contains("unsupported redirect"));
            assertTrue(ex.getMessage().contains(baseUrl + "/skills.zip"));
        } finally {
            HttpURLConnection.setFollowRedirects(redirectsOriginallyEnabled);
            server.stop(0);
        }
    }

    @Test
    void logsSanitizedEffectiveUrlForSameProtocolRedirect() throws IOException {
        byte[] body = "redirected-zip-bytes".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders()
                            .add(
                                    "Location",
                                    baseUrl
                                            + "/skills.zip?redirect_token=secret"
                                            + "#redirect-fragment");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.createContext(
                "/skills.zip",
                exchange -> {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();

        TestAppender appender = new TestAppender("SkillMaterializerRedirectAppender");
        appender.start();
        LoggerContext loggerContext = (LoggerContext) LogManager.getContext(false);
        AbstractConfiguration configuration =
                (AbstractConfiguration) loggerContext.getConfiguration();
        configuration.addAppender(appender);
        String loggerName = SkillMaterializer.class.getName();
        LoggerConfig previousLoggerConfig = configuration.getLoggers().get(loggerName);
        LoggerConfig loggerConfig =
                new LoggerConfig(loggerName, org.apache.logging.log4j.Level.WARN, false);
        loggerConfig.addAppender(appender, org.apache.logging.log4j.Level.WARN, null);
        configuration.addLogger(loggerName, loggerConfig);
        loggerContext.updateLoggers();
        try {
            String configuredUrl = baseUrl + "/redirect?configured_token=secret";
            Path file =
                    SkillMaterializer.downloadToTempFile(
                            configuredUrl, 5_000, true, defaultLimits());
            try {
                assertEquals("redirected-zip-bytes", Files.readString(file));
                String warning = String.join("\n", appender.getMessages());
                assertTrue(warning.contains(baseUrl + "/redirect"));
                assertTrue(warning.contains(baseUrl + "/skills.zip"));
                assertTrue(!warning.contains("configured_token"));
                assertTrue(!warning.contains("redirect_token"));
                assertTrue(!warning.contains("redirect-fragment"));
            } finally {
                Files.deleteIfExists(file);
            }
        } finally {
            configuration.removeLogger(loggerName);
            if (previousLoggerConfig != null) {
                configuration.addLogger(loggerName, previousLoggerConfig);
            }
            configuration.removeAppender(appender.getName());
            loggerContext.updateLoggers();
            appender.stop();
            server.stop(0);
        }
    }

    private static void writeJar(Path jarPath, Map<String, String> entries) throws IOException {
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                jos.putNextEntry(new JarEntry(e.getKey()));
                jos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
        }
    }

    @Test
    void extractClasspathFromJarCopiesEntriesUnderPrefix(@TempDir Path tempDir) throws IOException {
        Path jar = tempDir.resolve("skills.jar");
        writeJar(
                jar,
                Map.of(
                        "skills/skill-a/SKILL.md", "---\nname: skill-a\n---\nbody",
                        "skills/skill-b/SKILL.md", "---\nname: skill-b\n---\nbody",
                        "other/unrelated.txt", "ignored"));

        URL jarUrl = new URL("jar:" + jar.toUri() + "!/skills");
        try (SkillMaterializer.Materialized m =
                SkillMaterializer.extractClasspathFromJar(jarUrl, "skills")) {
            Path extracted = m.getDir();
            assertTrue(Files.isDirectory(extracted));
            assertTrue(Files.isRegularFile(extracted.resolve("skill-a/SKILL.md")));
            assertTrue(Files.isRegularFile(extracted.resolve("skill-b/SKILL.md")));
            assertTrue(
                    !Files.exists(extracted.resolve("other/unrelated.txt")),
                    "entries outside the prefix should not be copied");
        }
    }

    @Test
    void extractClasspathFromJarsMergesEntries(@TempDir Path tempDir) throws IOException {
        Path jarA = tempDir.resolve("a.jar");
        Path jarB = tempDir.resolve("b.jar");
        writeJar(jarA, Map.of("skills/skill-a/SKILL.md", "---\nname: skill-a\n---\nA"));
        writeJar(jarB, Map.of("skills/skill-b/SKILL.md", "---\nname: skill-b\n---\nB"));

        URL urlA = new URL("jar:" + jarA.toUri() + "!/skills");
        URL urlB = new URL("jar:" + jarB.toUri() + "!/skills");
        try (SkillMaterializer.Materialized m =
                SkillMaterializer.extractClasspathFromJars(
                        java.util.List.of(urlA, urlB), "skills")) {
            Path extracted = m.getDir();
            assertTrue(Files.isRegularFile(extracted.resolve("skill-a/SKILL.md")));
            assertTrue(Files.isRegularFile(extracted.resolve("skill-b/SKILL.md")));
        }
    }

    @Test
    void extractClasspathFromJarsLastWriteWinsOnCollision(@TempDir Path tempDir)
            throws IOException {
        Path jarA = tempDir.resolve("a.jar");
        Path jarB = tempDir.resolve("b.jar");
        writeJar(jarA, Map.of("skills/dup/SKILL.md", "from-A"));
        writeJar(jarB, Map.of("skills/dup/SKILL.md", "from-B"));

        URL urlA = new URL("jar:" + jarA.toUri() + "!/skills");
        URL urlB = new URL("jar:" + jarB.toUri() + "!/skills");
        try (SkillMaterializer.Materialized m =
                SkillMaterializer.extractClasspathFromJars(
                        java.util.List.of(urlA, urlB), "skills")) {
            String content = Files.readString(m.getDir().resolve("dup/SKILL.md"));
            assertEquals("from-B", content, "later jar in the list must win on collision");
        }
    }

    @Test
    void extractClasspathFromJarsCleansUpWhenALaterJarFails(@TempDir Path tempDir)
            throws IOException {
        Path good = tempDir.resolve("good.jar");
        Path bad = tempDir.resolve("bad.jar");
        writeJar(good, Map.of("skills/skill-a/SKILL.md", "---\nname: skill-a\n---\nbody"));
        writeJar(bad, Map.of("skills/../../escape.txt", "pwn"));

        URL goodUrl = new URL("jar:" + good.toUri() + "!/skills");
        URL badUrl = new URL("jar:" + bad.toUri() + "!/skills");
        long before = countSkillTempDirs();
        IOException e =
                assertThrows(
                        IOException.class,
                        () ->
                                SkillMaterializer.extractClasspathFromJars(
                                        List.of(goodUrl, badUrl), "skills"));
        assertTrue(e.getMessage().contains("Unsafe jar entry"), e.getMessage());
        assertEquals(
                before,
                countSkillTempDirs(),
                "files extracted from the first jar must be removed when a later jar fails");
    }

    @Test
    void extractZipSafelyCleansUpAndRethrowsUncheckedExceptionsUnchanged(@TempDir Path tempDir)
            throws IOException {
        Path zip = tempDir.resolve("skills.zip");
        writeZip(zip, Map.of("skill-a/SKILL.md", "---\nname: skill-a\n---\nbody"));

        long before = countSkillTempDirs();
        // Null limits fail inside extraction with a NullPointerException, which must propagate
        // as-is (not wrapped in IOException) after the temp dir is cleaned up.
        assertThrows(
                NullPointerException.class, () -> SkillMaterializer.extractZipSafely(zip, null));
        assertEquals(before, countSkillTempDirs(), "failed extraction must not leave a temp dir");
    }

    /** Number of skill temp dirs currently in {@code java.io.tmpdir}. */
    private static long countSkillTempDirs() throws IOException {
        try (Stream<Path> ls = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return ls.filter(
                            p ->
                                    p.getFileName().toString().startsWith("flink-agents-skills-")
                                            && Files.isDirectory(p))
                    .count();
        }
    }

    @Test
    void closeRemovesTempDirAndDeregistersHook(@TempDir Path tempDir) throws IOException {
        Path zip = tempDir.resolve("skills.zip");
        writeZip(zip, Map.of("skill-a/SKILL.md", "---\nname: skill-a\n---\nbody"));

        SkillMaterializer.Materialized m = SkillMaterializer.extractZipSafely(zip, defaultLimits());
        Path extracted = m.getDir();
        assertTrue(Files.exists(extracted));

        m.close();
        assertTrue(!Files.exists(extracted), "close() must remove the temp dir");

        // Second close is idempotent.
        m.close();
    }

    @Test
    void borrowedMaterializedDoesNotRemoveDir(@TempDir Path tempDir) {
        SkillMaterializer.Materialized m = SkillMaterializer.Materialized.borrowed(tempDir);
        assertTrue(Files.exists(tempDir));
        m.close();
        assertTrue(Files.exists(tempDir), "borrowed dirs must not be deleted on close");
    }

    private static final class TestAppender extends AbstractAppender {

        private final List<String> messages = Collections.synchronizedList(new ArrayList<>());

        private TestAppender(String name) {
            super(name, null, PatternLayout.newBuilder().withPattern("%msg").build(), true, null);
        }

        @Override
        public void append(LogEvent event) {
            messages.add(event.getMessage().getFormattedMessage());
        }

        private List<String> getMessages() {
            return messages;
        }
    }
    // -------------------------------------------------------
    // Download size cap tests
    // -------------------------------------------------------

    /** Limits with the given download cap; the extraction caps never bind in download tests. */
    private static SkillMaterializer.Limits downloadCap(long cap) {
        return new SkillMaterializer.Limits(cap, cap * 10, cap * 100, 1_000);
    }

    /**
     * Starts a server that answers 200 with a chunked body ({@code sendResponseHeaders(200, 0)}) of
     * {@code bytesToStream} bytes, adding a {@code Content-Length} header when {@code
     * declaredContentLength} is not null. Writing stops once the client hangs up.
     */
    private static HttpServer startStreamingServer(
            @Nullable Long declaredContentLength, long bytesToStream) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    if (declaredContentLength != null) {
                        exchange.getResponseHeaders()
                                .add("Content-Length", String.valueOf(declaredContentLength));
                    }
                    exchange.sendResponseHeaders(200, 0);
                    OutputStream body = exchange.getResponseBody();
                    byte[] chunk = new byte[65536];
                    Arrays.fill(chunk, (byte) 'x');
                    long remaining = bytesToStream;
                    while (remaining > 0) {
                        int toWrite = (int) Math.min(chunk.length, remaining);
                        try {
                            body.write(chunk, 0, toWrite);
                            body.flush();
                        } catch (IOException ignored) {
                            break;
                        }
                        remaining -= toWrite;
                    }
                    exchange.close();
                });
        server.setExecutor(null);
        server.start();
        return server;
    }

    /** Number of downloaded skill temp files currently in {@code java.io.tmpdir}. */
    private static long countSkillTempZipFiles() throws IOException {
        try (Stream<Path> ls = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return ls.filter(
                            p ->
                                    p.getFileName().toString().startsWith("flink-agents-skills-")
                                            && p.getFileName().toString().endsWith(".zip"))
                    .count();
        }
    }

    @ParameterizedTest(name = "declared={0}, streamed={1}")
    @CsvSource({
        "1025, 0, exceeding the limit",
        "100, 1025, exceeded the limit",
        ", 1025, exceeded the limit"
    })
    void rejectsOversizedDownloadAndCleansUp(Long declaredLength, long bodySize, String message)
            throws IOException {
        // Cover the preflight check and streaming counters, including a misleading header.
        HttpServer server = startStreamingServer(declaredLength, bodySize);
        long before = countSkillTempZipFiles();
        try {
            IOException error =
                    assertThrows(
                            IOException.class,
                            () ->
                                    SkillMaterializer.downloadToTempFile(
                                            "http://127.0.0.1:"
                                                    + server.getAddress().getPort()
                                                    + "/skill.zip",
                                            5_000,
                                            true,
                                            downloadCap(1024)));
            assertTrue(error.getMessage().contains(message), error.getMessage());
            assertEquals(
                    before, countSkillTempZipFiles(), "failed download must not leave a temp file");
        } finally {
            server.stop(0);
        }
    }

    /**
     * A body of exactly {@code cap} bytes must succeed (boundary is inclusive). Uses a 1 KiB
     * injectable cap so the test streams only 1,024 bytes.
     */
    @Test
    void acceptsBodyExactlyAtDownloadCap() throws IOException {
        long cap = 1024L;
        SkillMaterializer.Limits limits = downloadCap(cap);

        byte[] body = new byte[(int) cap];
        Arrays.fill(body, (byte) 'z');
        HttpServer server = startServer(200, body);
        try {
            int port = server.getAddress().getPort();
            Path file =
                    SkillMaterializer.downloadToTempFile(
                            "http://127.0.0.1:" + port + "/skill.zip", 5_000, true, limits);
            try {
                assertEquals(cap, Files.size(file));
            } finally {
                Files.deleteIfExists(file);
            }
        } finally {
            server.stop(0);
        }
    }

    // -------------------------------------------------------
    // Extraction size cap tests
    // -------------------------------------------------------

    /** Helper: write a zip where one entry has the given number of bytes of content. */
    private static Path writeSingleEntryZip(Path dir, String entryName, long entryBytes)
            throws IOException {
        Path zip = dir.resolve("test.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            zos.putNextEntry(new ZipEntry(entryName));
            byte[] chunk = new byte[65536];
            Arrays.fill(chunk, (byte) 'x');
            long remaining = entryBytes;
            while (remaining > 0) {
                int toWrite = (int) Math.min(chunk.length, remaining);
                zos.write(chunk, 0, toWrite);
                remaining -= toWrite;
            }
            zos.closeEntry();
        }
        return zip;
    }

    /**
     * Patch the declared uncompressed size in both the local file header (LFH) and central
     * directory header (CDH) for every entry.
     */
    private static void forgeDeclaredSizesForAllEntries(Path zip, long declaredSizePerEntry)
            throws IOException {
        if (declaredSizePerEntry < 0 || declaredSizePerEntry > 0xFFFFFFFFL) {
            throw new IllegalArgumentException(
                    "declaredSizePerEntry must fit in a ZIP 32-bit field");
        }

        byte[] bytes = Files.readAllBytes(zip);

        byte[] lfhSig = {'P', 'K', 3, 4};
        int pos = 0;
        while (pos <= bytes.length - 30) {
            if (bytes[pos] == lfhSig[0]
                    && bytes[pos + 1] == lfhSig[1]
                    && bytes[pos + 2] == lfhSig[2]
                    && bytes[pos + 3] == lfhSig[3]) {
                writeLittleEndianInt(bytes, pos + 22, declaredSizePerEntry);
                int filenameLen = readLittleEndianShort(bytes, pos + 26);
                int extraLen = readLittleEndianShort(bytes, pos + 28);
                pos += 30 + filenameLen + extraLen;
            } else {
                pos++;
            }
        }

        byte[] cdhSig = {'P', 'K', 1, 2};
        pos = 0;
        while (pos <= bytes.length - 46) {
            if (bytes[pos] == cdhSig[0]
                    && bytes[pos + 1] == cdhSig[1]
                    && bytes[pos + 2] == cdhSig[2]
                    && bytes[pos + 3] == cdhSig[3]) {
                writeLittleEndianInt(bytes, pos + 24, declaredSizePerEntry);
                int filenameLen = readLittleEndianShort(bytes, pos + 28);
                int extraLen = readLittleEndianShort(bytes, pos + 30);
                int commentLen = readLittleEndianShort(bytes, pos + 32);
                pos += 46 + filenameLen + extraLen + commentLen;
            } else {
                pos++;
            }
        }

        Files.write(zip, bytes);
    }

    private static long readLittleEndianInt(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFFL)
                | ((bytes[offset + 1] & 0xFFL) << 8)
                | ((bytes[offset + 2] & 0xFFL) << 16)
                | ((bytes[offset + 3] & 0xFFL) << 24);
    }

    private static int readLittleEndianShort(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8);
    }

    private static void writeLittleEndianInt(byte[] bytes, int offset, long value) {
        bytes[offset] = (byte) (value & 0xFF);
        bytes[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        bytes[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        bytes[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    @Test
    void rejectsArchiveWithTooManyEntriesAndCleansUp(@TempDir Path tempDir) throws IOException {
        SkillMaterializer.Limits limits = new SkillMaterializer.Limits(1024L, 1024L, 10_000L, 2);

        Path zip = tempDir.resolve("many.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (int i = 0; i < 3; i++) {
                zos.putNextEntry(new ZipEntry("entry-" + i + ".txt"));
                zos.write(new byte[0]);
                zos.closeEntry();
            }
        }

        long before = countSkillTempDirs();
        IOException ex =
                assertThrows(
                        IOException.class, () -> SkillMaterializer.extractZipSafely(zip, limits));
        assertTrue(
                ex.getMessage().contains("entries") && ex.getMessage().contains("limit"),
                "error must mention entry count limit, got: " + ex.getMessage());
        assertEquals(before, countSkillTempDirs());
    }

    @ParameterizedTest(name = "actual={0}, declared={1}")
    @CsvSource({"1, 401", "512, 1"})
    void rejectsOversizedEntryAndCleansUp(int actualSize, long declaredSize, @TempDir Path tempDir)
            throws IOException {
        // One case fails the metadata check; the other must fail the streaming counter.
        SkillMaterializer.Limits limits = new SkillMaterializer.Limits(1024, 400, 4000, 1000);
        Path zip = writeSingleEntryZip(tempDir, "large.bin", actualSize);
        forgeDeclaredSizesForAllEntries(zip, declaredSize);
        long before = countSkillTempDirs();
        IOException error =
                assertThrows(
                        IOException.class, () -> SkillMaterializer.extractZipSafely(zip, limits));
        assertTrue(error.getMessage().contains("per-entry limit"), error.getMessage());
        assertEquals(before, countSkillTempDirs());
    }

    @Test
    void tamperedDeclaredSizeBelowActualExtractsSuccessfully(@TempDir Path tempDir)
            throws IOException {
        int actualSize = 512;
        writeSingleEntryZip(tempDir, "large.bin", actualSize);
        Path zip = tempDir.resolve("test.zip");
        // Declared size is forged below actual size in both ZIP headers.
        forgeDeclaredSizesForAllEntries(zip, 1L);

        try (SkillMaterializer.Materialized m =
                SkillMaterializer.extractZipSafely(zip, defaultLimits())) {
            Path extracted = m.getDir().resolve("large.bin");
            assertEquals(actualSize, Files.size(extracted));
        }
    }

    /**
     * Two entries of 600 bytes each fit individually under the per-entry cap (700 bytes) but
     * together exceed the total cap (1,024 bytes). The forged declared sizes make the metadata
     * pre-check pass, so only the actual streaming byte counter rejects the archive.
     */
    @Test
    void rejectsCumulativeBytesOverTotalCap(@TempDir Path tempDir) throws IOException {
        int entryBytes = 600;
        SkillMaterializer.Limits limits =
                new SkillMaterializer.Limits(512L * 1024 * 1024, 700L, 1_024L, 1_000);

        Path zip = tempDir.resolve("cumulative.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (int i = 0; i < 2; i++) {
                zos.putNextEntry(new ZipEntry("entry-" + i + ".bin"));
                byte[] content = new byte[entryBytes];
                Arrays.fill(content, (byte) 'B');
                zos.write(content);
                zos.closeEntry();
            }
        }

        forgeDeclaredSizesForAllEntries(zip, 1L);

        IOException ex =
                assertThrows(
                        IOException.class, () -> SkillMaterializer.extractZipSafely(zip, limits));
        assertTrue(
                ex.getMessage().contains("total extracted size"),
                "byte counter must reject cumulative total, got: " + ex.getMessage());
    }

    // ---- copyBounded: the streaming byte counters, tested directly (independent of zip metadata).

    @ParameterizedTest
    @CsvSource({"100, 100, 0, 100", "424, 1024, 600, 1024"})
    void copyBoundedAcceptsExactLimits(
            int size, long entryLimit, long alreadyWritten, long totalLimit) throws IOException {
        byte[] input = filled(size);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long written =
                SkillMaterializer.copyBounded(
                        new ByteArrayInputStream(input),
                        out,
                        "e",
                        entryLimit,
                        alreadyWritten,
                        totalLimit);
        assertEquals(size, written);
        assertArrayEquals(input, out.toByteArray());
    }

    @ParameterizedTest
    @CsvSource(
            value = {
                "101, 100, 0, 1000, 'e' exceeds the per-entry limit of 100",
                "600, 1024, 600, 1024, total extracted size exceeds the limit of 1024"
            },
            quoteCharacter = '"')
    void copyBoundedRejectsOversizedChunk(
            int size, long entryLimit, long alreadyWritten, long totalLimit, String message) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        IOException error =
                assertThrows(
                        IOException.class,
                        () ->
                                SkillMaterializer.copyBounded(
                                        new ByteArrayInputStream(filled(size)),
                                        out,
                                        "e",
                                        entryLimit,
                                        alreadyWritten,
                                        totalLimit));
        assertTrue(error.getMessage().contains(message), error.getMessage());
        assertEquals(0, out.size(), "An oversized chunk must not be written");
    }

    private static byte[] filled(int size) {
        byte[] bytes = new byte[size];
        Arrays.fill(bytes, (byte) 'x');
        return bytes;
    }

    // --- Limits.fromConfig: the four SkillOptions agent config options ---

    @Test
    void limitsFromConfigWithNoKeysReturnsDefaultValues() {
        SkillMaterializer.Limits limits =
                SkillMaterializer.Limits.fromConfig(new AgentConfiguration());

        assertEquals(64L * 1024 * 1024, limits.maxDownloadBytes);
        assertEquals(64L * 1024 * 1024, limits.maxExtractEntryBytes);
        assertEquals(256L * 1024 * 1024, limits.maxExtractTotalBytes);
        assertEquals(1_000, limits.maxExtractEntries);
    }

    @ParameterizedTest
    @CsvSource({
        "false, 11, 22, 33, 44",
        "true, 11, 22, 33, 44",
        "false, 1, 1, 1, 1",
        "true, 9223372036854775807, 9223372036854775807, 9223372036854775807, 2147483647"
    })
    void limitsFromConfigReadsValues(
            boolean strings, long download, long entry, long total, int entries) {
        AgentConfiguration config = new AgentConfiguration();
        if (strings) {
            config.setString("skill.max-download-bytes", String.valueOf(download));
            config.setString("skill.max-uncompressed-entry-bytes", String.valueOf(entry));
            config.setString("skill.max-uncompressed-total-bytes", String.valueOf(total));
            config.setString("skill.max-archive-entries", String.valueOf(entries));
        } else {
            config.set(SkillOptions.MAX_DOWNLOAD_BYTES, download);
            config.set(SkillOptions.MAX_UNCOMPRESSED_ENTRY_BYTES, entry);
            config.set(SkillOptions.MAX_UNCOMPRESSED_TOTAL_BYTES, total);
            config.set(SkillOptions.MAX_ARCHIVE_ENTRIES, entries);
        }
        SkillMaterializer.Limits limits = SkillMaterializer.Limits.fromConfig(config);
        assertEquals(download, limits.maxDownloadBytes);
        assertEquals(entry, limits.maxExtractEntryBytes);
        assertEquals(total, limits.maxExtractTotalBytes);
        assertEquals(entries, limits.maxExtractEntries);
    }

    @Test
    void limitsFromConfigSetsOneKeyAndDefaultsTheRest() {
        AgentConfiguration config = new AgentConfiguration();
        config.set(SkillOptions.MAX_ARCHIVE_ENTRIES, 7);

        SkillMaterializer.Limits limits = SkillMaterializer.Limits.fromConfig(config);

        assertEquals(7, limits.maxExtractEntries);
        assertEquals(defaultLimits().maxDownloadBytes, limits.maxDownloadBytes);
        assertEquals(defaultLimits().maxExtractEntryBytes, limits.maxExtractEntryBytes);
        assertEquals(defaultLimits().maxExtractTotalBytes, limits.maxExtractTotalBytes);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "skill.max-download-bytes", "skill.max-uncompressed-entry-bytes",
                "skill.max-uncompressed-total-bytes", "skill.max-archive-entries"
            })
    void limitsFromConfigRejectsNonPositiveValues(String key) {
        for (String value : new String[] {"0", "-1"}) {
            AgentConfiguration config = new AgentConfiguration();
            config.setString(key, value);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> SkillMaterializer.Limits.fromConfig(config),
                    key + "=" + value);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "skill.max-archive-entries, 3000000000",
        "skill.max-download-bytes, 9223372036854775808"
    })
    void limitsFromConfigRejectsValuesTooLargeForType(String key, String value) {
        AgentConfiguration config = new AgentConfiguration();
        config.setString(key, value);
        assertThrows(
                NumberFormatException.class, () -> SkillMaterializer.Limits.fromConfig(config));
    }
}
