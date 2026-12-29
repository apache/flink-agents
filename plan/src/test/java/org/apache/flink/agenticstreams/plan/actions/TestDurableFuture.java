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

import org.apache.flink.agenticstreams.api.context.DurableFuture;

import java.util.concurrent.Callable;

/** Minimal cold durable future used by plan-level runner context fakes. */
final class TestDurableFuture<T> implements DurableFuture<T> {
    private final String id;
    private final Callable<T> callable;
    private boolean done;
    private T value;
    private Exception error;

    TestDurableFuture(String id, Callable<T> callable) {
        this.id = id;
        this.callable = callable;
    }

    String getId() {
        return id;
    }

    @Override
    public T await() throws Exception {
        if (!done) {
            try {
                value = callable.call();
            } catch (Exception e) {
                error = e;
            }
            done = true;
        }
        if (error != null) {
            throw error;
        }
        return value;
    }
}
