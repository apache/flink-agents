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

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class UncapturableExceptionTest {
    @Test
    void messagesAndSuppressedFaultsDoNotClassifyAnApplicationFailure() {
        IOException application = new IOException("UncapturableException");
        application.addSuppressed(UncapturableException.wrap(new IOException("other")));
        assertThat(UncapturableException.isUncapturable(application)).isFalse();
        UncapturableException.rethrowIfPresent(application);
    }

    @Test
    void cyclicCausesCannotHangClassification() {
        Exception first = new Exception("one");
        Exception second = new Exception("two", first);
        first.initCause(second);
        assertThat(UncapturableException.isUncapturable(first)).isFalse();
    }
}
