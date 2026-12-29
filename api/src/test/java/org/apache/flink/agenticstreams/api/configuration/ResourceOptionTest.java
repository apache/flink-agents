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
package org.apache.flink.agenticstreams.api.configuration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ResourceOptionTest {
    @Test
    void buildsTypedResourceOptionWithConstraint() {
        ResourceOption<Integer> count =
                ResourceOption.builder("count", int.class)
                        .constraint(NumericRange.atLeast(1))
                        .description("Maximum attempts")
                        .defaultValue(3)
                        .build();

        assertThat(count.getDescription()).isEqualTo("Maximum attempts");
        assertThat(count.getDefaultValue()).isEqualTo(3);
        assertThat(count.validate(1)).isEqualTo(1);
        assertThatIllegalArgumentException().isThrownBy(() -> count.validate(0));
    }

    @Test
    void buildsRequiredResourceOption() {
        ResourceOption<String> address =
                ResourceOption.builder("address", String.class).required().build();

        assertThat(address.isRequired()).isTrue();
        assertThatIllegalArgumentException().isThrownBy(() -> address.validate(null));
    }
}
