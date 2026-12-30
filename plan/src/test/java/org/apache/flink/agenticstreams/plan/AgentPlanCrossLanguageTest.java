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

package org.apache.flink.agenticstreams.plan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions.ConditionEvaluationFailureStrategy;
import org.apache.flink.agenticstreams.api.chat.model.routing.ModelRouter;
import org.apache.flink.agenticstreams.api.chat.model.routing.Strategies;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.hooks.HookContext;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.plan.condition.TriggerCondition.ExpressionCondition;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.PythonSerializableResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Layer B plan-compile tests for cross-language {@code Function} descriptors on the Java side.
 *
 * <p>Mirrors {@code test_agent_plan_cross_language.py}. Confirms:
 *
 * <ul>
 *   <li>api → plan promotion in {@link
 *       AgentPlan#toPlanFunction(org.apache.flink.agenticstreams.api.function.Function)} handles
 *       both {@code PythonFunction} (cross-language) and {@code JavaFunction} (same-language)
 *       descriptors.
 *   <li>The compiled plan serializes to the expected wire JSON (snake_case action {@code exec}
 *       block).
 *   <li>JSON round-trips back into a structurally equivalent plan.
 *   <li>Java can deserialize Python's plan snapshot referencing a cross-language Java action body.
 * </ul>
 *
 * <p>Snapshots live under {@code e2e-test/cross-language-agent-plan-snapshots/}.
 */
public class AgentPlanCrossLanguageTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Static handler used as a JavaFunction target — must exist on the classpath for compile. */
    public static void handle(Event event, RunnerContext ctx) {
        // No-op: plan-compile only needs the method to resolve via Class.forName / getMethod.
    }

    private static Path snapshotDir;

    @BeforeAll
    static void resolveSnapshotDir() {
        // Maven sets user.dir to the module directory; repo root is its parent.
        Path repoRoot = Paths.get(System.getProperty("user.dir")).getParent();
        snapshotDir = repoRoot.resolve("e2e-test/cross-language-agent-plan-snapshots");
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    private static boolean regenerateRequested() {
        return Boolean.parseBoolean(System.getProperty("regenerate.snapshots", "false"));
    }

    private static org.apache.flink.agenticstreams.api.function.JavaFunction
            javaFunctionDescriptor() {
        return new org.apache.flink.agenticstreams.api.function.JavaFunction(
                AgentPlanCrossLanguageTest.class.getName(),
                "handle",
                List.of(Event.class.getName(), RunnerContext.class.getName()));
    }

    private static org.apache.flink.agenticstreams.api.function.PythonFunction
            pythonFunctionDescriptor() {
        // Use a target that exists on the Python side too — Python's `Action.__init__`
        // eagerly imports the module via `check_signature` during JSON deserialize,
        // so the cross-language snapshot must point at a real importable callable.
        // Mirror of `_dummy_action` in `test_agent_plan_cross_language.py`.
        return new org.apache.flink.agenticstreams.api.function.PythonFunction(
                "flink_agentic_streams.plan.tests.test_agent_plan_cross_language", "_dummy_action");
    }

    private static AgentPlan compileWithPythonAction() throws Exception {
        Agent agent = new Agent();
        agent.addAction(
                "handle",
                new String[] {InputEvent.EVENT_TYPE, "attributes.ready == true"},
                pythonFunctionDescriptor(),
                null);
        return new AgentPlan(agent);
    }

    private static AgentPlan compileWithJavaAction() throws Exception {
        Agent agent = new Agent();
        agent.addAction(
                "handle", new String[] {InputEvent.EVENT_TYPE}, javaFunctionDescriptor(), null);
        return new AgentPlan(agent);
    }

    // ── api → plan promotion (Java side) ───────────────────────────────────

    @Test
    void pythonRulesRouterSnapshotPassesJavaValidation() throws Exception {
        Path snapshot = snapshotDir.resolve("python/agent_plan_with_rules_router.json");
        AgentPlan restored = MAPPER.readValue(Files.readString(snapshot), AgentPlan.class);
        assertThat(restored.getResourceProviders().get(ResourceType.MODEL_ROUTER))
                .containsKey("router");
    }

    @Test
    void compileAgentWithJavaFunctionDescriptor() throws Exception {
        AgentPlan plan = compileWithJavaAction();

        Action action = plan.getActions().get("handle");
        assertThat(action).isNotNull();
        assertThat(action.getExec()).isInstanceOf(JavaFunction.class);

        JavaFunction planFn = (JavaFunction) action.getExec();
        assertThat(planFn.getQualName()).isEqualTo(AgentPlanCrossLanguageTest.class.getName());
        assertThat(planFn.getMethodName()).isEqualTo("handle");
        assertThat(planFn.getParameterTypes()).containsExactly(Event.class, RunnerContext.class);
    }

    @Test
    void compileAgentWithPythonFunctionDescriptor() throws Exception {
        AgentPlan plan = compileWithPythonAction();

        Action action = plan.getActions().get("handle");
        assertThat(action).isNotNull();
        assertThat(action.getExec()).isInstanceOf(PythonFunction.class);

        PythonFunction planFn = (PythonFunction) action.getExec();
        assertThat(planFn.getModule())
                .isEqualTo("flink_agentic_streams.plan.tests.test_agent_plan_cross_language");
        assertThat(planFn.getQualName()).isEqualTo("_dummy_action");
        assertThat(action.getTriggerConditions())
                .containsExactly(InputEvent.EVENT_TYPE, "attributes.ready == true");
    }

    @Test
    void compileWithJavaFunctionRequiresClassOnClasspath() {
        // Java plan-compile resolves FQNs eagerly (Class.forName), so an unknown class must fail
        // here, not later at dispatch.
        Agent agent = new Agent();
        org.apache.flink.agenticstreams.api.function.JavaFunction fake =
                new org.apache.flink.agenticstreams.api.function.JavaFunction(
                        "com.does.not.Exist", "ghost", List.of("java.lang.String"));
        agent.addAction("act", new String[] {InputEvent.EVENT_TYPE}, fake, null);

        Throwable thrown = null;
        try {
            new AgentPlan(agent);
        } catch (Throwable t) {
            thrown = t;
        }
        assertThat(thrown)
                .as("Java plan-compile should reject unresolvable JavaFunction class.")
                .isNotNull();
    }

    // ── Plan JSON shape (Java side) ────────────────────────────────────────

    @Test
    void javaPlanWithJavaActionHasExpectedExecShape() throws Exception {
        AgentPlan plan = compileWithJavaAction();
        JsonNode parsed = MAPPER.readTree(MAPPER.writeValueAsString(plan));
        JsonNode execBlock = parsed.get("actions").get("handle").get("exec");

        assertThat(execBlock.get("func_type").asText()).isEqualTo("JavaFunction");
        assertThat(execBlock.get("qualname").asText())
                .isEqualTo(AgentPlanCrossLanguageTest.class.getName());
        assertThat(execBlock.get("method_name").asText()).isEqualTo("handle");
        JsonNode params = execBlock.get("parameter_types");
        assertThat(params.isArray()).isTrue();
        assertThat(params.get(0).asText()).isEqualTo(Event.class.getName());
        assertThat(params.get(1).asText()).isEqualTo(RunnerContext.class.getName());
    }

    @Test
    void javaPlanWithPythonActionHasExpectedExecShape() throws Exception {
        AgentPlan plan = compileWithPythonAction();
        JsonNode parsed = MAPPER.readTree(MAPPER.writeValueAsString(plan));
        JsonNode execBlock = parsed.get("actions").get("handle").get("exec");

        assertThat(execBlock.get("func_type").asText()).isEqualTo("PythonFunction");
        assertThat(execBlock.get("module").asText())
                .isEqualTo("flink_agentic_streams.plan.tests.test_agent_plan_cross_language");
        assertThat(execBlock.get("qualname").asText()).isEqualTo("_dummy_action");
    }

    // ── Plan JSON round-trip (Java side) ───────────────────────────────────

    @Test
    void javaPlanWithJavaActionRoundTripsThroughJson() throws Exception {
        AgentPlan plan = compileWithJavaAction();
        String json = MAPPER.writeValueAsString(plan);
        AgentPlan restored = MAPPER.readValue(json, AgentPlan.class);

        Action action = restored.getActions().get("handle");
        assertThat(action.getExec()).isInstanceOf(JavaFunction.class);
        JavaFunction jf = (JavaFunction) action.getExec();
        assertThat(jf.getQualName()).isEqualTo(AgentPlanCrossLanguageTest.class.getName());
        assertThat(jf.getMethodName()).isEqualTo("handle");
    }

    @Test
    void javaPlanWithPythonActionRoundTripsThroughJson() throws Exception {
        AgentPlan plan = compileWithPythonAction();
        String json = MAPPER.writeValueAsString(plan);
        AgentPlan restored = MAPPER.readValue(json, AgentPlan.class);

        Action action = restored.getActions().get("handle");
        assertThat(action.getExec()).isInstanceOf(PythonFunction.class);
        PythonFunction pf = (PythonFunction) action.getExec();
        assertThat(pf.getModule())
                .isEqualTo("flink_agentic_streams.plan.tests.test_agent_plan_cross_language");
        assertThat(pf.getQualName()).isEqualTo("_dummy_action");
        assertThat(action.getTriggerConditions())
                .containsExactly(InputEvent.EVENT_TYPE, "attributes.ready == true");
        assertThat(action.getClassifiedTriggerConditions().get(1))
                .isInstanceOf(ExpressionCondition.class);
    }

    // ── Cross-language snapshot (Java writes / Python reads) ───────────────

    @Test
    void regenerateJavaPlanWithPythonActionSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        AgentPlan plan = compileWithPythonAction();
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(plan);

        Path target = snapshotDir.resolve("java/agent_plan_with_python_action.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, json + "\n");
    }

    @Test
    void javaPlanWithPythonActionSnapshotIsStable() throws Exception {
        Path committed = snapshotDir.resolve("java/agent_plan_with_python_action.json");
        assertTrue(
                Files.exists(committed),
                "Java plan snapshot missing from "
                        + committed
                        + ". Regenerate with -Dregenerate.snapshots=true and commit alongside the test.");

        AgentPlan plan = compileWithPythonAction();
        JsonNode actual = MAPPER.readTree(MAPPER.writeValueAsString(plan));
        JsonNode expected = MAPPER.readTree(Files.readString(committed));
        assertThat(actual).isEqualTo(expected);
    }

    /** The provider's descriptor as the plan creates it from a declaration. */
    private static ResourceDescriptor routerResource(ResourceDescriptor declaration) {
        return org.apache.flink.agenticstreams.plan.routing.ModelRouter.resourceDescriptor(
                declaration);
    }

    /** A plan whose only resources are a judge-strategy router and its chat models. */
    private static AgentPlan compileWithJudgeRouter() throws Exception {
        Map<ResourceType, Map<String, ResourceProvider>> providers = new LinkedHashMap<>();
        ResourceDescriptor routerDescriptor =
                ModelRouter.of("small", "big")
                        .describe("big", "code and sql")
                        .strategy(Strategies.llm("judge"))
                        .defaultModel("small")
                        .fallback(true)
                        .build();
        Map<String, ResourceProvider> routers = new LinkedHashMap<>();
        routers.put(
                "router",
                new JavaResourceProvider(
                        "router", ResourceType.MODEL_ROUTER, routerResource(routerDescriptor)));
        providers.put(ResourceType.MODEL_ROUTER, routers);
        Map<String, ResourceProvider> chatModels = new LinkedHashMap<>();
        ResourceDescriptor model = new ResourceDescriptor("some.Clazz", Map.of());
        chatModels.put("small", new JavaResourceProvider("small", ResourceType.CHAT_MODEL, model));
        chatModels.put("big", new JavaResourceProvider("big", ResourceType.CHAT_MODEL, model));
        chatModels.put("judge", new JavaResourceProvider("judge", ResourceType.CHAT_MODEL, model));
        providers.put(ResourceType.CHAT_MODEL, chatModels);
        return new AgentPlan(Map.of(), providers);
    }

    @Test
    void regenerateJavaPlanWithJudgeRouterSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        AgentPlan plan = compileWithJudgeRouter();
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(plan);

        Path target = snapshotDir.resolve("java/agent_plan_with_judge_router.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, json + "\n");
    }

    @Test
    void javaPlanWithJudgeRouterSnapshotIsStable() throws Exception {
        Path committed = snapshotDir.resolve("java/agent_plan_with_judge_router.json");
        assertTrue(
                Files.exists(committed),
                "Judge-router plan snapshot missing from "
                        + committed
                        + ". Regenerate with -Dregenerate.snapshots=true and commit alongside the test.");

        AgentPlan plan = compileWithJudgeRouter();
        JsonNode actual = MAPPER.readTree(MAPPER.writeValueAsString(plan));
        JsonNode expected = MAPPER.readTree(Files.readString(committed));
        assertThat(actual).isEqualTo(expected);
    }

    /**
     * A plan whose only resources are two decision-model-strategy routers, their chat models and
     * the decision model: {@code router} declares the minimum (the common case) and {@code
     * router_full} every optional argument, so the Python side has each key's name and JSON type.
     */
    /** Insertion-ordered so the regenerated snapshot does not reorder the keys per JVM run. */
    private static Map<String, Object> decisionSetupArguments() {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("model", "m");
        arguments.put("connection", "conn");
        return arguments;
    }

    private static AgentPlan compileWithDecisionRouter() throws Exception {
        Map<ResourceType, Map<String, ResourceProvider>> providers = new LinkedHashMap<>();
        ResourceDescriptor routerDescriptor =
                ModelRouter.of("small", "big")
                        .describe("small", "short factual questions")
                        .describe("big", "code and sql")
                        .strategy(Strategies.decision("dm").withMinProbability(0.6))
                        .defaultModel("small")
                        .fallback(true)
                        .build();
        ResourceDescriptor fullDescriptor =
                ModelRouter.of("small", "big")
                        .describe("small", "short factual questions")
                        .describe("big", "code and sql")
                        .strategy(
                                Strategies.decision("dm", "Pick the candidate that should answer.")
                                        .withMinProbability(0.6)
                                        .withMaxContextChars(4000))
                        .defaultModel("small")
                        .build();
        Map<String, ResourceProvider> routers = new LinkedHashMap<>();
        routers.put(
                "router",
                new JavaResourceProvider(
                        "router", ResourceType.MODEL_ROUTER, routerResource(routerDescriptor)));
        routers.put(
                "router_full",
                new JavaResourceProvider(
                        "router_full", ResourceType.MODEL_ROUTER, routerResource(fullDescriptor)));
        providers.put(ResourceType.MODEL_ROUTER, routers);
        Map<String, ResourceProvider> chatModels = new LinkedHashMap<>();
        ResourceDescriptor model = new ResourceDescriptor("some.Clazz", Map.of());
        chatModels.put("small", new JavaResourceProvider("small", ResourceType.CHAT_MODEL, model));
        chatModels.put("big", new JavaResourceProvider("big", ResourceType.CHAT_MODEL, model));
        providers.put(ResourceType.CHAT_MODEL, chatModels);
        Map<String, ResourceProvider> decisionModels = new LinkedHashMap<>();
        decisionModels.put(
                "dm",
                new JavaResourceProvider(
                        "dm",
                        ResourceType.DECISION_MODEL,
                        new ResourceDescriptor("some.Setup", decisionSetupArguments())));
        providers.put(ResourceType.DECISION_MODEL, decisionModels);
        Map<String, ResourceProvider> connections = new LinkedHashMap<>();
        connections.put(
                "conn",
                new JavaResourceProvider("conn", ResourceType.DECISION_MODEL_CONNECTION, model));
        providers.put(ResourceType.DECISION_MODEL_CONNECTION, connections);
        return new AgentPlan(Map.of(), providers);
    }

    @Test
    void regenerateJavaPlanWithDecisionRouterSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        AgentPlan plan = compileWithDecisionRouter();
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(plan);

        Path target = snapshotDir.resolve("java/agent_plan_with_decision_router.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, json + "\n");
    }

    @Test
    void javaPlanWithDecisionRouterSnapshotIsStable() throws Exception {
        Path committed = snapshotDir.resolve("java/agent_plan_with_decision_router.json");
        assertTrue(
                Files.exists(committed),
                "Decision-router plan snapshot missing from "
                        + committed
                        + ". Regenerate with -Dregenerate.snapshots=true and commit alongside the test.");

        AgentPlan plan = compileWithDecisionRouter();
        JsonNode actual = MAPPER.readTree(MAPPER.writeValueAsString(plan));
        JsonNode expected = MAPPER.readTree(Files.readString(committed));
        assertThat(actual).isEqualTo(expected);
    }

    /** A plan that nests a child agent carried by an ordinary resource descriptor. */
    private static AgentPlan compileWithInternalSubagent() throws Exception {
        Agent child = new Agent();
        child.addAction(
                "handle", new String[] {InputEvent.EVENT_TYPE}, javaFunctionDescriptor(), null);
        Agent root = new Agent();
        root.addResource("child", ResourceType.AGENT, child);
        return new AgentPlan(root);
    }

    @Test
    void regenerateJavaPlanWithInternalSubagentSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        AgentPlan plan = compileWithInternalSubagent();
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(plan);

        Path target = snapshotDir.resolve("java/agent_plan_with_internal_subagent.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, json + "\n");
    }

    @Test
    void javaPlanWithInternalSubagentSnapshotIsStable() throws Exception {
        Path committed = snapshotDir.resolve("java/agent_plan_with_internal_subagent.json");
        assertTrue(
                Files.exists(committed),
                "Internal sub-agent plan snapshot missing from "
                        + committed
                        + ". Regenerate with -Dregenerate.snapshots=true and commit alongside the test.");

        AgentPlan plan = compileWithInternalSubagent();
        JsonNode actual = MAPPER.readTree(MAPPER.writeValueAsString(plan));
        JsonNode expected = MAPPER.readTree(Files.readString(committed));
        assertThat(actual).isEqualTo(expected);
    }

    public static HookContext audit(HookContext ctx) {
        return ctx;
    }

    @Test
    void javaHookBindingSnapshot() throws Exception {
        Agent agent = new Agent();
        agent.addResource(
                "audit",
                ResourceType.HOOK,
                org.apache.flink.agenticstreams.api.hooks.Hook.fromMethod(
                        AgentPlanCrossLanguageTest.class.getMethod("audit", HookContext.class)));
        agent.addHooks(
                HookTarget.tools(List.of("search")), ToolHookPoint.PRE_CALL, List.of("audit"));
        agent.addHooks(
                HookTarget.mcpTools("github", "list_.*"),
                ToolHookPoint.POST_CALL,
                List.of("audit"));
        JsonNode actual = MAPPER.readTree(MAPPER.writeValueAsString(new AgentPlan(agent)));
        Path target = snapshotDir.resolve("java/agent_plan_with_hook_binding.json");
        if (regenerateRequested()) {
            Files.writeString(
                    target,
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(actual) + "\n");
        }
        assertThat(actual).isEqualTo(MAPPER.readTree(Files.readString(target)));
    }

    @Test
    void javaCanReadPythonHookBinding() throws Exception {
        String json =
                Files.readString(snapshotDir.resolve("python/agent_plan_with_hook_binding.json"));
        AgentPlan plan = MAPPER.readValue(json, AgentPlan.class);
        assertThat(plan.getHookBindings()).hasSize(2);
        HookTarget mcp = plan.getHookBindings().get(1).getTarget();
        assertThat(mcp.matches("list_issues", "github")).isTrue();
        assertThat(mcp.matches("delete_issue", "github")).isFalse();
        assertThat(mcp.matches("list_issues", "other")).isFalse();
        HookBinding binding = plan.getHookBindings().get(0);
        assertThat(binding.getTarget().getNames()).containsExactly("search");
        assertThat(binding.getHookPoint()).isEqualTo(ToolHookPoint.PRE_CALL);
        assertThat(binding.getHooks()).containsExactly("audit");

        PythonSerializableResourceProvider provider =
                (PythonSerializableResourceProvider)
                        plan.getResourceProviders().get(ResourceType.HOOK).get("audit");
        var foreign =
                new PythonSerializableResourceProvider(
                        provider.getName(),
                        provider.getType(),
                        "other",
                        "OtherHook",
                        provider.getSerialized());
        Hook hook = (Hook) foreign.provide(null);
        assertThat(hook.getFunction()).isInstanceOf(PythonFunction.class);
        assertThat(((PythonFunction) hook.getFunction()).getQualName()).isEqualTo("_audit");
    }

    @Test
    void javaCanDeserializePythonPlanWithJavaAction() throws Exception {
        Path snapshot = snapshotDir.resolve("python/agent_plan_with_java_action.json");
        assertTrue(
                Files.exists(snapshot),
                "Python plan snapshot missing from "
                        + snapshot
                        + ". Regenerate the Python side with REGENERATE_SNAPSHOTS=1 and commit alongside this test.");

        String json = Files.readString(snapshot);
        AgentPlan restored = MAPPER.readValue(json, AgentPlan.class);

        Action handle = restored.getActions().get("handle");
        assertThat(handle).isNotNull();
        assertThat(handle.getExec()).isInstanceOf(JavaFunction.class);
        JavaFunction jf = (JavaFunction) handle.getExec();
        assertThat(jf.getQualName()).isEqualTo("com.example.Handlers");
        assertThat(jf.getMethodName()).isEqualTo("handle");
        assertThat(handle.getTriggerConditions())
                .containsExactly(InputEvent.EVENT_TYPE, "attributes.ready == true");
        assertThat(handle.getClassifiedTriggerConditions().get(1))
                .isInstanceOf(ExpressionCondition.class);
        assertThat(
                        restored.getConfig()
                                .get(AgentExecutionOptions.CONDITION_EVALUATION_FAILURE_STRATEGY))
                .isEqualTo(ConditionEvaluationFailureStrategy.FAIL);
    }

    @Test
    void javaCanReadAndRewritePythonInternalSubagentDescriptor() throws Exception {
        Path fixture = snapshotDir.resolve("python/agent_plan_with_internal_subagent.json");
        AgentPlan plan = MAPPER.readValue(Files.readString(fixture), AgentPlan.class);
        AgentPlan restored = MAPPER.readValue(MAPPER.writeValueAsString(plan), AgentPlan.class);
        org.apache.flink.agenticstreams.plan.resourceprovider.JavaResourceProvider provider =
                (org.apache.flink.agenticstreams.plan.resourceprovider.JavaResourceProvider)
                        restored.getResourceProviders().get(ResourceType.AGENT).get("child");
        assertThat(provider.getDescriptor().getInitialArguments())
                .containsEntry("description", "Python child")
                .containsEntry("scope", "child")
                .doesNotContainKey("agent");
        AgentPlan child =
                org.apache.flink.agenticstreams.plan.subagent.InternalSubagentPlans.decode(
                        provider.getDescriptor());
        assertThat(child.getActions()).containsKey("handle");
        assertThat(child.getActions().get("handle").getExec()).isInstanceOf(PythonFunction.class);
    }
}
