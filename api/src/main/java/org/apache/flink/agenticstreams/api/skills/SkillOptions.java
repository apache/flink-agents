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

package org.apache.flink.agenticstreams.api.skills;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.ConfigOption;

/**
 * Agent config options that bound skill source materialization. The download limit applies to URL
 * skill sources; the extraction limits apply to every skill archive that is extracted, including
 * local {@code .zip} sources.
 */
@Experimental(since = ApiVersions.V1_0_0)
public class SkillOptions {

    /**
     * The maximum number of bytes accepted from a single skill archive download over HTTP(S). Must
     * be strictly positive; there is no unlimited setting. Defaults to 64 MiB.
     */
    public static final ConfigOption<Long> MAX_DOWNLOAD_BYTES =
            ConfigOption.builder("skill.max-download-bytes", Long.class)
                    .defaultValue(64L * 1024 * 1024)
                    .description(
                            "Maximum bytes downloaded for one skill archive over HTTP(S). Must be "
                                    + "positive.")
                    .build();

    /**
     * The maximum uncompressed size in bytes of a single entry when a skill archive is extracted.
     * Must be strictly positive; there is no unlimited setting. Defaults to 64 MiB.
     */
    public static final ConfigOption<Long> MAX_UNCOMPRESSED_ENTRY_BYTES =
            ConfigOption.builder("skill.max-uncompressed-entry-bytes", Long.class)
                    .defaultValue(64L * 1024 * 1024)
                    .description(
                            "Maximum uncompressed size of a single archive entry. Must be positive.")
                    .build();

    /**
     * The maximum cumulative uncompressed size in bytes across all entries of one skill archive
     * extraction. Must be strictly positive; there is no unlimited setting. Defaults to 256 MiB.
     */
    public static final ConfigOption<Long> MAX_UNCOMPRESSED_TOTAL_BYTES =
            ConfigOption.builder("skill.max-uncompressed-total-bytes", Long.class)
                    .defaultValue(256L * 1024 * 1024)
                    .description(
                            "Maximum combined uncompressed size of all entries in one archive. Must "
                                    + "be positive.")
                    .build();

    /**
     * The maximum number of entries permitted in one skill archive, including directory entries.
     * Must be strictly positive; there is no unlimited setting. Defaults to 1000.
     */
    public static final ConfigOption<Integer> MAX_ARCHIVE_ENTRIES =
            ConfigOption.builder("skill.max-archive-entries", Integer.class)
                    .defaultValue(1_000)
                    .description(
                            "Maximum number of entries in one skill archive, including directory "
                                    + "entries. Must be positive.")
                    .build();
}
