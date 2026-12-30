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

package org.apache.flink.agenticstreams.plan.tools.bash;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BashValidatorTest {

    @Test
    void processCwdDoesNotAllowBareCommand() {
        assertTrue(
                BashValidator.validate(
                                "pwd",
                                List.of(),
                                List.of(Path.of("").toAbsolutePath().toString()),
                                null)
                        .isPresent());
    }

    @Test
    void emptyCommandRejected() {
        assertEquals(
                Optional.of("Empty command."),
                BashValidator.validate("", List.of("echo"), List.of(), null));
        assertEquals(
                Optional.of("Empty command."),
                BashValidator.validate("   ", List.of("echo"), List.of(), null));
    }

    @Test
    void simpleAllowedCommandPasses() {
        assertEquals(
                Optional.empty(),
                BashValidator.validate("echo hello", List.of("echo"), List.of(), null));
    }

    @Test
    void unknownCommandRejected() {
        Optional<String> r = BashValidator.validate("rm -rf /", List.of("echo"), List.of(), null);
        assertTrue(r.isPresent());
        assertTrue(r.get().contains("'rm' is not allowed"));
    }

    @Test
    void pipelineAllowedWhenAllPartsAllowed() {
        assertEquals(
                Optional.empty(),
                BashValidator.validate(
                        "echo hi | tr a-z A-Z", List.of("echo", "tr"), List.of(), null));
    }

    @Test
    void pipelineRejectedWhenAnyPartUnknown() {
        Optional<String> r =
                BashValidator.validate("echo hi | grep h", List.of("echo"), List.of(), null);
        assertTrue(r.isPresent());
        assertTrue(r.get().contains("'grep'"));
    }

    @Test
    void variableExpansionAllowed() {
        assertEquals(
                Optional.empty(),
                BashValidator.validate("echo $HOME", List.of("echo"), List.of(), null));
    }

    @Test
    void arithmeticExpansionRejected() {
        Optional<String> r =
                BashValidator.validate("echo $((1+2))", List.of("echo"), List.of(), null);
        assertTrue(r.isPresent());
        assertTrue(r.get().contains("arithmetic_expansion"));
    }

    @Test
    void declarationCommandRejected() {
        Optional<String> r =
                BashValidator.validate(
                        "declare -i VALUE='1 + 2'", List.of("echo"), List.of(), null);
        assertTrue(r.isPresent());
        assertTrue(r.get().contains("declaration_command"));
    }

    @Test
    void standaloneVariableAssignmentRejected() {
        Optional<String> r =
                BashValidator.validate("VALUE='1 + 2'", List.of("echo"), List.of(), null);
        assertTrue(r.isPresent());
        assertTrue(r.get().contains("executable"));
    }

    @Test
    void variableAssignmentPrefixWithAllowedCommandPasses() {
        assertEquals(
                Optional.empty(),
                BashValidator.validate("VALUE=abc echo hi", List.of("echo"), List.of(), null));
    }

    @Test
    void executionChangingVariableAssignmentsRejected() {
        for (String name :
                List.of(
                        "PATH",
                        "BASH_ENV",
                        "ENV",
                        "SHELLOPTS",
                        "CDPATH",
                        "LD_PRELOAD",
                        "LD_LIBRARY_PATH",
                        "DYLD_INSERT_LIBRARIES")) {
            assertEquals(
                    Optional.of("Environment variable assignment '" + name + "' is not allowed."),
                    BashValidator.validate(
                            name + "=unsafe echo hi", List.of("echo"), List.of(), null));
        }
    }

    @Test
    void commandSubstitutionRejected() {
        Optional<String> r =
                BashValidator.validate("echo $(rm /etc/passwd)", List.of("echo"), List.of(), null);
        assertTrue(r.isPresent());
        assertTrue(r.get().contains("command_substitution"));
    }

    @Test
    void backticksRejected() {
        Optional<String> r =
                BashValidator.validate("echo `whoami`", List.of("echo"), List.of(), null);
        assertTrue(r.isPresent());
    }

    @Test
    void controlFlowRejected() {
        Optional<String> r =
                BashValidator.validate(
                        "for i in 1 2 3; do echo $i; done", List.of("echo"), List.of(), null);
        assertTrue(r.isPresent());
        assertTrue(r.get().contains("for_statement"));
    }

    @Test
    void fileRedirectsRejected() {
        for (String command :
                List.of(
                        "echo hi > /tmp/out",
                        "echo hi >> /tmp/out",
                        "echo hi 2> /tmp/err",
                        "echo hi < /tmp/in",
                        "echo hi >2",
                        "echo hi >&/tmp/out")) {
            assertEquals(
                    Optional.of(
                            "File redirects are not allowed; only file-descriptor duplication and "
                                    + "closure are permitted."),
                    BashValidator.validate(command, List.of("echo"), List.of(), null));
        }
    }

    @Test
    void fileDescriptorOnlyRedirectsAllowed() {
        for (String command :
                List.of(
                        "echo hi 2>&1",
                        "echo hi >&2",
                        "echo hi <&0",
                        "echo hi 2>&-",
                        "echo hi 3>&1-")) {
            assertEquals(
                    Optional.empty(),
                    BashValidator.validate(command, List.of("echo"), List.of(), null));
        }
    }

    @Test
    void lineContinuationInsideDoubleQuotedStringIsRejected() {
        // Bash removes the backslash-newline before parsing, which hides the
        // command substitution from tree-sitter-bash. $"..." is a double-quoted
        // string too (tree-sitter parses it as $ + string, or as
        // translated_string containing a string).
        for (String command :
                List.of(
                        "echo \"ok $\\\n(touch /tmp/x)\"",
                        "echo $\"$\\\n(touch /tmp/x)\"",
                        "x=$\"$\\\n(touch /tmp/x)\" echo hi")) {
            assertEquals(
                    Optional.of("Line continuation inside a double-quoted string is not allowed."),
                    BashValidator.validate(command, List.of("echo"), List.of(), null),
                    command);
        }
    }

    @Test
    void lineContinuationOutsideDoubleQuotesIsAllowed() {
        assertEquals(
                Optional.empty(),
                BashValidator.validate(
                        "echo hi \\\n&& echo bye", List.of("echo"), List.of(), null));
    }

    @Test
    void backslashNewlineInsideSingleQuotedStringIsAllowed() {
        // In single quotes the backslash is literal in bash; nothing is hidden.
        assertEquals(
                Optional.empty(),
                BashValidator.validate("echo 'a\\\nb'", List.of("echo"), List.of(), null));
    }

    @Test
    void expansionOperatorIsRejected() {
        for (String command : List.of("echo \"${_@P}\"", "echo ${_@P}", "echo \"${x@A}\"")) {
            Optional<String> error =
                    BashValidator.validate(command, List.of("echo"), List.of(), null);
            assertTrue(error.isPresent(), command);
            assertTrue(error.get().contains("parameter expansion operator '@'"), command);
        }
    }
}
