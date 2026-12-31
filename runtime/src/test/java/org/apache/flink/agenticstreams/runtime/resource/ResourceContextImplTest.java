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

package org.apache.flink.agenticstreams.runtime.resource;

import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.skill.SkillManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Concurrency of the lazily built {@link SkillManager}. Every wait is bounded so a regression fails
 * instead of hanging. Tests tagged "Regression" fail on the monitor-based context they replace.
 */
class ResourceContextImplTest {

    private static final long WAIT_SECONDS = 10;
    private static final String TEMP_DIR_PREFIX = "flink-agents-skills-";

    /** Unique per test, so surviving materializations are attributable to this test only. */
    private String skillDir;

    private HttpServer server;
    private ExecutorService serverThreads;
    private final AtomicInteger requests = new AtomicInteger();
    private final Semaphore arrivals = new Semaphore(0);
    private final Map<Integer, CountDownLatch> holds = new ConcurrentHashMap<>();
    private volatile boolean released;
    private volatile int failingRequest = -1;
    private final List<ExecutorService> executors = new ArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        skillDir = "skill-" + UUID.randomUUID();
        byte[] body = skillZip(skillDir);
        serverThreads = Executors.newCachedThreadPool(daemon("http"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverThreads);
        server.createContext(
                "/skills.zip",
                exchange -> {
                    int request = requests.incrementAndGet();
                    arrivals.release();
                    try {
                        if (request == failingRequest) {
                            exchange.sendResponseHeaders(500, -1);
                            return;
                        }
                        if (!released && !hold(request).await(6 * WAIT_SECONDS, TimeUnit.SECONDS)) {
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        }
                        exchange.sendResponseHeaders(200, body.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(body);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
    }

    @AfterEach
    void stopServer() {
        releaseAll();
        executors.forEach(ExecutorService::shutdownNow);
        server.stop(0);
        serverThreads.shutdownNow();
    }

    private CountDownLatch hold(int request) {
        return holds.computeIfAbsent(request, k -> new CountDownLatch(1));
    }

    private void releaseAll() {
        released = true;
        holds.values().forEach(CountDownLatch::countDown);
    }

    private void awaitRequests(int count) throws InterruptedException {
        assertThat(arrivals.tryAcquire(count, WAIT_SECONDS, TimeUnit.SECONDS))
                .as("%d requests arrived", count)
                .isTrue();
    }

    private ExecutorService threads(int count) {
        ExecutorService executor = Executors.newFixedThreadPool(count, daemon("worker"));
        executors.add(executor);
        return executor;
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    private static <T> T get(Future<T> future) throws Exception {
        return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static byte[] skillZip(String dir) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(dir + "/SKILL.md"));
            zip.write(
                    ("---\nname: " + dir + "\ndescription: d\n---\nbody\n")
                            .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private ResourceCache rootCache() throws Exception {
        return new ResourceCache(
                Map.of(
                        ResourceType.SKILLS,
                        Map.of(
                                Skills.SKILLS_CONFIG,
                                JavaSerializableResourceProvider.createResourceProvider(
                                        Skills.SKILLS_CONFIG,
                                        ResourceType.SKILLS,
                                        Skills.fromUrlUnsafe(
                                                "http://127.0.0.1:"
                                                        + server.getAddress().getPort()
                                                        + "/skills.zip")))));
    }

    /** Resolves the configuration on this (init) thread, so workers only build managers. */
    private static ResourceCache opened(ResourceCache cache) throws Exception {
        cache.getResource(Skills.SKILLS_CONFIG, ResourceType.SKILLS);
        return cache;
    }

    private List<String> skillDirs(ResourceContextImpl context) throws Exception {
        return context.getSkillDirs(List.of(skillDir));
    }

    /** Materialization roots of this test that still exist on disk. */
    private List<Path> survivingRoots() throws IOException {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        try (Stream<Path> roots = Files.list(tmp)) {
            return roots.filter(Files::isDirectory)
                    .filter(root -> root.getFileName().toString().startsWith(TEMP_DIR_PREFIX))
                    .filter(this::containsSkill)
                    .collect(Collectors.toList());
        }
    }

    private boolean containsSkill(Path root) {
        try (Stream<Path> paths = Files.walk(root, 3)) {
            return paths.anyMatch(path -> path.getFileName().toString().equals(skillDir));
        } catch (IOException e) {
            // Deleted while walking.
            return false;
        }
    }

    private static Path rootOf(List<String> dirs) {
        Path dir = Path.of(dirs.get(0)).toAbsolutePath();
        while (!dir.getFileName().toString().startsWith(TEMP_DIR_PREFIX)) {
            dir = dir.getParent();
        }
        return dir;
    }

    @Test
    @Timeout(60)
    void concurrentFirstUsePublishesOneManager() throws Exception {
        int workers = 4;
        ResourceCache cache = opened(rootCache());
        ResourceContextImpl context = cache.getResourceContext();
        ExecutorService pool = threads(workers);
        CyclicBarrier barrier = new CyclicBarrier(workers);
        List<Future<List<String>>> results = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            results.add(
                    pool.submit(
                            () -> {
                                barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
                                return skillDirs(context);
                            }));
        }
        awaitRequests(workers);
        releaseAll();

        List<Path> roots = new ArrayList<>();
        for (Future<List<String>> result : results) {
            roots.add(rootOf(get(result)));
        }
        Path published = rootOf(skillDirs(context));
        assertThat(roots).containsOnly(published);
        assertThat(context.getSkillManager()).isSameAs(context.getSkillManager());
        assertThat(requests).hasValue(workers);
        assertThat(survivingRoots()).containsExactly(published);

        cache.close();
        assertThat(survivingRoots()).isEmpty();
    }

    /** Regression: close() does not wait for a build, and the late build is discarded. */
    @Test
    @Timeout(60)
    void closeRacingBuildDiscardsTheLateManager() throws Exception {
        ResourceContextImpl context = opened(rootCache()).getResourceContext();
        ExecutorService pool = threads(2);
        Future<List<String>> builder = pool.submit(() -> skillDirs(context));
        awaitRequests(1);

        get(
                pool.submit(
                        () -> {
                            context.close();
                            return null;
                        }));
        releaseAll();

        assertThatThrownBy(() -> get(builder))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reset by close()");
        assertThat(survivingRoots()).isEmpty();

        assertThat(skillDirs(context)).hasSize(1);
        assertThat(requests).hasValue(2);
        context.close();
    }

    /**
     * An inheriting child re-reads the owner's manager on every call. Without a child close this is
     * a regression test: the previous context kept the borrowed, closed manager.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(60)
    void inheritedManagerFollowsOwnerRebuild(boolean closeChildFirst) throws Exception {
        releaseAll();
        ResourceCache root = opened(rootCache());
        ResourceCache child = new ResourceCache(Map.of(), getClass().getClassLoader(), root);
        ResourceContextImpl rootContext = root.getResourceContext();
        ResourceContextImpl childContext = child.getResourceContext();

        SkillManager first = childContext.getSkillManager();
        assertThat(first).isNotNull().isSameAs(rootContext.getSkillManager());
        Path firstRoot = rootOf(skillDirs(childContext));
        if (closeChildFirst) {
            childContext.close();
            assertThat(firstRoot).exists();
        }
        rootContext.close();
        assertThat(firstRoot).doesNotExist();

        SkillManager rebuilt = rootContext.getSkillManager();
        assertThat(rebuilt).isNotNull().isNotSameAs(first);
        assertThat(requests).hasValue(2);
        assertThat(childContext.getSkillManager()).isSameAs(rebuilt);
        assertThat(rootOf(skillDirs(childContext))).exists().isNotEqualTo(firstRoot);
        root.close();
    }

    @Test
    @Timeout(60)
    void unconfiguredStateSurvivesClose() throws Exception {
        ResourceCache cache = new ResourceCache(Map.of());
        ResourceContextImpl context = cache.getResourceContext();
        assertThat(context.getSkillDirs(List.of("github"))).isEmpty();

        context.close();
        cache.put(
                Skills.SKILLS_CONFIG,
                ResourceType.SKILLS,
                Skills.fromLocalDir(
                        Path.of("src/test/resources/skills").toAbsolutePath().toString()));

        assertThat(context.getSkillDirs(List.of("github"))).isEmpty();
        assertThat(context.getSkillManager()).isNull();
    }

    @Test
    @Timeout(60)
    void creationFailureIsRetried() throws Exception {
        failingRequest = 1;
        releaseAll();
        ResourceContextImpl context = opened(rootCache()).getResourceContext();

        assertThatThrownBy(() -> skillDirs(context)).isInstanceOf(Exception.class);
        assertThat(skillDirs(context)).hasSize(1);
        assertThat(requests).hasValue(2);
        context.close();
        assertThat(survivingRoots()).isEmpty();
    }
}
