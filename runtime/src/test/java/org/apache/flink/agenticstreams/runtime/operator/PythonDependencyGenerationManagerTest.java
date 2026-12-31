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
package org.apache.flink.agenticstreams.runtime.operator;

import org.apache.flink.api.common.JobID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import pemja.core.PythonInterpreter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tests for {@link PythonDependencyGenerationManager}. */
class PythonDependencyGenerationManagerTest {

    @Test
    void importsGuardModuleBeforeInvokingGenerationCheck() {
        PythonInterpreter interpreter = mock(PythonInterpreter.class);
        JobID jobId = new JobID();
        String generation = "/tmp/python-dist-current";
        String pythonPath = "/tmp/python-dist-current/python-files";

        when(interpreter.invoke(
                        "_python_dependency.ensure_python_dependency_generation",
                        jobId.toHexString(),
                        generation,
                        pythonPath))
                .thenReturn(true);

        assertThat(
                        PythonDependencyGenerationManager.ensurePythonDependencyGeneration(
                                interpreter, jobId, generation, pythonPath))
                .isTrue();

        InOrder calls = inOrder(interpreter);
        calls.verify(interpreter)
                .exec("from flink_agentic_streams.runtime import _python_dependency");
        calls.verify(interpreter)
                .invoke(
                        "_python_dependency.ensure_python_dependency_generation",
                        jobId.toHexString(),
                        generation,
                        pythonPath);
    }

    @Test
    void rejectsNonBooleanGenerationResult() {
        PythonInterpreter interpreter = mock(PythonInterpreter.class);
        JobID jobId = new JobID();
        String generation = "/tmp/python-dist-current";
        String pythonPath = "/tmp/python-dist-current/python-files";

        when(interpreter.invoke(
                        "_python_dependency.ensure_python_dependency_generation",
                        jobId.toHexString(),
                        generation,
                        pythonPath))
                .thenReturn("yes");

        assertThatThrownBy(
                        () ->
                                PythonDependencyGenerationManager.ensurePythonDependencyGeneration(
                                        interpreter, jobId, generation, pythonPath))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("invalid result");
    }
}
