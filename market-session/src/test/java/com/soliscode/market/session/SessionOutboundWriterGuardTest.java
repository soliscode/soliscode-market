/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0152 / T-0204 — enforces the single-outbound-writer invariant by
/// construction: no source outside [SessionOutboundWriter] may call
/// `Session.trySend`, or poll a `FixLibrary` directly (Artio's own sends run
/// inside the poll and must take the same publication lock). Scans the main
/// sources of every module that talks to Artio, including the test clients.
@Tag("unit")
class SessionOutboundWriterGuardTest {

    /// A `FixLibrary` poll: `library.poll(`, `lib.poll(`, `fixLibrary.poll(`, ...
    private static final Pattern LIBRARY_POLL = Pattern.compile("\\b\\w*(?i:lib|library)\\.poll\\(");

    /// A `FixLibrary` initiate: `library.initiate(`, `lib.initiate(`, ...
    private static final Pattern LIBRARY_INITIATE = Pattern.compile("\\b\\w*(?i:lib|library)\\.initiate\\(");

    @Test
    void noRawTrySendOutsideTheWriter() throws IOException {
        List<Path> roots = List.of(
                Path.of("src/main/java"),
                Path.of("../market-app/src/main/java"),
                // T-0259: the market-data writer sent on its library's publication outside the lock.
                Path.of("../market-marketdata/src/main/java"),
                Path.of("../market-admin/src/main/java"),
                Path.of("../market-test-support/src/main/java"));
        List<String> offenders = new ArrayList<>();
        for (final Path root : roots) {
            if (Files.isDirectory(root)) {
                scan(root, offenders);
            }
        }
        assertThat(offenders)
                .as("raw Session.trySend / FixLibrary.poll / FixLibrary.initiate / Session disconnect "
                        + "outside SessionOutboundWriter (T-0152/T-0204/T-0255)")
                .isEmpty();
    }

    private static void scan(final Path root, final List<String> offenders) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.getFileName().toString().equals("SessionOutboundWriter.java"))
                    .forEach(p -> scanFile(p, offenders));
        }
    }

    private static void scanFile(final Path file, final List<String> offenders) {
        String src;
        try {
            src = Files.readString(file);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        for (final String line : src.split("\n")) {
            String t = line.trim();
            if (!isComment(t) && isRawSend(t)) {
                offenders.add(file + ": " + t);
            }
        }
    }

    private static boolean isComment(final String t) {
        return t.startsWith("//") || t.startsWith("///") || t.startsWith("*");
    }

    /// A line that sends, polls, initiates or disconnects past the writer.
    private static boolean isRawSend(final String t) {
        if (t.contains("SessionOutboundWriter")) {
            return false;
        }
        return t.contains(".trySend(")
                || LIBRARY_POLL.matcher(t).find()
                // T-0255: these write through the same publication.
                || LIBRARY_INITIATE.matcher(t).find()
                // T-0237: a sequence reset too.
                || t.contains(".logoutAndDisconnect(") || t.contains(".requestDisconnect(")
                || t.contains(".tryResetSequenceNumbers(");
    }
}
