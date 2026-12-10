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

package org.apache.flink.agents.integrations.chatmodels.deploymentrouting;

import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TokenUsage;
import org.apache.flink.agents.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link DeploymentRoutingChatModelConnection}. */
class DeploymentRoutingChatModelConnectionTest {

    private static final List<ChatMessage> MESSAGES =
            List.of(new ChatMessage(MessageRole.USER, "hi"));

    /** The connections of the agent, created and cached the way the runtime does it. */
    private final Map<String, Supplier<Resource>> declared = new HashMap<>();

    private final Map<String, Resource> cached = new HashMap<>();
    private final ResourceContext context =
            new ResourceContext() {
                @Override
                public Resource getResource(String name, ResourceType type) throws Exception {
                    return resolve(name, type);
                }

                @Override
                public Tool getSubagentTool(String subagentName) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public String generateAvailableSkillsPrompt(List<String> skillNames) {
                    return "";
                }

                @Override
                public List<String> getSkillDirs(List<String> skillNames) {
                    return List.of();
                }
            };

    /** Member names in the order they were called. */
    private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

    private final AtomicLong clock = new AtomicLong();

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    // ------------------------------------------------------------------ one call

    @Test
    void priorityCallsOnlyTheFirstMemberWhileItAnswers() throws Exception {
        member("a");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        ChatResult result = routing.chat(MESSAGES, List.of(), new HashMap<>());

        assertThat(result.getText()).isEqualTo("from a");
        assertThat(takeCalls()).containsExactly("a");
        assertThat(routingMetadata(result))
                .containsEntry("member", "a")
                .containsEntry("failed_members", List.of());
    }

    @Test
    void failsOverInsideOneCallAndCallsEachMemberOnce() throws Exception {
        member("a").failure = new IllegalStateException("HTTP 429");
        member("b").failure = new IllegalStateException("HTTP 503");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c")));

        ChatResult result = routing.chat(MESSAGES, List.of(), new HashMap<>());

        assertThat(result.getText()).isEqualTo("from c");
        assertThat(takeCalls()).containsExactly("a", "b", "c");
        assertThat(routingMetadata(result))
                .containsEntry("member", "c")
                .containsEntry("failed_members", List.of("a", "b"));
    }

    @Test
    void resultKeepsTheFieldsAndTheMetadataOfTheMember() throws Exception {
        member("a");
        DeploymentRoutingChatModelConnection routing = routing(Map.of("members", List.of("a")));

        ChatResult result = routing.chat(MESSAGES, List.of(), new HashMap<>());

        assertThat(result.getModel()).isEqualTo("model-of-a");
        assertThat(result.getResponseId()).isEqualTo("response-of-a");
        assertThat(result.getFinishReason()).isEqualTo("stop");
        assertThat(result.getUsage()).isEqualTo(new TokenUsage(3L, 2L));
        // The member returned an immutable metadata map; its entries are kept next to ours.
        assertThat(result.getMetadata())
                .containsEntry("provider_request_id", "request-of-a")
                .containsKey(DeploymentRoutingChatModelConnection.METADATA_KEY);
    }

    @Test
    void whenEveryMemberFailsTheFirstFailureIsThrownAndNoCooldownStarts() throws Exception {
        IllegalStateException first = new IllegalStateException("a rejected the request");
        IllegalStateException second = new IllegalStateException("b rejected the request");
        member("a").failure = first;
        member("b").failure = second;
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isSameAs(first)
                .satisfies(thrown -> assertThat(thrown.getSuppressed()).containsExactly(second));
        assertThat(takeCalls()).containsExactly("a", "b");

        // Nothing was counted against a: the next call starts with it again.
        member("a").failure = null;
        assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                .isEqualTo("from a");
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    void whenEveryMemberFailsTheStrategyStillChoosesAmongAllMembers() throws Exception {
        // With equal weights the calls start with a, b, a, b. A member in a cooldown is left out
        // of that choice, so a cooldown after a call that every member failed would show here:
        // the call after it would start with a again.
        FakeMember a = member("a");
        FakeMember b = member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b"), "strategy", "weighted"));
        a.failure = new IllegalStateException("a rejected the request");
        b.failure = new IllegalStateException("b rejected the request");
        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isSameAs(a.failure);
        assertThat(takeCalls()).containsExactly("a", "b");

        a.failure = null;
        b.failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");
    }

    // ------------------------------------------------------------------ cooldown

    @Test
    void failedMemberIsTriedLastUntilItsCooldownEnds() throws Exception {
        member("a").failure = new IllegalStateException("down");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a", "b");

        // a recovered, but it stays behind b for the default 30 seconds.
        member("a").failure = null;
        advance(Duration.ofSeconds(29));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");

        advance(Duration.ofSeconds(2));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    @Timeout(60)
    void coolingMemberIsStillCalledWhenTheOthersFailAndAnAnswerEndsItsCooldown() throws Exception {
        FakeMember a = member("a");
        a.failure = new IllegalStateException("down");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        takeCalls();

        // A second later a is cooling and b fails: a is the last resort and answers.
        advance(Duration.ofSeconds(1));
        a.failure = null;
        member("b").failure = new IllegalStateException("down");
        ChatResult result = routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(result.getText()).isEqualTo("from a");
        assertThat(takeCalls()).containsExactly("b", "a");

        // The answer ended the cooldown of a. So when the time of the cooldown has passed, a is
        // not a member that has yet to answer: a second call starts with a while one is running.
        advance(Duration.ofSeconds(31));
        member("b").failure = null;
        CountDownLatch release = new CountDownLatch(1);
        a.entered = new CountDownLatch(1);
        a.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> running =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();

            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from a");

            release.countDown();
            assertThat(running.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void coolingMembersAreTriedInTheOrderTheirCooldownsEnd() throws Exception {
        member("a");
        member("b");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c"), "strategy", "round_robin"));

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
        member("b").failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>()); // b cools until second 30
        assertThat(takeCalls()).containsExactly("b", "c");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("c");

        advance(Duration.ofSeconds(10));
        member("a").failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>()); // a cools until second 40
        assertThat(takeCalls()).containsExactly("a", "c");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("c");

        // The rotation is at a again. c is the only member outside a cooldown, and the cooldown
        // of b ends before the one of a, although a is declared first.
        member("c").failure = new IllegalStateException("down");
        member("a").failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("c", "b", "a");
    }

    @Test
    void whenEveryMemberFailsTheFailureOfAMemberOutsideACooldownIsThrown() throws Exception {
        IllegalStateException down = new IllegalStateException("a is down");
        IllegalStateException rejected = new IllegalStateException("b rejected the request");
        member("a").failure = down;
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        takeCalls();

        // a is cooling, so b is tried first. Its failure says more than the one of a.
        member("b").failure = rejected;
        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isSameAs(rejected)
                .satisfies(thrown -> assertThat(thrown.getSuppressed()).containsExactly(down));
        assertThat(takeCalls()).containsExactly("b", "a");
    }

    @Test
    void cooldownStartsWhenTheOtherMemberAnswersHoweverLongThatTakes() throws Exception {
        member("a").failure = new IllegalStateException("down");
        // The answer of b comes 40 seconds after a failed, which is longer than the cooldown.
        member("b").takes = Duration.ofSeconds(40);
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a", "b");
        member("b").takes = null;

        // The cooldown of a runs from that answer, so the next calls go to b first.
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(29));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b", "b");

        // 31 seconds after the answer a is back in its place.
        advance(Duration.ofSeconds(2));
        member("a").failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    @Timeout(60)
    void failureFromBeforeTheCooldownDoesNotStartItAgain() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        a.failure = new IllegalStateException("down");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        // Two calls fail on a, at second 0 and at second 1. Both answers from b are slow.
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            b.entered = new CountDownLatch(1);
            b.gateForNextCall = releaseFirst;
            Future<ChatResult> first =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();

            advance(Duration.ofSeconds(1));
            b.entered = new CountDownLatch(1);
            b.gateForNextCall = releaseSecond;
            Future<ChatResult> second =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // The first answer arrives at second 20: a cools until second 50.
            advance(Duration.ofSeconds(19));
            releaseFirst.countDown();
            first.get(10, TimeUnit.SECONDS);

            // The second answer arrives at second 40. Its failure is from before the cooldown.
            advance(Duration.ofSeconds(20));
            releaseSecond.countDown();
            second.get(10, TimeUnit.SECONDS);
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            pool.shutdownNow();
        }
        takeCalls();

        // Second 49: a is still tried last. Second 51: the cooldown is over.
        advance(Duration.ofSeconds(9));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");
        advance(Duration.ofSeconds(2));
        a.failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    @Timeout(60)
    void memberThatAnotherCallStartedWithComesAfterTheMembersInACooldown() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        FakeMember c = member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c")));
        a.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>()); // a cools until second 30
        advance(Duration.ofSeconds(20));
        b.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>()); // b cools until second 50
        assertThat(takeCalls()).containsExactly("a", "b", "b", "c");
        b.failure = null;

        // Second 31: the cooldown of a is over. A call starts with a, and a hangs.
        advance(Duration.ofSeconds(11));
        a.failure = null;
        CountDownLatch release = new CountDownLatch(1);
        a.entered = new CountDownLatch(1);
        a.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> hanging =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();
            takeCalls();

            // c fails for another call. b is in its cooldown and is tried before a.
            c.failure = new IllegalStateException("down");
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from b");
            assertThat(takeCalls()).containsExactly("c", "b");

            release.countDown();
            assertThat(hanging.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void afterACooldownOneCallTriesTheMemberAgainAndTheOthersKeepItLast() throws Exception {
        FakeMember a = member("a");
        member("b");
        a.failure = new IllegalStateException("down");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(31));
        takeCalls();

        // a hangs now. The first call after the cooldown waits on it.
        a.failure = null;
        a.entered = new CountDownLatch(1);
        a.gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ChatResult> waiting =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // The other calls go to b and do not wait on a.
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from b");
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from b");
            assertThat(takeCalls()).containsExactly("a", "b", "b");

            // a answers at last, which ends its cooldown.
            a.gate.countDown();
            assertThat(waiting.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");

            // From now on a takes every call again, also two at the same time.
            a.entered = new CountDownLatch(2);
            a.gate = new CountDownLatch(1);
            Future<ChatResult> one =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            Future<ChatResult> two =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();
            a.gate.countDown();
            assertThat(one.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
            assertThat(two.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
        } finally {
            a.gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void callThatStartsElsewhereDoesNotKeepAMemberOutOfTheRotationAfterItsCooldown()
            throws Exception {
        member("a");
        FakeMember b = member("b");
        member("c").failure = new IllegalStateException("down");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c"), "strategy", "round_robin"));
        for (int i = 0; i < 3; i++) {
            routing.chat(MESSAGES, List.of(), new HashMap<>());
        }
        assertThat(takeCalls()).containsExactly("a", "b", "c", "a");

        // The cooldown of c has ended and c answers again. One turn of the rotation passes.
        advance(Duration.ofSeconds(31));
        member("c").failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");

        // A call that starts at b is still running when the next call starts at c.
        b.entered = new CountDownLatch(1);
        b.gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> running =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();

            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from c");

            b.gate.countDown();
            assertThat(running.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from b");
        } finally {
            b.gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void memberThatFailsAgainAfterItsCooldownStartsANewCooldown() throws Exception {
        member("a").failure = new IllegalStateException("down");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a", "b");

        advance(Duration.ofSeconds(31));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a", "b");

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");
    }

    @Test
    void memberThatWasNotReachedAfterItsCooldownIsTriedByTheNextCall() throws Exception {
        member("a").failure = new IllegalStateException("down");
        member("b").failure = new IllegalStateException("down");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c")));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a", "b", "c");

        // Both cooldowns ended. a answers, so this call does not reach b.
        advance(Duration.ofSeconds(31));
        member("a").failure = null;
        member("b").failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");

        // b is still in its usual place, before c, for the next call that needs it.
        member("a").failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a", "b");
    }

    @Test
    void memberIsTriedAgainByTheNextCallAfterACallThatFailedOrWasCancelled() throws Exception {
        member("a").failure = new IllegalStateException("down");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(31));
        takeCalls();

        // Every member fails: nothing is learned about a.
        member("b").failure = new IllegalStateException("down");
        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(takeCalls()).containsExactly("a", "b");

        // The call is cancelled while it tries a.
        member("a").failure = new RuntimeException(new InterruptedException("stop"));
        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isInstanceOf(RuntimeException.class);
        assertThat(takeCalls()).containsExactly("a");

        member("a").failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    @Timeout(60)
    void olderFailureThatIsRecordedLaterDoesNotShortenTheCooldown() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        a.failure = new IllegalStateException("down");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        // A call fails on a at second 0, and its answer from b is slow.
        CountDownLatch release = new CountDownLatch(1);
        b.entered = new CountDownLatch(1);
        b.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> slow =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // Another call fails on a at second 20 and is answered at once: a cools until
            // second 50.
            advance(Duration.ofSeconds(20));
            routing.chat(MESSAGES, List.of(), new HashMap<>());

            // The slow answer arrives at second 35. The failure of its call is the older one.
            advance(Duration.ofSeconds(15));
            release.countDown();
            slow.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        takeCalls();

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");
    }

    @Test
    @Timeout(60)
    void failureThatIsOlderThanAnAnswerOfTheMemberStartsNoCooldown() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        a.failure = new IllegalStateException("down");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        // A call fails on a at second 0, and its answer from b is slow.
        CountDownLatch release = new CountDownLatch(1);
        b.entered = new CountDownLatch(1);
        b.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> slow =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // a answers a call that starts at second 5.
            a.failure = null;
            advance(Duration.ofSeconds(5));
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from a");

            // The slow answer arrives at second 10 with the failure from second 0.
            advance(Duration.ofSeconds(5));
            release.countDown();
            slow.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        takeCalls();

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    @Timeout(60)
    void answerOfACallThatStartedBeforeTheFailureDoesNotEndTheCooldown() throws Exception {
        FakeMember a = member("a");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        // A call starts on a at second 0, and the answer of a is slow.
        CountDownLatch release = new CountDownLatch(1);
        a.entered = new CountDownLatch(1);
        a.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> slow =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // a fails for a call at second 10, which b answers: a cools until second 40.
            advance(Duration.ofSeconds(10));
            a.failure = new IllegalStateException("down");
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from b");

            // The slow answer of a arrives at second 15. Its call is older than the failure.
            advance(Duration.ofSeconds(5));
            release.countDown();
            assertThat(slow.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        takeCalls();

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");
    }

    @Test
    @Timeout(60)
    void failureOfACallThatStartedBeforeTheNewestAnswerStartsNoCooldown() throws Exception {
        FakeMember a = member("a");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        // A call starts on a at second 5 and hangs. It fails when it is let go.
        advance(Duration.ofSeconds(5));
        CountDownLatch release = new CountDownLatch(1);
        a.failure = new IllegalStateException("timed out");
        a.entered = new CountDownLatch(1);
        a.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> hung =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // a has recovered and answers a call that starts at second 64.
            advance(Duration.ofSeconds(59));
            a.failure = null;
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from a");

            // The old call fails at second 65, and b answers it.
            advance(Duration.ofSeconds(1));
            release.countDown();
            assertThat(hung.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from b");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        takeCalls();

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    @Timeout(60)
    void answerDoesNotEndTheCooldownWhenALaterFailureIsReportedAfterTheCooldownStarted()
            throws Exception {
        slowAnswerMeetsTwoFailuresThatAreReportedLate(false);
    }

    @Test
    @Timeout(60)
    void answerDoesNotEndTheCooldownWhenAnEarlierFailureIsReportedAfterTheCooldownStarted()
            throws Exception {
        slowAnswerMeetsTwoFailuresThatAreReportedLate(true);
    }

    /**
     * a fails for calls at second 10 and at second 15, and b answers both calls late, in either
     * order. A call that started on a at second 12 is answered at second 30. It is older than the
     * failure of second 15, so the cooldown of a goes on.
     */
    private void slowAnswerMeetsTwoFailuresThatAreReportedLate(boolean laterFailureReportedFirst)
            throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        CountDownLatch firstFallback = new CountDownLatch(1);
        CountDownLatch secondFallback = new CountDownLatch(1);
        CountDownLatch slowAnswer = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            // Second 10: a fails for a call, and the answer of b to that call is slow.
            advance(Duration.ofSeconds(10));
            a.failure = new IllegalStateException("down");
            b.entered = new CountDownLatch(1);
            b.gateForNextCall = firstFallback;
            Future<ChatResult> first =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // Second 12: a call starts on a, and the answer of a is slow.
            advance(Duration.ofSeconds(2));
            a.failure = null;
            a.entered = new CountDownLatch(1);
            a.gateForNextCall = slowAnswer;
            Future<ChatResult> slow =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // Second 15: a fails for another call, and the answer of b is slow again.
            advance(Duration.ofSeconds(3));
            a.failure = new IllegalStateException("down");
            b.entered = new CountDownLatch(1);
            b.gateForNextCall = secondFallback;
            Future<ChatResult> second =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // Second 20: one answer of b starts the cooldown of a. Second 25: the other answer
            // reports a failure that this cooldown counts already.
            advance(Duration.ofSeconds(5));
            (laterFailureReportedFirst ? secondFallback : firstFallback).countDown();
            assertThat(
                            (laterFailureReportedFirst ? second : first)
                                    .get(10, TimeUnit.SECONDS)
                                    .getText())
                    .isEqualTo("from b");
            advance(Duration.ofSeconds(5));
            (laterFailureReportedFirst ? firstFallback : secondFallback).countDown();
            assertThat(
                            (laterFailureReportedFirst ? first : second)
                                    .get(10, TimeUnit.SECONDS)
                                    .getText())
                    .isEqualTo("from b");

            // Second 30: the slow answer of a arrives.
            advance(Duration.ofSeconds(5));
            slowAnswer.countDown();
            assertThat(slow.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
        } finally {
            firstFallback.countDown();
            secondFallback.countDown();
            slowAnswer.countDown();
            pool.shutdownNow();
        }
        takeCalls();

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");
    }

    @Test
    @Timeout(60)
    void memberThatFailedTheCallThatTriedItAgainStaysLastUntilThatCallIsOver() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        // a fails and b answers: a is tried last until second 30.
        a.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(31));

        // A call tries a again after the cooldown. a fails at once, and the answer of b is slow.
        CountDownLatch release = new CountDownLatch(1);
        b.entered = new CountDownLatch(1);
        b.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> waiting =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();
            takeCalls();

            // a has just failed that call, so the next call does not start with a.
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from b");
            assertThat(takeCalls()).containsExactly("b");

            release.countDown();
            assertThat(waiting.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from b");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        takeCalls();

        // The answer of b has started the cooldown of a again.
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");
    }

    @Test
    @Timeout(60)
    void turnOfAnEarlierCallDoesNotKeepAMemberLastAfterItsNextCooldown() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        // a fails and b answers: a is tried last until second 30.
        a.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(31));

        // Second 31: a call tries a again, a fails, and the answer of b to that call is very slow.
        CountDownLatch release = new CountDownLatch(1);
        b.entered = new CountDownLatch(1);
        b.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> waiting =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // Second 32: a answers a call that b fails, so a is back.
            advance(Duration.ofSeconds(1));
            a.failure = null;
            b.failure = new IllegalStateException("down");
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from a");

            // Second 33: a fails a call that b answers. A new cooldown of a runs until second 63.
            advance(Duration.ofSeconds(1));
            a.failure = new IllegalStateException("down");
            b.failure = null;
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from b");
            advance(Duration.ofSeconds(31));
            takeCalls();

            // The call of second 31 is still waiting. Its turn with a belongs to the cooldown
            // before, so it does not keep a in last place.
            a.failure = null;
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from a");
            assertThat(takeCalls()).containsExactly("a");

            release.countDown();
            assertThat(waiting.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from b");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void memberReachedByFailoverAfterItsCooldownIsTriedByOneCallAtATime() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c")));

        // a and b fail and c answers: both are tried last until second 30.
        a.failure = new IllegalStateException("down");
        b.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(31));

        // After the cooldowns a still fails at once, and b hangs.
        CountDownLatch release = new CountDownLatch(1);
        b.entered = new CountDownLatch(1);
        b.gate = release;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ChatResult> hanging =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();
            takeCalls();

            // One call is on b. The next call does not wait for b as well: c answers it.
            Future<ChatResult> next =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(next.get(5, TimeUnit.SECONDS).getText()).isEqualTo("from c");
            assertThat(takeCalls()).containsExactly("c");

            release.countDown();
            assertThat(hanging.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from c");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void memberThatAnotherCallIsTryingIsMovedBehindTheOthersWhenACallReachesIt() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c")));

        // a and b fail and c answers: both are tried last until second 30.
        a.failure = new IllegalStateException("down");
        b.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(31));

        // The first call starts with a, and a is slow to fail. b hangs.
        CountDownLatch releaseA = new CountDownLatch(1);
        a.entered = new CountDownLatch(1);
        a.gateForNextCall = releaseA;
        CountDownLatch releaseB = new CountDownLatch(1);
        b.entered = new CountDownLatch(1);
        b.gate = releaseB;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ChatResult> first =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();

            // The second call tries a last, starts with b and hangs there.
            Future<ChatResult> second =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();
            takeCalls();

            // a fails the first call. b is next in its order, but the second call is trying b,
            // so the first call goes to c before b.
            releaseA.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).getText()).isEqualTo("from c");
            assertThat(takeCalls()).containsExactly("c");

            releaseB.countDown();
            assertThat(second.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from c");
        } finally {
            releaseA.countDown();
            releaseB.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void memberThatAnotherCallIsTryingIsStillCalledWhenNothingElseIsLeft() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        FakeMember c = member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c")));

        // a and b fail and c answers: both are tried last until second 30.
        a.failure = new IllegalStateException("down");
        b.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(31));
        a.failure = null;
        b.failure = null;

        // One call is trying a again and another one b, and both answers are slow.
        CountDownLatch release = new CountDownLatch(1);
        a.entered = new CountDownLatch(1);
        a.gateForNextCall = release;
        b.entered = new CountDownLatch(1);
        b.gateForNextCall = release;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ChatResult> onA =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();
            Future<ChatResult> onB =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(b.entered.await(10, TimeUnit.SECONDS)).isTrue();
            takeCalls();

            // c fails a third call. a and b are all that is left, so it calls a although another
            // call is trying a.
            c.failure = new IllegalStateException("down");
            assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                    .isEqualTo("from a");
            assertThat(takeCalls()).containsExactly("c", "a");

            release.countDown();
            assertThat(onA.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
            assertThat(onB.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from b");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void callOnAMemberDuringItsCooldownKeepsTheTurnWhenTheCooldownEnds() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        // a fails and b answers: a is tried last until second 30.
        a.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());

        // Second 10: b fails a call, which gets to a during the cooldown of a and waits there.
        advance(Duration.ofSeconds(10));
        CountDownLatch release = new CountDownLatch(1);
        a.failure = null;
        a.entered = new CountDownLatch(1);
        a.gateForNextCall = release;
        b.failure = new IllegalStateException("down");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> waiting =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();
            b.failure = null;
            advance(Duration.ofSeconds(21));
            takeCalls();

            // Second 31: the cooldown of a is over, and that call is still on a. No other call
            // starts with a.
            routing.chat(MESSAGES, List.of(), new HashMap<>());
            assertThat(takeCalls()).containsExactly("b");

            release.countDown();
            assertThat(waiting.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void roundRobinSpreadsTheCallsOverTheOthersWhileACallHasTheTurnWithAMember() throws Exception {
        FakeMember a = member("a");
        member("b");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c"), "strategy", "round_robin"));

        // a fails and b answers: a is tried last until second 30. Two more calls start with b
        // and with c, so that the call after them starts with a.
        a.failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        advance(Duration.ofSeconds(31));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        routing.chat(MESSAGES, List.of(), new HashMap<>());

        // A call takes the turn with a, and a is slow.
        CountDownLatch release = new CountDownLatch(1);
        a.failure = null;
        a.entered = new CountDownLatch(1);
        a.gateForNextCall = release;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ChatResult> waiting =
                    pool.submit(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()));
            assertThat(a.entered.await(10, TimeUnit.SECONDS)).isTrue();
            takeCalls();

            for (int i = 0; i < 4; i++) {
                routing.chat(MESSAGES, List.of(), new HashMap<>());
            }
            assertThat(takeCalls()).containsExactly("b", "c", "b", "c");

            release.countDown();
            assertThat(waiting.get(10, TimeUnit.SECONDS).getText()).isEqualTo("from a");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void zeroCooldownKeepsTheStrategyOrder() throws Exception {
        member("a").failure = new IllegalStateException("down");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b"), "cooldown", Duration.ZERO));

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        routing.chat(MESSAGES, List.of(), new HashMap<>());

        assertThat(takeCalls()).containsExactly("a", "b", "a", "b");
    }

    @Test
    void cooldownAcceptsTheDurationFormsOfTheDescriptor() throws Exception {
        for (Object cooldown : List.of(Duration.ofSeconds(45), "45s", 45000, "PT45S")) {
            declared.clear();
            cached.clear();
            member("a").failure = new IllegalStateException("down");
            member("b");
            DeploymentRoutingChatModelConnection routing =
                    routing(Map.of("members", List.of("a", "b"), "cooldown", cooldown));
            routing.chat(MESSAGES, List.of(), new HashMap<>());
            takeCalls();

            advance(Duration.ofSeconds(44));
            routing.chat(MESSAGES, List.of(), new HashMap<>());
            assertThat(takeCalls()).as("cooldown %s", cooldown).containsExactly("b");

            advance(Duration.ofSeconds(2));
            routing.chat(MESSAGES, List.of(), new HashMap<>());
            assertThat(takeCalls()).as("cooldown %s", cooldown).containsExactly("a", "b");
        }
    }

    // ------------------------------------------------------------------ strategies

    @Test
    void roundRobinStartsEachCallAtTheNextMember() throws Exception {
        member("a");
        member("b");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c"), "strategy", "round_robin"));

        for (int i = 0; i < 4; i++) {
            routing.chat(MESSAGES, List.of(), new HashMap<>());
        }

        assertThat(takeCalls()).containsExactly("a", "b", "c", "a");
    }

    @Test
    void roundRobinFailsOverInRotationOrderAndSkipsACoolingMember() throws Exception {
        member("a");
        member("b");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c"), "strategy", "ROUND_ROBIN"));

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");

        member("b").failure = new IllegalStateException("down");
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b", "c");

        // b is cooling: the rotation goes on over c and a.
        for (int i = 0; i < 4; i++) {
            routing.chat(MESSAGES, List.of(), new HashMap<>());
        }
        assertThat(takeCalls()).containsExactly("c", "a", "c", "a");
    }

    @Test
    void weightedSpreadsCallsInProportionToTheWeights() throws Exception {
        member("a");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(
                        Map.of(
                                "members", List.of("a", "b"),
                                "strategy", "weighted",
                                "weights", Map.of("a", 3, "b", 1)));

        for (int i = 0; i < 8; i++) {
            routing.chat(MESSAGES, List.of(), new HashMap<>());
        }

        assertThat(takeCalls()).containsExactly("a", "a", "b", "a", "a", "a", "b", "a");
    }

    @Test
    void weightedGivesAMemberWithoutAnEntryWeightOne() throws Exception {
        member("a");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(
                        Map.of(
                                "members", List.of("a", "b"),
                                "strategy", "weighted",
                                "weights", Map.of("a", 2L)));

        for (int i = 0; i < 6; i++) {
            routing.chat(MESSAGES, List.of(), new HashMap<>());
        }

        assertThat(takeCalls()).containsExactly("a", "b", "a", "a", "b", "a");
    }

    @Test
    void weightedFailsOverFromTheHighestWeightDownAndLeavesOutACoolingMember() throws Exception {
        member("a");
        member("b").failure = new IllegalStateException("down");
        member("c").failure = new IllegalStateException("down");
        DeploymentRoutingChatModelConnection routing =
                routing(
                        Map.of(
                                "members", List.of("a", "b", "c"),
                                "strategy", "weighted",
                                "weights", Map.of("a", 1, "b", 5, "c", 2)));

        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b", "c", "a");

        // b and c are cooling: every call goes to a.
        member("b").failure = null;
        member("c").failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a", "a");

        // After the cooldowns the calls are spread by weight again.
        advance(Duration.ofSeconds(31));
        for (int i = 0; i < 8; i++) {
            routing.chat(MESSAGES, List.of(), new HashMap<>());
        }
        List<String> spread = takeCalls();
        assertThat(Collections.frequency(spread, "a")).isEqualTo(1);
        assertThat(Collections.frequency(spread, "b")).isEqualTo(5);
        assertThat(Collections.frequency(spread, "c")).isEqualTo(2);
    }

    // ------------------------------------------------------------------ parameters

    @Test
    void memberModelReplacesTheModelOfTheRequestForThatMemberOnly() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        a.failure = new IllegalStateException("down");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b"), "models", Map.of("b", "gpt-b")));
        Map<String, Object> request = new HashMap<>(Map.of("model", "gpt", "temperature", 0.2));

        routing.chat(MESSAGES, List.of(), request);

        assertThat(a.received).containsExactly(Map.of("model", "gpt", "temperature", 0.2));
        assertThat(b.received).containsExactly(Map.of("model", "gpt-b", "temperature", 0.2));
        assertThat(request).isEqualTo(Map.of("model", "gpt", "temperature", 0.2));
    }

    @Test
    void everyMemberGetsItsOwnCopyOfTheParameters() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        // Like a connection that removes the entries it consumes before it calls the provider.
        a.consumesModel = true;
        a.failure = new IllegalStateException("down");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        Map<String, Object> request = new HashMap<>(Map.of("model", "gpt"));

        routing.chat(MESSAGES, List.of(), request);

        assertThat(b.received).containsExactly(Map.of("model", "gpt"));
        assertThat(request).containsEntry("model", "gpt");
    }

    @Test
    void schemaReachesTheMemberThroughTheSchemaOverload() throws Exception {
        FakeMember a = member("a");
        DeploymentRoutingChatModelConnection routing = routing(Map.of("members", List.of("a")));

        routing.chat(MESSAGES, List.of(), new HashMap<>(), Answer.class);
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        routing.chat(MESSAGES, List.of(), new HashMap<>(), null);

        assertThat(a.schemas).containsExactly(Answer.class, null, null);
    }

    // ------------------------------------------------------------------ structured output

    @Test
    void structuredOutputSupportIsTheWeakestAmongTheMembers() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        a.support = NativeStructuredOutputSupport.NATIVE_RECOMMENDED;
        b.support = NativeStructuredOutputSupport.NATIVE_RECOMMENDED;
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));
        assertThat(routing.supportsNativeStructuredOutput(Answer.class, List.of(), Map.of()))
                .isEqualTo(NativeStructuredOutputSupport.NATIVE_RECOMMENDED);

        b.support = NativeStructuredOutputSupport.FEASIBLE;
        assertThat(routing.supportsNativeStructuredOutput(Answer.class, List.of(), Map.of()))
                .isEqualTo(NativeStructuredOutputSupport.FEASIBLE);

        a.support = NativeStructuredOutputSupport.INFEASIBLE;
        assertThat(routing.supportsNativeStructuredOutput(Answer.class, List.of(), Map.of()))
                .isEqualTo(NativeStructuredOutputSupport.INFEASIBLE);
    }

    @Test
    void memberWithoutAnAnswerAboutStructuredOutputIsNamed() throws Exception {
        member("a").support = NativeStructuredOutputSupport.NATIVE_RECOMMENDED;
        member("b").support = null;
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        assertThatThrownBy(
                        () ->
                                routing.supportsNativeStructuredOutput(
                                        Answer.class, List.of(), Map.of()))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("Member 'b' returned no native structured output support.");
    }

    @Test
    void structuredOutputProbeAsksEachMemberAboutTheRequestItWouldReceive() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        a.support = NativeStructuredOutputSupport.FEASIBLE;
        b.support = NativeStructuredOutputSupport.FEASIBLE;
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b"), "models", Map.of("b", "gpt-b")));
        Map<String, Object> request = Map.of("model", "gpt");

        routing.supportsNativeStructuredOutput(Answer.class, List.of(), request);
        routing.supportsNativeStructuredOutput(Answer.class, null, null);

        assertThat(a.probed).containsExactly(Map.of("model", "gpt"), null);
        assertThat(b.probed).containsExactly(Map.of("model", "gpt-b"), Map.of("model", "gpt-b"));
    }

    @Test
    void setupDecidesNativeStructuredOutputFromTheWeakestMember() throws Exception {
        FakeMember a = member("a");
        FakeMember b = member("b");
        a.support = NativeStructuredOutputSupport.NATIVE_RECOMMENDED;
        b.support = NativeStructuredOutputSupport.NATIVE_RECOMMENDED;
        declared.put("pool", () -> unopened(Map.of("members", List.of("a", "b"))));
        TestSetup setup = new TestSetup("pool", "AUTO", context);
        setup.open();

        assertThat(setup.willApplyNativeStructuredOutput(Answer.class)).isTrue();
        ChatResult result = setup.chat(MESSAGES, Map.of(), Map.of());
        assertThat(result.getText()).isEqualTo("from a");
        assertThat(a.received).containsExactly(Map.of("model", "gpt"));

        b.support = NativeStructuredOutputSupport.INFEASIBLE;
        assertThat(setup.willApplyNativeStructuredOutput(Answer.class)).isFalse();

        TestSetup nativeOnly = new TestSetup("pool", "NATIVE", context);
        nativeOnly.open();
        assertThatThrownBy(() -> nativeOnly.willApplyNativeStructuredOutput(Answer.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DeploymentRoutingChatModelConnection.class.getName());
    }

    // ------------------------------------------------------------------ what is not failed over

    @Test
    void interruptionStopsTheCallWithoutFailoverOrCooldown() throws Exception {
        RuntimeException interrupted = new RuntimeException(new InterruptedException("stop"));
        member("a").failure = interrupted;
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isSameAs(interrupted);
        assertThat(takeCalls()).containsExactly("a");

        member("a").failure = null;
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    void cancellationStopsTheCallWithoutFailover() throws Exception {
        CancellationException cancelled = new CancellationException("cancelled");
        member("a").failure = cancelled;
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isSameAs(cancelled);
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    void failureOnAnInterruptedThreadStopsTheCallWithoutFailover() throws Exception {
        IllegalStateException failure = new IllegalStateException("connection closed");
        FakeMember a = member("a");
        a.failure = failure;
        a.interruptsCaller = true;
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isSameAs(failure);
        assertThat(takeCalls()).containsExactly("a");
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void nullResponseIsAFailureOfTheMember() throws Exception {
        member("a").returnsNull = true;
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        ChatResult result = routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(result.getText()).isEqualTo("from b");
        assertThat(routingMetadata(result)).containsEntry("failed_members", List.of("a"));

        member("b").returnsNull = true;
        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Member 'b' returned a null response.");
    }

    @Test
    void timeoutIsAnOrdinaryFailure() throws Exception {
        member("a").failure = new RuntimeException(new SocketTimeoutException("timeout"));
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                .isEqualTo("from b");
    }

    @Test
    void checkedFailureOfAMemberIsFailedOverLikeAnyOther() throws Exception {
        // A connection written in another JVM language can throw a checked exception from chat().
        member("a").checked = new IOException("connection reset");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        ChatResult result = routing.chat(MESSAGES, List.of(), new HashMap<>());

        assertThat(result.getText()).isEqualTo("from b");
        assertThat(routingMetadata(result).get("failed_members")).isEqualTo(List.of("a"));
        takeCalls();
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("b");
    }

    @Test
    void checkedFailureOfEveryMemberIsThrownAsTheCauseOfARuntimeException() throws Exception {
        IOException reset = new IOException("connection reset");
        member("a").checked = reset;
        DeploymentRoutingChatModelConnection routing = routing(Map.of("members", List.of("a")));

        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isInstanceOf(RuntimeException.class)
                .hasCause(reset);
    }

    @Test
    void interruptionThrownAsACheckedExceptionStopsTheCallAndIsThrownAsItIs() throws Exception {
        InterruptedException interruption = new InterruptedException("stopped");
        member("a").checked = interruption;
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isSameAs(interruption);
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    void errorIsNotFailedOver() throws Exception {
        StackOverflowError error = new StackOverflowError("boom");
        member("a").error = error;
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isSameAs(error);
        assertThat(takeCalls()).containsExactly("a");
    }

    // ------------------------------------------------------------------ members

    @Test
    void unknownMemberIsRejectedWithItsName() {
        member("a");
        DeploymentRoutingChatModelConnection routing =
                unopened(Map.of("members", List.of("a", "missing")));

        assertThatThrownBy(routing::open)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "Cannot use 'missing' as a member of a deployment routing connection:"
                                + " Resource not found: missing of type CHAT_MODEL_CONNECTION");
    }

    @Test
    void memberThatFailsToOpenIsReportedWithItsNameAndCause() {
        IllegalArgumentException cause = new IllegalArgumentException("api_key is missing");
        declared.put(
                "a",
                () -> {
                    throw cause;
                });
        DeploymentRoutingChatModelConnection routing = unopened(Map.of("members", List.of("a")));

        assertThatThrownBy(routing::open)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "Cannot use 'a' as a member of a deployment routing connection:"
                                + " api_key is missing")
                .hasRootCause(cause);

        // A failure without a message is reported by its type.
        declared.put(
                "b",
                () -> {
                    throw new IllegalStateException();
                });
        assertThatThrownBy(unopened(Map.of("members", List.of("b")))::open)
                .hasMessage(
                        "Cannot use 'b' as a member of a deployment routing connection:"
                                + " java.lang.IllegalStateException");

        // The message of a class that cannot be loaded is only its name, so its type is reported
        // too. The runtime throws this exception as it is.
        declared.put(
                "c",
                () -> {
                    throw sneak(new ClassNotFoundException("org.example.MissingConnection"));
                });
        assertThatThrownBy(unopened(Map.of("members", List.of("c")))::open)
                .hasMessage(
                        "Cannot use 'c' as a member of a deployment routing connection:"
                                + " java.lang.ClassNotFoundException: org.example.MissingConnection");
    }

    @Test
    void interruptionWhileAMemberIsCreatedIsThrownAsItIs() {
        // The task is stopping, which says nothing about the member: it is not reported as a
        // member that cannot be used.
        InterruptedException interruption = new InterruptedException("stopped");
        declared.put(
                "a",
                () -> {
                    throw sneak(interruption);
                });
        assertThatThrownBy(unopened(Map.of("members", List.of("a")))::open).isSameAs(interruption);

        // The runtime wraps the failure of a constructor, so the interruption is in the causes.
        RuntimeException wrapped = new RuntimeException(new InterruptedException("stopped"));
        declared.put(
                "b",
                () -> {
                    throw wrapped;
                });
        assertThatThrownBy(unopened(Map.of("members", List.of("b")))::open)
                .isInstanceOf(InvocationTargetException.class)
                .hasCause(wrapped);

        CancellationException cancelled = new CancellationException("cancelled");
        declared.put(
                "c",
                () -> {
                    throw cancelled;
                });
        assertThatThrownBy(unopened(Map.of("members", List.of("c")))::open)
                .isInstanceOf(InvocationTargetException.class)
                .hasCause(cancelled);
    }

    @Test
    void failureWhileAMemberIsCreatedOnAnInterruptedThreadIsThrownAsItIs() {
        IllegalStateException failure = new IllegalStateException("connection closed");
        declared.put(
                "a",
                () -> {
                    Thread.currentThread().interrupt();
                    throw failure;
                });

        assertThatThrownBy(unopened(Map.of("members", List.of("a")))::open)
                .isInstanceOf(InvocationTargetException.class)
                .hasCause(failure);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void memberCanBeResolvedAgainAfterAnInterruption() throws Exception {
        // The name is released when the interruption is passed on, so a later open() of a
        // connection with the same member is not taken for a connection that lists itself.
        declared.put(
                "a",
                () -> {
                    throw sneak(new InterruptedException("stopped"));
                });
        assertThatThrownBy(unopened(Map.of("members", List.of("a")))::open)
                .isInstanceOf(InterruptedException.class);

        member("a");
        DeploymentRoutingChatModelConnection routing = routing(Map.of("members", List.of("a")));
        routing.chat(MESSAGES, List.of(), new HashMap<>());
        assertThat(takeCalls()).containsExactly("a");
    }

    @Test
    void connectionThatListsItselfIsRejectedInsteadOfRecursing() {
        declared.put("pool", () -> unopened(Map.of("members", List.of("pool"))));

        assertThatThrownBy(() -> context.getResource("pool", ResourceType.CHAT_MODEL_CONNECTION))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "Cannot use 'pool' as a member of a deployment routing connection: a"
                                + " deployment routing connection cannot be a member of a"
                                + " deployment routing connection");
    }

    @Test
    void anotherDeploymentRoutingConnectionIsRejectedAsAMember() throws Exception {
        member("a");
        declared.put("inner", () -> unopened(Map.of("members", List.of("a"))));
        String message =
                "Cannot use 'inner' as a member of a deployment routing connection: a deployment"
                        + " routing connection cannot be a member of a deployment routing"
                        + " connection";

        // The inner connection is created for the outer one.
        assertThatThrownBy(unopened(Map.of("members", List.of("a", "inner")))::open)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(message);

        // The inner connection is already in use by a setup.
        context.getResource("inner", ResourceType.CHAT_MODEL_CONNECTION);
        assertThatThrownBy(unopened(Map.of("members", List.of("a", "inner")))::open)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(message);

        // A rejected member leaves nothing behind on the thread.
        routing(Map.of("members", List.of("a"))).chat(MESSAGES, List.of(), new HashMap<>());
    }

    @Test
    void connectionsThatListEachOtherAreRejectedInsteadOfRecursing() {
        declared.put("one", () -> unopened(Map.of("members", List.of("two"))));
        declared.put("two", () -> unopened(Map.of("members", List.of("one"))));

        assertThatThrownBy(() -> context.getResource("one", ResourceType.CHAT_MODEL_CONNECTION))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith(
                        "Cannot use 'two' as a member of a deployment routing connection:")
                .hasMessageEndingWith(
                        "a deployment routing connection cannot be a member of a deployment"
                                + " routing connection");
    }

    @Test
    void memberThatOpensAnotherDeploymentRoutingConnectionIsAccepted() throws Exception {
        member("a");
        declared.put("other", () -> unopened(Map.of("members", List.of("a"))));
        // A connection that uses the other deployment routing connection without being one.
        declared.put(
                "wrapper",
                () -> {
                    FakeMember wrapper = new FakeMember("wrapper");
                    wrapper.opens = "other";
                    return wrapper;
                });

        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("wrapper")));

        assertThat(routing.chat(MESSAGES, List.of(), new HashMap<>()).getText())
                .isEqualTo("from wrapper");
    }

    @Test
    void chatBeforeOpenIsRejected() {
        member("a");
        DeploymentRoutingChatModelConnection routing = unopened(Map.of("members", List.of("a")));

        assertThatThrownBy(() -> routing.chat(MESSAGES, List.of(), new HashMap<>()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("open()");
        assertThatThrownBy(() -> routing.supportsNativeStructuredOutput(Answer.class, null, null))
                .isInstanceOf(IllegalStateException.class);
    }

    // ------------------------------------------------------------------ declaration

    @Test
    void invalidDeclarationsAreRejectedWithTheParameterAndTheValue() {
        assertInvalid(Map.of(), "members: required option is missing");
        assertInvalid(Map.of("members", List.of()), "members must be a non-empty list", "got: []");
        assertInvalid(Map.of("members", "a"), "members: expected java.util.List");
        assertInvalid(
                Map.of("members", List.of("a", " ")), "members must contain non-blank", "[a,  ]");
        assertInvalid(Map.of("members", List.of("a", 7)), "members must contain non-blank", "7");
        assertInvalid(
                Map.of("members", List.of("a", "b", "a")), "more than once", "got: [a, b, a]");

        assertInvalid(
                Map.of("members", List.of("a"), "strategy", "fastest"),
                "strategy: Expected one of [PRIORITY, ROUND_ROBIN, WEIGHTED], got 'fastest'");
        assertInvalid(
                Map.of("members", List.of("a"), "strategy", 1),
                "strategy: Expected one of [PRIORITY, ROUND_ROBIN, WEIGHTED], got '1'");

        assertInvalid(
                Map.of("members", List.of("a"), "weights", Map.of("a", 2)),
                "weights is only used by the weighted strategy, but the strategy is priority");
        assertInvalid(
                Map.of("members", List.of("a"), "strategy", "weighted", "weights", List.of(2)),
                "weights: expected java.util.Map");
        assertInvalid(
                Map.of("members", List.of("a"), "strategy", "weighted", "weights", Map.of("b", 2)),
                "weights names 'b', which is not one of the members [a]");
        for (Object weight : List.of(0, -1, 1.5, "2", true, 1L << 40, Double.NaN)) {
            assertInvalid(
                    Map.of(
                            "members", List.of("a"),
                            "strategy", "weighted",
                            "weights", Map.of("a", weight)),
                    "weights must map a member to a positive integer",
                    "got " + weight + " for 'a'");
        }

        assertInvalid(
                Map.of("members", List.of("a"), "models", "gpt"), "models: expected java.util.Map");
        assertInvalid(
                Map.of("members", List.of("a"), "models", Map.of("b", "gpt")),
                "models names 'b', which is not one of the members [a]");
        assertInvalid(
                Map.of("members", List.of("a"), "models", Map.of("a", " ")),
                "models must map a member to a non-blank model name",
                "for 'a'");
        assertInvalid(
                Map.of("members", List.of("a"), "models", Map.of("a", 4)),
                "models must map a member to a non-blank model name, got 4 for 'a'");

        assertInvalid(
                Map.of("members", List.of("a"), "cooldown", Duration.ofSeconds(-1)),
                "cooldown must not be negative, got: PT-1S");
        assertInvalid(
                Map.of("members", List.of("a"), "cooldown", "soon"),
                "cooldown: Invalid duration 'soon'");
    }

    @Test
    void unknownParameterIsRejected() {
        // A misspelled name must not be ignored: the call would silently use the default.
        assertInvalid(
                Map.of("members", List.of("a", "b"), "stratgey", "round_robin"),
                "Unknown resource parameter: stratgey");
        assertInvalid(
                Map.of("members", List.of("a"), "model", "gpt"),
                "Unknown resource parameter: model");
    }

    @Test
    void explicitNullIsRejectedForAParameterWithADefault() {
        for (String parameter : List.of("strategy", "cooldown")) {
            Map<String, Object> arguments = new HashMap<>();
            arguments.put("members", List.of("a"));
            arguments.put(parameter, null);
            assertInvalid(arguments, parameter + ": explicit null is not allowed");
        }
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("members", null);
        assertInvalid(arguments, "members: required option is missing");
    }

    @Test
    void explicitNullMeansNoMapForWeightsAndModels() throws Exception {
        FakeMember a = member("a");
        member("b");
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("members", List.of("a", "b"));
        arguments.put("weights", null);
        arguments.put("models", null);
        DeploymentRoutingChatModelConnection routing = routing(arguments);

        routing.chat(MESSAGES, List.of(), new HashMap<>(Map.of("model", "gpt")));

        assertThat(takeCalls()).containsExactly("a");
        assertThat(a.received).containsExactly(Map.of("model", "gpt"));
    }

    @Test
    void strategyIsAcceptedAsTextInAnyCaseAndAsTheEnum() throws Exception {
        for (Object strategy :
                List.of(
                        "round_robin",
                        "Round_Robin",
                        DeploymentRoutingConnectionConfiguration.Strategy.ROUND_ROBIN)) {
            declared.clear();
            cached.clear();
            member("a");
            member("b");
            DeploymentRoutingChatModelConnection routing =
                    routing(Map.of("members", List.of("a", "b"), "strategy", strategy));

            routing.chat(MESSAGES, List.of(), new HashMap<>());
            routing.chat(MESSAGES, List.of(), new HashMap<>());

            assertThat(takeCalls()).as("strategy %s", strategy).containsExactly("a", "b");
        }
    }

    @Test
    void configurationIsOwnedByTheConnection() {
        assertThat(DeploymentRoutingConnectionConfiguration.RESOURCE_NAME)
                .isEqualTo(DeploymentRoutingChatModelConnection.class.getName());
        assertThat(DeploymentRoutingConnectionConfiguration.STRATEGY.getDefaultValue())
                .isEqualTo(DeploymentRoutingConnectionConfiguration.Strategy.PRIORITY);
        assertThat(DeploymentRoutingConnectionConfiguration.COOLDOWN.getDefaultValue())
                .isEqualTo(Duration.ofSeconds(30));
        assertThat(DeploymentRoutingConnectionConfiguration.MEMBERS.isRequired()).isTrue();
    }

    @Test
    void integralWeightIsAcceptedInAnyNumericType() throws Exception {
        member("a");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(
                        Map.of(
                                "members", List.of("a", "b"),
                                "strategy", "weighted",
                                "weights", Map.of("a", 2.0, "b", (short) 1)));

        for (int i = 0; i < 3; i++) {
            routing.chat(MESSAGES, List.of(), new HashMap<>());
        }

        assertThat(takeCalls()).containsExactly("a", "b", "a");
    }

    // ------------------------------------------------------------------ concurrent calls

    @Test
    void concurrentCallsKeepTheRotationEven() throws Exception {
        member("a");
        member("b");
        member("c");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b", "c"), "strategy", "round_robin"));

        runConcurrently(8, 300, () -> routing.chat(MESSAGES, List.of(), new HashMap<>()));

        List<String> all = takeCalls();
        assertThat(all).hasSize(2400);
        for (String name : List.of("a", "b", "c")) {
            assertThat(Collections.frequency(all, name)).as(name).isEqualTo(800);
        }
    }

    @Test
    void concurrentCallsAllGetAnAnswerWhileOneMemberIsDown() throws Exception {
        member("a").failure = new IllegalStateException("down");
        member("b");
        DeploymentRoutingChatModelConnection routing =
                routing(Map.of("members", List.of("a", "b")));

        List<ChatResult> results =
                runConcurrently(8, 200, () -> routing.chat(MESSAGES, List.of(), new HashMap<>()));

        assertThat(results).hasSize(1600).allMatch(result -> result.getText().equals("from b"));
        // The clock does not move, so a is called only by calls that chose their order before
        // the first cooldown started: at most one per thread.
        assertThat(Collections.frequency(takeCalls(), "a")).isBetween(1, 8);
    }

    // ------------------------------------------------------------------ fixtures

    private FakeMember member(String name) {
        FakeMember existing = (FakeMember) cached.get(name);
        if (existing != null) {
            return existing;
        }
        FakeMember member = new FakeMember(name);
        declared.put(name, () -> member);
        cached.put(name, member);
        return member;
    }

    private DeploymentRoutingChatModelConnection unopened(Map<String, Object> arguments) {
        return new DeploymentRoutingChatModelConnection(
                new ResourceDescriptor(
                        DeploymentRoutingChatModelConnection.class.getName(),
                        new HashMap<>(arguments)),
                context,
                clock::get);
    }

    private DeploymentRoutingChatModelConnection routing(Map<String, Object> arguments)
            throws Exception {
        DeploymentRoutingChatModelConnection routing = unopened(arguments);
        routing.open();
        return routing;
    }

    /** Creates, opens and then caches a resource, as the runtime's resource cache does. */
    private Resource resolve(String name, ResourceType type) throws Exception {
        Resource resource = cached.get(name);
        if (resource != null) {
            return resource;
        }
        Supplier<Resource> provider = declared.get(name);
        if (provider == null || type != ResourceType.CHAT_MODEL_CONNECTION) {
            throw new IllegalArgumentException("Resource not found: " + name + " of type " + type);
        }
        try {
            resource = provider.get();
        } catch (RuntimeException e) {
            // The runtime creates a Java resource by reflection, so the failure of a constructor
            // arrives in this wrapper.
            throw new InvocationTargetException(e);
        }
        resource.open();
        cached.put(name, resource);
        return resource;
    }

    private void advance(Duration duration) {
        clock.addAndGet(duration.toNanos());
    }

    /** Throws a checked exception where none is declared, as code in another JVM language can. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneak(Throwable failure) throws E {
        throw (E) failure;
    }

    private List<String> takeCalls() {
        synchronized (calls) {
            List<String> taken = new ArrayList<>(calls);
            calls.clear();
            return taken;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> routingMetadata(ChatResult result) {
        return (Map<String, Object>)
                result.getMetadata().get(DeploymentRoutingChatModelConnection.METADATA_KEY);
    }

    private void assertInvalid(Map<String, Object> arguments, String... messageParts) {
        assertThatThrownBy(() -> unopened(arguments))
                .as("arguments %s", arguments)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContainingAll(messageParts);
    }

    private static <T> List<T> runConcurrently(int threads, int callsPerThread, Supplier<T> call)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<T>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(
                        pool.submit(
                                () -> {
                                    List<T> results = new ArrayList<>();
                                    for (int i = 0; i < callsPerThread; i++) {
                                        results.add(call.get());
                                    }
                                    return results;
                                }));
            }
            List<T> all = new ArrayList<>();
            for (Future<List<T>> future : futures) {
                all.addAll(future.get());
            }
            return all;
        } finally {
            pool.shutdownNow();
        }
    }

    /** An output schema for the structured output tests. */
    private static final class Answer {}

    /** A member connection whose answer, failure and structured output support a test sets. */
    private final class FakeMember extends BaseChatModelConnection {
        private final String name;
        private final List<Map<String, Object>> received =
                Collections.synchronizedList(new ArrayList<>());
        private final List<Object> schemas = Collections.synchronizedList(new ArrayList<>());
        private final List<Map<String, Object>> probed = new ArrayList<>();

        private volatile RuntimeException failure;
        private volatile Error error;
        private boolean consumesModel;
        /** A checked exception that the member throws although {@code chat} declares none. */
        private Exception checked;

        private boolean interruptsCaller;
        private boolean returnsNull;

        /** How long a call to this member takes on the test clock. */
        private Duration takes;

        /** A connection that this member resolves when it is opened. */
        private String opens;

        /** Counted down when a call arrives, and a call waits here, when a test sets them. */
        private volatile CountDownLatch entered;

        private volatile CountDownLatch gate;

        /** Like {@link #gate}, but only the next call waits here. */
        private volatile CountDownLatch gateForNextCall;

        private NativeStructuredOutputSupport support = NativeStructuredOutputSupport.INFEASIBLE;

        private FakeMember(String name) {
            super(new ResourceDescriptor(FakeMember.class.getName(), new HashMap<>()), context);
            this.name = name;
        }

        @Override
        public NativeStructuredOutputSupport supportsNativeStructuredOutput(
                Object outputSchema, List<Tool> tools, Map<String, Object> modelParams) {
            probed.add(modelParams == null ? null : new HashMap<>(modelParams));
            return support;
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
            schemas.add(null);
            return respond(modelParams);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages,
                List<Tool> tools,
                Map<String, Object> modelParams,
                Object outputSchema) {
            if (outputSchema == null) {
                return chat(messages, tools, modelParams);
            }
            schemas.add(outputSchema);
            return respond(modelParams);
        }

        @Override
        public void open() throws Exception {
            if (opens != null) {
                context.getResource(opens, ResourceType.CHAT_MODEL_CONNECTION);
            }
        }

        private synchronized CountDownLatch takeGateForNextCall() {
            CountDownLatch taken = gateForNextCall;
            gateForNextCall = null;
            return taken;
        }

        private ChatResult respond(Map<String, Object> modelParams) {
            calls.add(name);
            received.add(new HashMap<>(modelParams));
            if (consumesModel) {
                modelParams.remove("model");
            }
            // What the member does with this call is decided when the call arrives, before the
            // test is told that it has arrived and may set up the next call.
            Error currentError = error;
            RuntimeException currentFailure = failure;
            Exception currentChecked = checked;
            CountDownLatch[] gates = {gate, takeGateForNextCall()};
            CountDownLatch enteredNow = entered;
            if (enteredNow != null) {
                enteredNow.countDown();
            }
            for (CountDownLatch gateNow : gates) {
                if (gateNow != null) {
                    try {
                        gateNow.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
            }
            if (interruptsCaller) {
                Thread.currentThread().interrupt();
            }
            if (currentError != null) {
                throw currentError;
            }
            if (currentFailure != null) {
                throw currentFailure;
            }
            if (currentChecked != null) {
                throw sneak(currentChecked);
            }
            if (returnsNull) {
                return null;
            }
            if (takes != null) {
                advance(takes);
            }
            return new ChatResult(
                    new ChatMessage(MessageRole.ASSISTANT, "from " + name),
                    "model-of-" + name,
                    "response-of-" + name,
                    new TokenUsage(3L, 2L),
                    "stop",
                    Map.of("provider_request_id", "request-of-" + name));
        }
    }

    /** A setup that sends a fixed model name, as the provider setups do. */
    private static final class TestSetup extends BaseChatModelSetup {
        private TestSetup(String connection, String strategy, ResourceContext context) {
            super(
                    new ResourceDescriptor(
                            TestSetup.class.getName(),
                            new HashMap<>(
                                    Map.of(
                                            "connection", connection,
                                            "model", "gpt",
                                            "structured_output_strategy", strategy))),
                    context);
        }

        @Override
        public Map<String, Object> getParameters() {
            Map<String, Object> parameters = new HashMap<>();
            parameters.put("model", model);
            return parameters;
        }
    }
}
