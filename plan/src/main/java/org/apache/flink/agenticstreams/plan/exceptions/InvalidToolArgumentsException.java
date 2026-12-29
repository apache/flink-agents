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
package org.apache.flink.agenticstreams.plan.exceptions;

import org.apache.flink.annotation.Internal;

import javax.annotation.Nullable;

/**
 * Tool arguments that do not match the tool's schema. The message is the application diagnostic.
 */
@Internal
public final class InvalidToolArgumentsException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    @Nullable private final String modelFeedback;

    public InvalidToolArgumentsException(
            String message, @Nullable String modelFeedback, @Nullable Throwable cause) {
        super(message, cause);
        this.modelFeedback = modelFeedback;
    }

    /**
     * Tells the model how to correct the arguments it supplied. It never contains argument values
     * or mentions injected arguments, and is {@code null} when no visible argument is at fault.
     */
    @Nullable
    public String getModelFeedback() {
        return modelFeedback;
    }
}
