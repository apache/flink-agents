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

package org.apache.flink.agents.integrations.embeddingmodels.ollama;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Initialization parameters for {@link OllamaEmbeddingModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class OllamaEmbeddingConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.OLLAMA_CONNECTION;

    /** Largest accepted timeout, one day in seconds. */
    static final long MAX_TIMEOUT_SECONDS = 86_400L;

    // The host rule in isValidHostUrl is duplicated in ollama_embedding_model.py; keep both
    // copies identical so the same host is accepted in Java and Python.
    private static final String HEX_DIGITS = "0123456789abcdefABCDEF";
    private static final String DECIMAL_DIGITS = "0123456789";
    private static final String ALPHA = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String LABEL_CHARS = ALPHA + DECIMAL_DIGITS + "-";
    private static final String SEGMENT_CHARS = ALPHA + DECIMAL_DIGITS + "-._~!$&'()*+,;=:";

    public static final ResourceOption<String> HOST =
            ResourceOption.builder("host", String.class)
                    .required()
                    .description("Base URL of the Ollama server.")
                    .build();

    public static final ResourceOption<Long> TIMEOUT =
            ResourceOption.builder("timeout", Long.class)
                    .defaultValue(60L)
                    .constraint(NumericRange.openClosed(0L, MAX_TIMEOUT_SECONDS))
                    .description(
                            "Request timeout in seconds; greater than 0 and at most 86400 (one"
                                    + " day).")
                    .build();

    private OllamaEmbeddingConnectionConfiguration(Map<String, Object> arguments) {
        super(validateArguments(arguments));
        String host = get(HOST);
        if (host.isEmpty()) {
            throw new IllegalArgumentException(HOST.getKey() + ": expected a non-empty URL");
        }
        if (!isValidHostUrl(host)) {
            throw new IllegalArgumentException(
                    HOST.getKey()
                            + ": expected a URL such as http://localhost:11434, got '"
                            + host
                            + "'");
        }
    }

    /**
     * Returns whether {@code host} is an explicit http(s) URL naming a server.
     *
     * <p>The URL needs a lowercase {@code http://} or {@code https://} scheme; a host name,
     * optionally ending in a dot, of dot-separated labels of letters, digits and inner hyphens (no
     * underscores; not only digits and dots; not a {@code 0x} hexadecimal number; with several
     * labels the last one starts with a letter), an IPv4 address, or a bracketed IPv6 address
     * without a zone id; an optional port from 1 to 65535; and an optional path, which may end with
     * one {@code /}, without empty, {@code .} or {@code ..} segments. It must be ASCII and may not
     * contain whitespace, {@code @}, a query or a fragment; path characters must be URL path
     * characters or {@code %XX} escapes.
     */
    static boolean isValidHostUrl(String host) {
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            if (ch < '!' || ch > '~' || ch == '?' || ch == '#' || ch == '@') {
                return false;
            }
        }
        String rest;
        if (host.startsWith("http://")) {
            rest = host.substring(7);
        } else if (host.startsWith("https://")) {
            rest = host.substring(8);
        } else {
            return false;
        }
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash);
        String port;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0 || !isIpv6(authority.substring(1, close))) {
                return false;
            }
            port = authority.substring(close + 1);
        } else {
            int colon = authority.indexOf(':');
            String name = colon < 0 ? authority : authority.substring(0, colon);
            if (!isIpv4(name) && !isHostName(name)) {
                return false;
            }
            port = colon < 0 ? "" : authority.substring(colon);
        }
        if (!port.isEmpty() && !isPort(port)) {
            return false;
        }
        return isPath(path);
    }

    /**
     * Returns whether {@code path} is empty or {@code /}-separated segments, optionally ending with
     * one {@code /}. A segment may not be empty, {@code .} or {@code ..}, even percent-encoded.
     */
    private static boolean isPath(String path) {
        if (path.isEmpty()) {
            return true;
        }
        List<String> segments = Arrays.asList(path.substring(1).split("/", -1));
        if (segments.get(segments.size() - 1).isEmpty()) {
            segments = segments.subList(0, segments.size() - 1);
        }
        for (String segment : segments) {
            String decodedDots = segment.toLowerCase(Locale.ROOT).replace("%2e", ".");
            if (segment.isEmpty()
                    || !hasOnly(segment, SEGMENT_CHARS)
                    || decodedDots.equals(".")
                    || decodedDots.equals("..")) {
                return false;
            }
        }
        return true;
    }

    /** Returns whether {@code text} holds only {@code allowed} characters and {@code %XX}. */
    private static boolean hasOnly(String text, String allowed) {
        int i = 0;
        while (i < text.length()) {
            char ch = text.charAt(i);
            if (ch == '%') {
                if (i + 2 >= text.length()
                        || HEX_DIGITS.indexOf(text.charAt(i + 1)) < 0
                        || HEX_DIGITS.indexOf(text.charAt(i + 2)) < 0) {
                    return false;
                }
                i += 3;
            } else if (allowed.indexOf(ch) >= 0) {
                i += 1;
            } else {
                return false;
            }
        }
        return true;
    }

    /** Returns whether {@code text} is a dotted IPv4 address without leading zeros. */
    private static boolean isIpv4(String text) {
        String[] octets = text.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty()
                    || octet.length() > 3
                    || !hasOnlyChars(octet, DECIMAL_DIGITS)
                    || (!octet.equals("0") && octet.charAt(0) == '0')
                    || Integer.parseInt(octet) > 255) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns whether {@code text} is a DNS host name, optionally with a final dot. Labels hold
     * letters, digits and inner hyphens. A name of only digits and dots is not a host name, and a
     * name with several labels needs a last label that starts with a letter, as {@code
     * java.net.URI} requires. A single {@code 0x} label with only hex digits after it is not a host
     * name either, since some resolvers read it as an IPv4 address.
     */
    private static boolean isHostName(String text) {
        if (hasOnlyChars(text, DECIMAL_DIGITS + ".")) {
            return false;
        }
        String trimmed = text.endsWith(".") ? text.substring(0, text.length() - 1) : text;
        String[] labels = trimmed.split("\\.", -1);
        String last = labels[labels.length - 1];
        if (labels.length == 1
                && (last.startsWith("0x") || last.startsWith("0X"))
                && hasOnlyChars(last.substring(2), HEX_DIGITS)) {
            return false;
        }
        if (labels.length > 1 && (last.isEmpty() || ALPHA.indexOf(last.charAt(0)) < 0)) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty()
                    || !hasOnlyChars(label, LABEL_CHARS)
                    || label.charAt(0) == '-'
                    || label.charAt(label.length() - 1) == '-') {
                return false;
            }
        }
        return true;
    }

    /** Returns whether {@code text} is an IPv6 address without a zone id. */
    private static boolean isIpv6(String text) {
        if (text.indexOf('.') >= 0) {
            int lastColon = text.lastIndexOf(':');
            if (lastColon < 0 || !isIpv4(text.substring(lastColon + 1))) {
                return false;
            }
            // An embedded IPv4 address takes the place of two groups.
            text = text.substring(0, lastColon + 1) + "0:0";
        }
        int doubleColon = text.indexOf("::");
        List<String> groups = new ArrayList<>();
        if (doubleColon >= 0) {
            if (text.indexOf("::", doubleColon + 2) >= 0) {
                return false;
            }
            String head = text.substring(0, doubleColon);
            String tail = text.substring(doubleColon + 2);
            if (!head.isEmpty()) {
                groups.addAll(Arrays.asList(head.split(":", -1)));
            }
            if (!tail.isEmpty()) {
                groups.addAll(Arrays.asList(tail.split(":", -1)));
            }
            if (groups.size() > 7) {
                return false;
            }
        } else {
            groups.addAll(Arrays.asList(text.split(":", -1)));
            if (groups.size() != 8) {
                return false;
            }
        }
        for (String group : groups) {
            if (group.isEmpty() || group.length() > 4 || !hasOnlyChars(group, HEX_DIGITS)) {
                return false;
            }
        }
        return true;
    }

    /** Returns whether {@code text} is {@code :} followed by a port from 1 to 65535. */
    private static boolean isPort(String text) {
        String digits = text.substring(1);
        if (text.charAt(0) != ':'
                || digits.isEmpty()
                || digits.length() > 5
                || !hasOnlyChars(digits, DECIMAL_DIGITS)) {
            return false;
        }
        int port = Integer.parseInt(digits);
        return port >= 1 && port <= 65535;
    }

    /** Returns whether {@code text} holds only {@code allowed} characters. */
    private static boolean hasOnlyChars(String text, String allowed) {
        for (int i = 0; i < text.length(); i++) {
            if (allowed.indexOf(text.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    static OllamaEmbeddingConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        return new OllamaEmbeddingConnectionConfiguration(arguments == null ? Map.of() : arguments);
    }

    private static Map<String, Object> validateArguments(Map<String, Object> arguments) {
        // ResourceConfiguration converts values to strings; a host is a URL, not a number.
        Object host = arguments.get(HOST.getKey());
        if (host != null && !(host instanceof String)) {
            throw new IllegalArgumentException(HOST.getKey() + ": expected a string");
        }
        return arguments;
    }
}
