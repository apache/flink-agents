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
package org.apache.flink.agenticstreams.runtime.async;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Tests shutdown ordering in the JDK 21 continuation executor. */
@Timeout(15)
class ContinuationActionExecutorShutdownTest {

    @Test
    void rejectsNewWorkBeforeCancellingQueuedSubmissions() throws Exception {
        assumeTrue(ContinuationActionExecutor.isContinuationSupported());
        ContinuationActionExecutor executor = new ContinuationActionExecutor(1);
        ContinuationContext context = new ContinuationContext();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger queuedCalls = new AtomicInteger();
        AtomicReference<Boolean> rejectedDuringCancellation = new AtomicReference<>();

        try {
            // Keep the sole worker occupied even after it receives its shutdown interrupt,
            // so queued work cannot run before the test releases it.
            executor.submitAsync(
                    context,
                    () -> {
                        running.countDown();
                        awaitRelease(release);
                        return 0;
                    });
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();

            CompletableFuture<Integer> queued =
                    executor.submitAsync(context, queuedCalls::incrementAndGet);
            queued.whenComplete(
                    (value, error) -> {
                        CompletableFuture<Integer> duringCancellation =
                                executor.submitAsync(context, queuedCalls::incrementAndGet);
                        // Capture the outcome synchronously, before a later shutdown step
                        // can cancel a submission that was incorrectly accepted here.
                        rejectedDuringCancellation.set(
                                duringCancellation.isCompletedExceptionally());
                    });

            executor.shutdown();
            assertThat(queued.isCancelled()).isTrue();
            assertThat(rejectedDuringCancellation.get()).isTrue();
        } finally {
            release.countDown();
            executor.close();
        }
        assertThat(queuedCalls).hasValue(0);
    }

    private static void awaitRelease(CountDownLatch release) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    release.await();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
