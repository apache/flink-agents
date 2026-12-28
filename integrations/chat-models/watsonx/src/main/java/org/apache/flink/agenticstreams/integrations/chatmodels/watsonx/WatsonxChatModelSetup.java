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
package org.apache.flink.agenticstreams.integrations.chatmodels.watsonx;

import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import java.util.Map;

/** Chat model setup for IBM watsonx.ai. */
public class WatsonxChatModelSetup extends BaseChatModelSetup {

    public static final String DEFAULT_MODEL = "ibm/granite-4-h-small";

    public WatsonxChatModelSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(
                descriptor,
                resourceContext,
                WatsonxSetupConfiguration.fromArguments(
                        descriptor.getInitialArguments() == null
                                ? Map.of()
                                : configurationArguments(descriptor)));
    }

    private WatsonxChatModelSetup(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            WatsonxSetupConfiguration configuration) {
        super(descriptor, resourceContext, configuration);
        this.model = configuration.get(WatsonxSetupConfiguration.MODEL);
    }
}
