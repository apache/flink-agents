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

package org.apache.flink.agenticstreams.runtime;

import com.sun.net.httpserver.HttpServer;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.plan.subagent.SubagentConstants;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;
import org.apache.flink.agenticstreams.runtime.resource.ResourceContextImpl;
import org.apache.flink.agenticstreams.runtime.skill.SkillManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Randomized stress and interleaving tests for the lock-free hit / per-cache init lock design of
 * {@link ResourceCache}, {@link ToolHookResolver} and {@link ResourceContextImpl}. Every wait is
 * bounded, so a deadlock fails with a thread dump instead of hanging.
 */
public class ResourceCacheConcurrencyStressTest {

    private static final long WAIT_SECONDS = 10;
    private static final long RUN_MILLIS = 1500;
    private static final String TEMP_DIR_PREFIX = "flink-agents-skills-";
    private static final String THREAD_PREFIX = "stress-";

    private final List<ExecutorService> executors = new ArrayList<>();
    private final Queue<String> violations = new ConcurrentLinkedQueue<>();
    @Nullable private HttpServer server;

    @AfterEach
    void shutdown() {
        executors.forEach(ExecutorService::shutdownNow);
        if (server != null) {
            server.stop(0);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Resource tree: hits, misses, recursive and cross-scope dependencies, injected failures.
    // ---------------------------------------------------------------------------------------

    /** Per-key bookkeeping: every instance a provider produced. */
    private static final class Key {
        final String name;
        final List<Tracked> instances = new CopyOnWriteList();
        final AtomicInteger attempts = new AtomicInteger();

        Key(String name) {
            this.name = name;
        }
    }

    /** {@code java.util.concurrent.CopyOnWriteArrayList} under a short alias. */
    private static final class CopyOnWriteList
            extends java.util.concurrent.CopyOnWriteArrayList<Tracked> {}

    /** A resource whose open resolves its dependencies and may fail on its first attempt. */
    private final class Tracked extends Resource {
        private final Key key;
        private final ResourceContext context;
        private final List<String> dependencies;
        private final int failMode;
        private final AtomicInteger closes = new AtomicInteger();
        private volatile boolean opened;

        private Tracked(Key key, ResourceContext context, List<String> deps, int failMode) {
            this.key = key;
            this.context = context;
            this.dependencies = deps;
            this.failMode = failMode;
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.CHAT_MODEL;
        }

        @Override
        public void open() throws Exception {
            for (String dependency : dependencies) {
                Resource resource = context.getResource(dependency, ResourceType.CHAT_MODEL);
                checkPublished(dependency, resource);
            }
            Thread.yield();
            if (failMode == 1) {
                throw new IllegalStateException("injected open failure");
            }
            if (failMode == 2) {
                throw new AssertionError("injected open error");
            }
            opened = true;
        }

        @Override
        public void close() {
            if (closes.incrementAndGet() > 1) {
                violations.add("double close of " + key.name);
            }
        }
    }

    private void checkPublished(String name, Resource resource) {
        if (!(resource instanceof Tracked)) {
            violations.add(name + " resolved to " + resource);
            return;
        }
        Tracked tracked = (Tracked) resource;
        if (!tracked.opened) {
            violations.add(name + " visible before open() completed");
        }
        if (tracked.closes.get() != 0) {
            violations.add(name + " visible after close()");
        }
    }

    private static boolean isInjected(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().startsWith("injected")) {
                return true;
            }
            for (Throwable suppressed : t.getSuppressed()) {
                if (isInjected(suppressed)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isFailFast(Throwable failure) {
        return failure instanceof IllegalStateException
                && failure.getMessage() != null
                && failure.getMessage().contains("from an asynchronous thread");
    }

    private ResourceProvider trackedProvider(
            Map<String, Key> keys,
            BooleanSupplier isInit,
            String scope,
            String name,
            List<String> deps,
            int failFirstMode) {
        Key key = keys.computeIfAbsent(scope + "/" + name, Key::new);
        return new ResourceProvider(name, ResourceType.CHAT_MODEL) {
            @Override
            public Resource provide(ResourceContext context) {
                if (!isInit.getAsBoolean()) {
                    violations.add("provider of " + key.name + " ran on a non-init thread");
                }
                int attempt = key.attempts.incrementAndGet();
                if (attempt == 1 && failFirstMode == 3) {
                    throw new IllegalStateException("injected provide failure");
                }
                Tracked tracked = new Tracked(key, context, deps, attempt == 1 ? failFirstMode : 0);
                key.instances.add(tracked);
                return tracked;
            }
        };
    }

    /** Scope tree: root, siblings c1 and c2, grandchild g1 under c1. */
    private static final String[] SCOPES = {"root", "c1", "c2", "g1"};

    private static final int RESOURCES_PER_SCOPE = 6;

    @Nullable
    private static String parentOf(String scope) {
        switch (scope) {
            case "c1":
            case "c2":
                return "root";
            case "g1":
                return "c1";
            default:
                return null;
        }
    }

    private Map<String, Map<String, ResourceProvider>> treeProviders(
            Map<String, Key> keys, BooleanSupplier isInit) {
        Map<String, Map<String, ResourceProvider>> byScope = new HashMap<>();
        for (String scope : SCOPES) {
            Map<String, ResourceProvider> providers = new HashMap<>();
            String parent = parentOf(scope);
            for (int i = 0; i < RESOURCES_PER_SCOPE; i++) {
                List<String> deps = new ArrayList<>();
                if (i > 0) {
                    deps.add(scope + "-" + (i - 1));
                }
                if (parent != null) {
                    // Inherited name, resolved by fallback to the parent while holding this
                    // scope's init lock.
                    deps.add(parent + "-" + i);
                }
                // A local "shared" shadows the ancestors' one.
                if (i == RESOURCES_PER_SCOPE - 1) {
                    deps.add("shared");
                }
                int failMode = i % 3 == 2 ? (i == 5 ? 2 : 1) : (i == 3 ? 3 : 0);
                String name = scope + "-" + i;
                providers.put(name, trackedProvider(keys, isInit, scope, name, deps, failMode));
            }
            providers.put(
                    "shared",
                    trackedProvider(
                            keys, isInit, scope, "shared", List.of(), scope.equals("c2") ? 1 : 0));
            byScope.put(scope, providers);
        }
        return byScope;
    }

    private Map<String, ResourceCache> buildTree(
            Map<String, Map<String, ResourceProvider>> providers, BooleanSupplier isInit) {
        Map<String, ResourceCache> caches = new HashMap<>();
        AgentPlan rootPlan =
                new AgentPlan(Map.of(), Map.of(ResourceType.CHAT_MODEL, providers.get("root")));
        caches.put(
                "root",
                new ResourceCache(rootPlan, getClass().getClassLoader(), () -> null, isInit));
        for (String scope : new String[] {"c1", "c2", "g1"}) {
            caches.put(
                    scope,
                    new ResourceCache(
                            Map.of(ResourceType.CHAT_MODEL, providers.get(scope)),
                            List.of(),
                            getClass().getClassLoader(),
                            caches.get(parentOf(scope)),
                            scope));
        }
        return caches;
    }

    private ExecutorService pool(int threads, String name) {
        AtomicInteger index = new AtomicInteger();
        ThreadFactory factory =
                runnable -> {
                    Thread thread =
                            new Thread(
                                    runnable, THREAD_PREFIX + name + "-" + index.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                };
        ExecutorService executor = Executors.newFixedThreadPool(threads, factory);
        executors.add(executor);
        return executor;
    }

    /** Waits for every future with a shared deadline, dumping stress threads on a timeout. */
    private static void joinAll(List<? extends Future<?>> futures) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        for (Future<?> future : futures) {
            try {
                future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                throw new AssertionError("Stress thread hung (deadlock?)\n" + threadDump(), e);
            }
        }
    }

    private static String threadDump() {
        StringBuilder dump = new StringBuilder();
        for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
            if (!entry.getKey().getName().startsWith(THREAD_PREFIX)) {
                continue;
            }
            dump.append(entry.getKey().getName())
                    .append(' ')
                    .append(entry.getKey().getState())
                    .append('\n');
            for (StackTraceElement element : entry.getValue()) {
                dump.append("    at ").append(element).append('\n');
            }
        }
        return dump.toString();
    }

    /**
     * Init threads (the predicate holds for several of them, like the mailbox thread plus an
     * execution-lock holder) and workers hammer a four-scope tree. Asserts: a hit never exposes an
     * unopened or closed instance, a name publishes exactly one instance, providers run only on
     * init threads and once per publication plus once per failed attempt, every failed instance is
     * closed exactly once, and nothing hangs.
     */
    @Test
    @Timeout(120)
    void randomizedTreeStress() throws Exception {
        for (int round = 0; round < 5; round++) {
            runTreeRound(round);
        }
    }

    private void runTreeRound(int round) throws Exception {
        Set<Thread> initThreads = ConcurrentHashMap.newKeySet();
        initThreads.add(Thread.currentThread());
        BooleanSupplier isInit = () -> initThreads.contains(Thread.currentThread());
        Map<String, Key> keys = new ConcurrentHashMap<>();
        Map<String, ResourceCache> caches = buildTree(treeProviders(keys, isInit), isInit);
        Map<String, Resource> published = new ConcurrentHashMap<>();

        int initCount = 3;
        int workerCount = 4;
        ExecutorService initPool = pool(initCount, "init");
        ExecutorService workerPool = pool(workerCount, "worker");
        CyclicBarrier start = new CyclicBarrier(initCount + workerCount);
        long stopAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RUN_MILLIS / 5);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < initCount + workerCount; t++) {
            boolean init = t < initCount;
            long seed = round * 1000L + t;
            futures.add(
                    (init ? initPool : workerPool)
                            .submit(
                                    () -> {
                                        if (init) {
                                            initThreads.add(Thread.currentThread());
                                        }
                                        start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                                        Random random = new Random(seed);
                                        while (System.nanoTime() < stopAt) {
                                            treeOp(random, init, caches, published);
                                        }
                                        return null;
                                    }));
        }
        joinAll(futures);
        initThreads.clear();
        initThreads.add(Thread.currentThread());

        // Settle: resolve everything once more from an init thread.
        for (String scope : SCOPES) {
            for (int i = 0; i < RESOURCES_PER_SCOPE; i++) {
                resolveUntilSuccess(caches.get(scope), scope + "-" + i, published, scope);
            }
            resolveUntilSuccess(caches.get(scope), "shared", published, scope);
        }
        assertThat(violations).isEmpty();

        for (Key key : keys.values()) {
            List<Tracked> openedInstances =
                    key.instances.stream().filter(r -> r.opened).collect(Collectors.toList());
            assertThat(openedInstances).as("published instances of %s", key.name).hasSize(1);
            assertThat(published.get(key.name)).isSameAs(openedInstances.get(0));
            // Only the injected provide() failure calls a provider without producing an instance.
            assertThat(key.attempts.get() - key.instances.size())
                    .as("failed provider calls of %s", key.name)
                    .isBetween(0, 1);
            for (Tracked instance : key.instances) {
                assertThat(instance.closes.get())
                        .as("closes of %s (opened=%s)", key.name, instance.opened)
                        .isEqualTo(instance.opened ? 0 : 1);
            }
        }

        for (String scope : new String[] {"g1", "c1", "c2", "root"}) {
            caches.get(scope).close();
        }
        for (Key key : keys.values()) {
            for (Tracked instance : key.instances) {
                assertThat(instance.closes.get()).as("closes of %s", key.name).isEqualTo(1);
            }
        }
        assertThat(violations).isEmpty();
    }

    private void resolveUntilSuccess(
            ResourceCache cache, String name, Map<String, Resource> published, String scope)
            throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                Resource resource = cache.getResource(name, ResourceType.CHAT_MODEL);
                checkPublished(name, resource);
                recordPublication(scope + "/" + name, resource, published);
                return;
            } catch (Throwable t) {
                if (!isInjected(t) || attempt > RESOURCES_PER_SCOPE * SCOPES.length) {
                    throw t;
                }
            }
        }
    }

    private void recordPublication(String key, Resource resource, Map<String, Resource> published) {
        Resource previous = published.putIfAbsent(key, resource);
        if (previous != null && previous != resource) {
            violations.add("two instances published for " + key);
        }
    }

    private void treeOp(
            Random random,
            boolean init,
            Map<String, ResourceCache> caches,
            Map<String, Resource> published) {
        String scope = SCOPES[random.nextInt(SCOPES.length)];
        ResourceCache cache = caches.get(scope);
        int op = random.nextInt(10);
        try {
            if (init && op == 0) {
                cache.put("put-" + random.nextInt(3), ResourceType.TOOL, new TestTool());
                return;
            }
            if (init && op == 1) {
                for (Resource resource : cache.eagerMaterialize(ResourceType.CHAT_MODEL)) {
                    checkPublished("eager in " + scope, resource);
                }
                return;
            }
            if (op == 2) {
                String name = "put-" + random.nextInt(3);
                // Tool lookups go through the tool view resolver.
                if (cache.hasResource(name, ResourceType.TOOL)) {
                    assertThat(cache.getResource(name, ResourceType.TOOL))
                            .isInstanceOf(TestTool.class);
                }
                return;
            }
            // Resolve a name visible from this scope: local, inherited, or the shadowed "shared".
            String owner = scope;
            int hops = random.nextInt(3);
            for (int i = 0; i < hops && parentOf(owner) != null; i++) {
                owner = parentOf(owner);
            }
            boolean shared = random.nextInt(6) == 0;
            String name = shared ? "shared" : owner + "-" + random.nextInt(RESOURCES_PER_SCOPE);
            Resource resource = cache.getResource(name, ResourceType.CHAT_MODEL);
            checkPublished(name, resource);
            recordPublication((shared ? scope : owner) + "/" + name, resource, published);
        } catch (Throwable t) {
            if (init ? isInjected(t) : isFailFast(t)) {
                return;
            }
            violations.add(
                    Thread.currentThread().getName()
                            + " unexpected "
                            + t
                            + (t.getCause() == null ? "" : " caused by " + t.getCause()));
        }
    }

    /** A cached tool that records nothing. */
    public static final class TestTool extends Resource {
        @Override
        public ResourceType getResourceType() {
            return ResourceType.TOOL;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Tool views: init threads cache, workers build uncached, put invalidates.
    // ---------------------------------------------------------------------------------------

    public static ToolHookContext tagAll(ToolHookContext ctx) {
        return ctx.setResult(ToolResponse.text(ctx.getResult().getText() + ":all"));
    }

    private static FunctionTool searchTool() throws Exception {
        return FunctionTool.forResource(
                "search",
                new JavaFunction(
                        ToolHooksTest.SearchAgent.class, "search", new Class<?>[] {String.class}),
                Map.of());
    }

    /**
     * Init threads and workers resolve hooked tool views in a root and a hooked child scope,
     * including an inherited {@code agent:} view, while one init thread replaces the root tool.
     * Views always run the full hook chain; a put is visible to the putting thread's next lookup;
     * workers only ever fail fast; nothing hangs.
     */
    @Test
    @Timeout(120)
    void randomizedToolViewStress() throws Exception {
        for (int round = 0; round < 5; round++) {
            runToolViewRound(round);
        }
    }

    private void runToolViewRound(int round) throws Exception {
        Set<Thread> initThreads = ConcurrentHashMap.newKeySet();
        initThreads.add(Thread.currentThread());
        BooleanSupplier isInit = () -> initThreads.contains(Thread.currentThread());
        ResourceCache root =
                new ResourceCache(
                        new AgentPlan(new ToolHooksTest.SearchAgent()),
                        getClass().getClassLoader(),
                        () -> null,
                        isInit);
        Agent childAgent =
                new Agent()
                        .addResource(
                                "all",
                                ResourceType.HOOK,
                                Hook.fromMethod(
                                        getClass().getMethod("tagAll", ToolHookContext.class)))
                        .addHooks(HookTarget.allTools(), ToolHookPoint.POST_CALL, List.of("all"));
        AgentPlan childPlan = new AgentPlan(childAgent);
        ResourceCache child =
                new ResourceCache(
                        childPlan.getResourceProviders(),
                        childPlan.getHookBindings(),
                        getClass().getClassLoader(),
                        root,
                        "child");
        SubagentSetup setup = mock(SubagentSetup.class);
        when(setup.getInputSchema()).thenReturn("{\"type\":\"object\"}");
        when(setup.getDescription()).thenReturn("Reviews.");
        root.put("reviewer", ResourceType.AGENT, setup);
        String agentTool = SubagentConstants.TOOL_NAME_PREFIX + "reviewer";
        Set<Tool> putTools = ConcurrentHashMap.newKeySet();

        int initCount = 3;
        int workerCount = 4;
        ExecutorService initPool = pool(initCount, "init");
        ExecutorService workerPool = pool(workerCount, "worker");
        CyclicBarrier start = new CyclicBarrier(initCount + workerCount);
        long stopAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RUN_MILLIS / 5);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < initCount + workerCount; t++) {
            boolean init = t < initCount;
            boolean putter = t == 0;
            long seed = round * 1000L + t;
            futures.add(
                    (init ? initPool : workerPool)
                            .submit(
                                    () -> {
                                        if (init) {
                                            initThreads.add(Thread.currentThread());
                                        }
                                        start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                                        Random random = new Random(seed);
                                        while (System.nanoTime() < stopAt) {
                                            toolOp(
                                                    random, init, putter, root, child, agentTool,
                                                    putTools);
                                        }
                                        return null;
                                    }));
        }
        joinAll(futures);
        assertThat(violations).isEmpty();
        child.close();
        root.close();
    }

    private void toolOp(
            Random random,
            boolean init,
            boolean putter,
            ResourceCache root,
            ResourceCache child,
            String agentTool,
            Set<Tool> putTools) {
        int op = random.nextInt(8);
        try {
            if (putter && op == 0) {
                FunctionTool fresh = searchTool();
                putTools.add(fresh);
                root.put("search", ResourceType.TOOL, fresh);
                Resource view = root.getResource("search", ResourceType.TOOL);
                if (!(view instanceof HookedTool) || ((HookedTool) view).getDelegate() != fresh) {
                    violations.add("put not visible to the putting thread: " + view);
                }
                return;
            }
            if (init && op == 1) {
                root.eagerMaterialize(ResourceType.HOOK);
                child.eagerMaterialize(ResourceType.HOOK);
                return;
            }
            if (op == 2) {
                Resource view = child.getResource(agentTool, ResourceType.TOOL);
                if (((Tool) view).getResourceContext() != child.getResourceContext()
                        || !((Tool) view).getMetadata().getDescription().startsWith("Reviews.")) {
                    violations.add("bad agent view " + view);
                }
                return;
            }
            boolean inChild = random.nextBoolean();
            Resource view = (inChild ? child : root).getResource("search", ResourceType.TOOL);
            String text = ((Tool) view).call(new ToolParameters(Map.of("query", "q"))).getText();
            String expected = inChild ? "q!:tag:all" : "q!:tag";
            if (!expected.equals(text)) {
                violations.add("view returned " + text + " instead of " + expected);
            }
        } catch (Throwable t) {
            if (!init && isFailFast(t)) {
                return;
            }
            violations.add(
                    Thread.currentThread().getName()
                            + " unexpected "
                            + t
                            + (t.getCause() == null ? "" : " caused by " + t.getCause()));
        }
    }

    // ---------------------------------------------------------------------------------------
    // SkillManager: concurrent builds, inherited delegation and close() racing everything.
    // ---------------------------------------------------------------------------------------

    private final AtomicInteger skillRequests = new AtomicInteger();
    private final AtomicInteger failingEvery = new AtomicInteger();

    private String startSkillServer(String skillDir) throws IOException {
        byte[] body = skillZip(skillDir);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool(8, "http"));
        server.createContext(
                "/skills.zip",
                exchange -> {
                    try {
                        int request = skillRequests.incrementAndGet();
                        int every = failingEvery.get();
                        if (every > 0 && request % every == 0) {
                            exchange.sendResponseHeaders(500, -1);
                            return;
                        }
                        exchange.sendResponseHeaders(200, body.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(body);
                        }
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/skills.zip";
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

    private static List<Path> survivingRoots(String skillDir) throws IOException {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        try (Stream<Path> roots = Files.list(tmp)) {
            return roots.filter(Files::isDirectory)
                    .filter(root -> root.getFileName().toString().startsWith(TEMP_DIR_PREFIX))
                    .filter(root -> containsSkill(root, skillDir))
                    .collect(Collectors.toList());
        }
    }

    private static boolean containsSkill(Path root, String skillDir) {
        try (Stream<Path> paths = Files.walk(root, 3)) {
            return paths.anyMatch(path -> path.getFileName().toString().equals(skillDir));
        } catch (IOException | java.io.UncheckedIOException e) {
            return false;
        }
    }

    private static ResourceProvider urlSkills(String url) throws Exception {
        return JavaSerializableResourceProvider.createResourceProvider(
                Skills.SKILLS_CONFIG, ResourceType.SKILLS, Skills.fromUrlUnsafe(url));
    }

    /**
     * Workers build, read and close skill managers in a root scope, an inheriting child and an
     * inheriting grandchild, while a sibling scope owns its own configuration and some builds fail.
     * The only acceptable failures are a close() reset or the injected download failure. Afterwards
     * every scope still resolves one manager, and closing the caches leaves no materialized
     * directory behind.
     */
    @Test
    @Timeout(120)
    void randomizedSkillManagerStress() throws Exception {
        String skillDir = "skill-" + UUID.randomUUID();
        String url = startSkillServer(skillDir);
        failingEvery.set(7);

        ResourceCache root =
                new ResourceCache(
                        Map.of(ResourceType.SKILLS, Map.of(Skills.SKILLS_CONFIG, urlSkills(url))));
        ResourceCache child = new ResourceCache(Map.of(), getClass().getClassLoader(), root);
        ResourceCache grandchild = new ResourceCache(Map.of(), getClass().getClassLoader(), child);
        ResourceCache sibling =
                new ResourceCache(
                        Map.of(ResourceType.SKILLS, Map.of(Skills.SKILLS_CONFIG, urlSkills(url))),
                        getClass().getClassLoader(),
                        root);
        root.getResource(Skills.SKILLS_CONFIG, ResourceType.SKILLS);
        sibling.getResource(Skills.SKILLS_CONFIG, ResourceType.SKILLS);
        List<ResourceContextImpl> contexts =
                List.of(
                        root.getResourceContext(),
                        child.getResourceContext(),
                        grandchild.getResourceContext(),
                        sibling.getResourceContext());

        int workerCount = 6;
        ExecutorService workers = pool(workerCount, "worker");
        CyclicBarrier start = new CyclicBarrier(workerCount);
        long stopAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RUN_MILLIS);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < workerCount; t++) {
            long seed = t;
            futures.add(
                    workers.submit(
                            () -> {
                                start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                                Random random = new Random(seed);
                                while (System.nanoTime() < stopAt) {
                                    skillOp(random, contexts, skillDir);
                                }
                                return null;
                            }));
        }
        joinAll(futures);
        assertThat(violations).isEmpty();

        failingEvery.set(0);
        SkillManager rootManager = root.getResourceContext().getSkillManager();
        assertThat(child.getResourceContext().getSkillManager()).isSameAs(rootManager);
        assertThat(grandchild.getResourceContext().getSkillManager()).isSameAs(rootManager);
        SkillManager siblingManager = sibling.getResourceContext().getSkillManager();
        assertThat(siblingManager).isNotNull().isNotSameAs(rootManager);
        assertThat(survivingRoots(skillDir)).hasSize(2);

        grandchild.close();
        child.close();
        assertThat(survivingRoots(skillDir)).hasSize(2);
        sibling.close();
        root.close();
        assertThat(survivingRoots(skillDir)).isEmpty();
    }

    private void skillOp(Random random, List<ResourceContextImpl> contexts, String skillDir) {
        ResourceContextImpl context = contexts.get(random.nextInt(contexts.size()));
        int op = random.nextInt(10);
        try {
            if (op == 0) {
                context.close();
            } else if (op < 4) {
                context.getSkillManager();
            } else {
                List<String> dirs = context.getSkillDirs(List.of(skillDir));
                if (dirs.size() != 1) {
                    violations.add("expected one skill dir, got " + dirs);
                }
            }
        } catch (Throwable t) {
            if (t instanceof IllegalStateException
                    && String.valueOf(t.getMessage()).contains("reset by close()")) {
                return;
            }
            for (Throwable c = t; c != null; c = c.getCause()) {
                if (String.valueOf(c.getMessage()).contains("500")) {
                    return;
                }
            }
            violations.add(Thread.currentThread().getName() + " unexpected " + t);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Deterministic SkillState races at the hasResource seam.
    // ---------------------------------------------------------------------------------------

    /** Parks one designated thread in {@code hasResource(SKILLS_CONFIG)}. */
    private static final class SkillSeamCache extends ResourceCache {
        private final CountDownLatch parked = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile Thread gated;

        private SkillSeamCache(
                Map<ResourceType, Map<String, ResourceProvider>> providers,
                @Nullable ResourceCache parent) {
            super(providers, SkillSeamCache.class.getClassLoader(), parent);
        }

        @Override
        public boolean hasResource(String name, ResourceType type) {
            if (Thread.currentThread() == gated && Skills.SKILLS_CONFIG.equals(name)) {
                gated = null;
                parked.countDown();
                try {
                    if (!release.await(6 * WAIT_SECONDS, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("seam never released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return super.hasResource(name, type);
        }
    }

    private static <T> T get(Future<T> future) throws Exception {
        return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private <T> Future<T> gatedCall(SkillSeamCache seam, Callable<T> action) throws Exception {
        Future<T> future =
                pool(1, "gated")
                        .submit(
                                () -> {
                                    seam.gated = Thread.currentThread();
                                    return action.call();
                                });
        assertThat(seam.parked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        return future;
    }

    /**
     * Closes {@code context} while a lookup is parked in the seam; close() must not wait for it.
     */
    private void closeWhileParked(SkillSeamCache seam, ResourceContextImpl context)
            throws Exception {
        try {
            get(
                    pool(1, "close")
                            .submit(
                                    () -> {
                                        context.close();
                                        return null;
                                    }));
        } finally {
            seam.release.countDown();
        }
    }

    /**
     * A child close() racing its first inherited lookup fails that lookup without closing the
     * owner's manager, and the next lookup delegates to the same owner manager.
     */
    @Test
    @Timeout(60)
    void closeRacingInheritedPublishKeepsOwnerManager() throws Exception {
        String skillDir = "skill-" + UUID.randomUUID();
        String url = startSkillServer(skillDir);
        ResourceCache root =
                new ResourceCache(
                        Map.of(ResourceType.SKILLS, Map.of(Skills.SKILLS_CONFIG, urlSkills(url))));
        SkillSeamCache child = new SkillSeamCache(Map.of(), root);
        root.getResource(Skills.SKILLS_CONFIG, ResourceType.SKILLS);
        SkillManager owner = root.getResourceContext().getSkillManager();
        ResourceContextImpl childContext = child.getResourceContext();

        Future<SkillManager> racing = gatedCall(child, childContext::getSkillManager);
        closeWhileParked(child, childContext);

        assertThatThrownBy(() -> get(racing))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reset by close()");
        assertThat(survivingRoots(skillDir)).hasSize(1);
        assertThat(childContext.getSkillManager()).isSameAs(owner);
        assertThat(root.getResourceContext().getSkillManager()).isSameAs(owner);
        assertThat(skillRequests).hasValue(1);

        child.close();
        assertThat(survivingRoots(skillDir)).hasSize(1);
        root.close();
        assertThat(survivingRoots(skillDir)).isEmpty();
    }

    /** A close() racing the first lookup of an unconfigured scope does not latch anything. */
    @Test
    @Timeout(60)
    void closeRacingUnconfiguredPublishRecovers() throws Exception {
        SkillSeamCache cache = new SkillSeamCache(Map.of(), null);
        ResourceContextImpl context = cache.getResourceContext();

        Future<List<String>> racing =
                gatedCall(cache, () -> context.getSkillDirs(List.of("github")));
        closeWhileParked(cache, context);

        assertThatThrownBy(() -> get(racing))
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reset by close()");
        assertThat(context.getSkillDirs(List.of("github"))).isEmpty();
        assertThat(context.getSkillManager()).isNull();
    }
}
