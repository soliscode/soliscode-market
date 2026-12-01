/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182 (Feature 040 §6.2): a generated FIX 4.4 encoder sent directly on an order-entry session would
/// be FIX 4.4 on an SP2 session. They go through `OeOutboundSender.sendEncoded`. (The session module
/// has the same check of its own classes.)
@Tag("unit")
class OrderEntryEncoderSendsTest {

    @Test
    @DisplayName("only market data, and the resend request its session's own dictionary builds, are sent directly")
    void onlyTheseAreSentDirectly() throws IOException {
        Pattern direct = Pattern.compile("SessionOutboundWriter\\s*(\\.|::)\\s*send(Once)?\\b(?!NextInSequence)"
                + "|[sS]ession\\s*\\.\\s*trySend\\(\\s*[a-z]\\w*\\s*\\)");
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (direct.matcher(Files.readString(file).replaceAll("(?m)^\\s*//.*$", "")).find()) {
                    found.add(file.getFileName().toString());
                }
            }
        }
        assertThat(found).containsExactly("LibrarySessionRequests.java", "MdInstrumentDiscoveryResponder.java");
    }
}
