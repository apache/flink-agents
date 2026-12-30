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

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests worker submission, cancellation and shutdown independently of batch scheduling. */
@Timeout(15)
class AsyncBatchExecutorTest {
    @Test
    void cancellationInterruptsRunningWorkAndPreventsQueuedWork() throws Exception {
        AsyncBatchExecutor executor = new AsyncBatchExecutor(1, () -> {});
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicInteger unwantedCalls = new AtomicInteger();
        try {
            CompletableFuture<Integer> running =
                    executor.submit(
                            () -> {
                                started.countDown();
                                try {
                                    new CountDownLatch(1).await();
                                    return 0;
                                } catch (InterruptedException e) {
                                    interrupted.countDown();
                                    throw e;
                                }
                            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Integer> queued = executor.submit(unwantedCalls::incrementAndGet);
            queued.cancel(true);
            running.cancel(true);
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
            executor.submit(() -> "sentinel").get(5, TimeUnit.SECONDS);
            assertThat(unwantedCalls).hasValue(0);
        } finally {
            executor.close();
        }
    }

    @Test
    void closeCancelsSubmissionsAndWaitsForManagedThreadCleanup() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch runningInterrupted = new CountDownLatch(1);
        AtomicInteger queuedCalls = new AtomicInteger();
        CountDownLatch cleanupStarted = new CountDownLatch(1);
        CountDownLatch releaseCleanup = new CountDownLatch(1);
        AtomicInteger cleanups = new AtomicInteger();
        AsyncBatchExecutor executor =
                new AsyncBatchExecutor(
                        1,
                        () -> {
                            assertThat(AsyncExecutorThreadFactory.isAsyncExecutorThread()).isTrue();
                            cleanupStarted.countDown();
                            boolean interrupted = false;
                            while (true) {
                                try {
                                    releaseCleanup.await();
                                    break;
                                } catch (InterruptedException e) {
                                    interrupted = true;
                                }
                            }
                            cleanups.incrementAndGet();
                            if (interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        });
        ExecutorService drivers = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<String> running =
                    executor.submit(
                            () -> {
                                started.countDown();
                                try {
                                    new CountDownLatch(1).await();
                                    return "first";
                                } catch (InterruptedException e) {
                                    runningInterrupted.countDown();
                                    throw e;
                                }
                            });
            CompletableFuture<Integer> queued = executor.submit(queuedCalls::incrementAndGet);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> closing = drivers.submit(executor::close);
            assertThat(cleanupStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runningInterrupted.getCount()).isZero();
            // shutdownNow may interrupt the callable before its result is explicitly cancelled.
            assertThat(running.isCompletedExceptionally()).isTrue();
            assertThat(closing.isDone()).isFalse();
            releaseCleanup.countDown();
            closing.get(5, TimeUnit.SECONDS);
            assertThat(queued.isCancelled()).isTrue();
            assertThat(queuedCalls).hasValue(0);
            assertThat(cleanups.get()).isEqualTo(1);
        } finally {
            releaseCleanup.countDown();
            drivers.shutdownNow();
            executor.close();
        }
    }

    @Test
    void shutdownDuringDispatchCancelsTheQueuedSubmission() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Set<CompletableFuture<?>> submissions = ConcurrentHashMap.newKeySet();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger queuedCalls = new AtomicInteger();
        try {
            pool.submit(
                    () -> {
                        started.countDown();
                        release.await();
                        return null;
                    });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            CompletableFuture<Integer> result =
                    AsyncBatchExecutor.submit(
                            command -> {
                                pool.execute(command);
                                // Stop the pool after enqueueing, but before dispatch returns.
                                // The occupied worker makes this interleaving deterministic.
                                assertThat(pool.shutdownNow()).containsExactly(command);
                                submissions.forEach(future -> future.cancel(true));
                            },
                            queuedCalls::incrementAndGet,
                            submissions);
            assertThat(result.isCancelled()).isTrue();
            assertThat(submissions).isEmpty();
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(queuedCalls).hasValue(0);
    }

    @Test
    void rejectedDispatchDoesNotLeakRegisteredSubmission() {
        Set<CompletableFuture<?>> submissions = ConcurrentHashMap.newKeySet();
        RejectedExecutionException rejection = new RejectedExecutionException("pool stopped");
        CompletableFuture<Integer> result =
                AsyncBatchExecutor.submit(
                        command -> {
                            throw rejection;
                        },
                        () -> 1,
                        submissions);
        assertThatThrownBy(result::join).hasCause(rejection);
        assertThat(submissions).isEmpty();
    }

    @Test
    void submissionPreservesFailuresAndWorkerRemainsUsable() throws Exception {
        AsyncBatchExecutor executor = new AsyncBatchExecutor(1, () -> {});
        try {
            AssertionError fatal = new AssertionError("fatal");
            CompletableFuture<String> failed =
                    executor.submit(
                            () -> {
                                throw fatal;
                            });
            assertThatThrownBy(() -> failed.get(5, TimeUnit.SECONDS)).hasCause(fatal);
            assertThat(
                            executor.submit(AsyncExecutorThreadFactory::isAsyncExecutorThread)
                                    .get(5, TimeUnit.SECONDS))
                    .isTrue();
        } finally {
            executor.close();
        }
    }
}
