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

package org.apache.flink.agenticstreams.plan.actions;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ContextRetrievalRequestEvent;
import org.apache.flink.agenticstreams.api.event.ContextRetrievalResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQueryResult;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.resource.python.PythonVectorStore;

import java.util.List;

import static org.apache.flink.agenticstreams.plan.actions.Utils.supportAsync;

/** Built-in action for processing context retrieval requests. */
public class ContextRetrievalAction {

    public static Action getContextRetrievalAction() throws Exception {
        return new Action(
                "context_retrieval_action",
                new JavaFunction(
                        ContextRetrievalAction.class,
                        "processContextRetrievalRequest",
                        new Class[] {Event.class, RunnerContext.class}),
                List.of(ContextRetrievalRequestEvent.EVENT_TYPE));
    }

    public static void processContextRetrievalRequest(Event event, RunnerContext ctx)
            throws Exception {
        if (ContextRetrievalRequestEvent.EVENT_TYPE.equals(event.getType())) {
            boolean ragAsync = ctx.getConfig().get(AgentExecutionOptions.RAG_ASYNC);

            // The type check above guarantees the concrete subclass: built-in events are restored
            // at the JSON boundary before reaching an action.
            final ContextRetrievalRequestEvent contextRetrievalRequestEvent =
                    (ContextRetrievalRequestEvent) event;

            final BaseVectorStore vectorStore =
                    (BaseVectorStore)
                            ctx.getResource(
                                    contextRetrievalRequestEvent.getVectorStore(),
                                    ResourceType.VECTOR_STORE);

            if ((vectorStore instanceof PythonVectorStore) && !supportAsync()) {
                ragAsync = false;
            }

            final VectorStoreQuery vectorStoreQuery =
                    new VectorStoreQuery(
                            contextRetrievalRequestEvent.getQuery(),
                            contextRetrievalRequestEvent.getMaxResults());

            DurableCallable<VectorStoreQueryResult> callable =
                    new DurableCallable<VectorStoreQueryResult>() {
                        @Override
                        public String getId() {
                            return "rag-async";
                        }

                        @Override
                        public Class<VectorStoreQueryResult> getResultClass() {
                            return VectorStoreQueryResult.class;
                        }

                        @Override
                        public VectorStoreQueryResult call() throws Exception {
                            return vectorStore.query(vectorStoreQuery);
                        }
                    };
            final VectorStoreQueryResult result =
                    ragAsync
                            ? ctx.durableExecuteAsync(callable).await()
                            : ctx.durableExecute(callable);

            ctx.sendEvent(
                    new ContextRetrievalResponseEvent(
                                    contextRetrievalRequestEvent.getId(),
                                    contextRetrievalRequestEvent.getQuery(),
                                    result.getDocuments())
                            .withUserContext(contextRetrievalRequestEvent.getUserContext()));
        }
    }
}
