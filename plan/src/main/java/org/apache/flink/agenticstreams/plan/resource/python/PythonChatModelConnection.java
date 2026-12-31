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
package org.apache.flink.agenticstreams.plan.resource.python;

import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.tools.Tool;
import pemja.core.object.PyObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Forwards messages and model-facing tool metadata to a Python connection. */
public class PythonChatModelConnection extends BaseChatModelConnection
        implements PythonResourceWrapper {
    private final PyObject chatModel;
    private final PythonResourceAdapter adapter;
    private boolean closed;

    public PythonChatModelConnection(
            PythonResourceAdapter adapter,
            PyObject chatModel,
            ResourceDescriptor descriptor,
            ResourceContext resourceContext) {
        super(descriptor, resourceContext);
        this.chatModel = chatModel;
        this.adapter = adapter;
    }

    @Override
    public Object getPythonResource() {
        return chatModel;
    }

    @Override
    public PythonResourceAdapter getPythonResourceAdapter() {
        return adapter;
    }

    @Override
    public void setMetricGroup(FlinkAgentsMetricGroup metricGroup) {
        super.setMetricGroup(metricGroup);
        setPythonResourceMetricGroup(metricGroup);
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
        try (PythonObjectScope scope = new PythonObjectScope()) {
            List<Object> pythonMessages = new ArrayList<>();
            for (ChatMessage message : messages) {
                pythonMessages.add(scope.own(adapter.toPythonChatMessage(message)));
            }
            List<Map<String, String>> metadata = new ArrayList<>();
            if (tools != null) {
                for (Tool tool : tools) {
                    metadata.add(PythonTool.toPythonMetadata(tool.getMetadata()));
                }
            }
            Object pythonMessageResponse =
                    scope.own(
                            adapter.invoke(
                                    "python_java_utils.chat_with_java_tools",
                                    chatModel,
                                    pythonMessages,
                                    metadata,
                                    modelParams));
            return adapter.fromPythonChatResult(pythonMessageResponse);
        }
    }

    @Override
    public void close() throws Exception {
        if (closed || chatModel == null) {
            return;
        }
        closed = true;
        chatModel.close();
    }
}
