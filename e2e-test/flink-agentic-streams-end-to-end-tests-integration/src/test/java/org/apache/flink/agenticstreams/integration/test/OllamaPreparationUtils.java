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
package org.apache.flink.agenticstreams.integration.test;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

public class OllamaPreparationUtils {
    /**
     * Whether a non-blank {@code <PROVIDER>_API_KEY} is exported. An exported but blank key would
     * fail in the connection constructor instead of skipping the provider.
     */
    public static boolean hasApiKey(String provider) {
        String key = System.getenv(provider + "_API_KEY");
        return key != null && !key.isBlank();
    }

    public static void pullModel(String model) throws IOException, InterruptedException {
        String path =
                Objects.requireNonNull(
                                OllamaPreparationUtils.class
                                        .getClassLoader()
                                        .getResource("ollama_pull_model.sh"))
                        .getPath();
        Process process =
                new ProcessBuilder("bash", path, model)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        try {
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                throw new IOException("Timed out preparing Ollama model " + model);
            }
            if (process.exitValue() != 0) {
                throw new IOException(
                        "Failed to prepare Ollama model "
                                + model
                                + " (exit "
                                + process.exitValue()
                                + ")");
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
