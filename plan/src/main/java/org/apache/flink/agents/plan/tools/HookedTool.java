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

package org.apache.flink.agents.plan.tools;

import org.apache.flink.agents.api.hooks.CallRejectedException;
import org.apache.flink.agents.api.hooks.HookExecutionException;
import org.apache.flink.agents.api.hooks.ToolCallRequest;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.plan.resource.python.PythonMCPTool;
import org.apache.flink.agents.plan.utils.CancellationUtils;

import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/** A non-owning view of a tool and its effective hook chain in one agent scope. */
public class HookedTool extends Tool {
    /** A cross-language hook checks Python-produced results before encoding them for Java. */
    @FunctionalInterface
    public interface PythonHook extends UnaryOperator<ToolHookContext> {
        ToolHookContext apply(ToolHookContext context, boolean requireToolResponse);

        @Override
        default ToolHookContext apply(ToolHookContext context) {
            return apply(context, false);
        }
    }

    protected final Tool delegate;
    private final boolean requirePythonToolResponse;
    private final String target;
    private final List<UnaryOperator<ToolHookContext>> pre;
    private final List<UnaryOperator<ToolHookContext>> post;

    public HookedTool(
            String target,
            Tool delegate,
            List<UnaryOperator<ToolHookContext>> pre,
            List<UnaryOperator<ToolHookContext>> post) {
        super(delegate.getMetadata());
        this.resourceContext = delegate.getResourceContext();
        this.target = target;
        this.delegate = delegate;
        this.pre = List.copyOf(pre);
        this.post = List.copyOf(post);
        boolean pythonTool =
                delegate instanceof PythonMCPTool
                        || (delegate instanceof FunctionTool
                                && ((FunctionTool) delegate).getFunction()
                                        instanceof PythonFunction);
        this.requirePythonToolResponse =
                pythonTool
                        && (pre.stream().anyMatch(h -> !(h instanceof PythonHook))
                                || post.stream().anyMatch(h -> !(h instanceof PythonHook)));
    }

    public Tool getDelegate() {
        return delegate;
    }

    public List<UnaryOperator<ToolHookContext>> getPreHooks() {
        return pre;
    }

    public List<UnaryOperator<ToolHookContext>> getPostHooks() {
        return post;
    }

    @Override
    public ToolType getToolType() {
        return delegate.getToolType();
    }

    @Override
    public void setMetricGroup(FlinkAgentsMetricGroup group) {
        delegate.setMetricGroup(group);
    }

    protected ToolHookContext before(ToolParameters params) {
        ToolHookContext ctx = new Context(ToolCallRequest.of(target, params), null, null);
        for (UnaryOperator<ToolHookContext> hook : pre) {
            ctx = apply(hook, ctx);
            if (ctx instanceof Context && ((Context) ctx).rejection != null) {
                throw new CallRejectedException(((Context) ctx).rejection);
            }
            if (ctx.getResult() != null) {
                break;
            }
        }
        return ctx;
    }

    protected ToolCallRequest snapshotForPostHooks(ToolHookContext ctx) {
        return post.isEmpty() ? null : postHookRequest(ctx.getRequest());
    }

    public static ToolCallRequest postHookRequest(ToolCallRequest request) {
        String name = request.getToolName();
        return ToolCallRequest.of(name, request.getParameters().jsonCopy(name));
    }

    protected ToolResponse after(ToolCallRequest snapshot, ToolResponse result) {
        Objects.requireNonNull(result);
        for (UnaryOperator<ToolHookContext> hook : post) {
            ToolHookContext ctx = new Context(postHookRequest(snapshot), result, null);
            result = apply(hook, ctx).getResult();
        }
        return result;
    }

    private ToolHookContext apply(UnaryOperator<ToolHookContext> hook, ToolHookContext ctx) {
        try {
            if (hook instanceof PythonHook) {
                // Request identity can only be validated on the side that executes the hook.
                return ((PythonHook) hook).apply(ctx, requirePythonToolResponse);
            }
            ToolHookContext next = hook.apply(ctx);
            validateOutput(ctx, next);
            return next;
        } catch (RuntimeException ex) {
            UncapturableException.rethrowIfPresent(ex);
            if (CancellationUtils.isCancellation(ex)) {
                throw ex;
            }
            throw new HookExecutionException("Hook failed for tool " + target, ex);
        }
    }

    public static void validateOutput(ToolHookContext ctx, ToolHookContext next) {
        if (next == null
                || next.getRequest() == null
                || !ctx.getRequest().getToolName().equals(next.getRequest().getToolName())
                || (ctx.getResult() != null
                        && (next.getRequest() != ctx.getRequest() || next.getResult() == null))) {
            throw new IllegalArgumentException("Invalid hook result");
        }
    }

    @Override
    public ToolResponse call(ToolParameters params) {
        ToolHookContext ctx = before(params);
        ToolCallRequest snapshot = snapshotForPostHooks(ctx);
        ToolResponse result = ctx.getResult();
        if (result == null) {
            ToolParameters parameters = ctx.getRequest().getParameters();
            if (requirePythonToolResponse && delegate instanceof FunctionTool) {
                result = ((FunctionTool) delegate).call(parameters, target);
            } else if (requirePythonToolResponse && delegate instanceof PythonMCPTool) {
                result = ((PythonMCPTool) delegate).call(parameters, target);
            } else {
                result = delegate.call(parameters);
            }
        }
        return after(snapshot, result);
    }

    public static final class Context implements ToolHookContext {
        private final ToolCallRequest request;
        private final ToolResponse result;
        private final String rejection;

        public String getRejection() {
            return rejection;
        }

        public Context(ToolCallRequest request, ToolResponse result, String rejection) {
            this.request = request;
            this.result = result;
            this.rejection = rejection;
        }

        @Override
        public ToolCallRequest getRequest() {
            return request;
        }

        @Override
        public ToolResponse getResult() {
            return result;
        }

        @Override
        public ToolHookContext withRequest(ToolCallRequest next) {
            if (result != null || !request.getToolName().equals(next.getToolName())) {
                throw new IllegalArgumentException(
                        "Can only replace the request before calling the same tool");
            }
            return new Context(next, null, null);
        }

        @Override
        public ToolHookContext withResult(ToolResponse next) {
            return new Context(request, Objects.requireNonNull(next), null);
        }

        @Override
        public ToolHookContext reject(String reason) {
            if (result != null) {
                throw new IllegalStateException("Cannot reject a completed tool call");
            }
            return new Context(request, null, Objects.requireNonNull(reason));
        }
    }
}
