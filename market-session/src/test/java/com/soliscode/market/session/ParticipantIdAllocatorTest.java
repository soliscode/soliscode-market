/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 023 / T-0062: `ParticipantIdAllocator` open/allocate/close +
/// persistence across simulated restart.
@Tag("unit")
class ParticipantIdAllocatorTest {

    private Path tempDir;
    private String allocatorPath;

    @BeforeEach
    void setUp() throws IOException {
        tempDir = Files.createTempDirectory("participant-allocator-test");
        allocatorPath = tempDir.resolve("participant-id-map.dat").toString();
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.walk(tempDir)
                .sorted(Comparator.reverseOrder())
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (final IOException ignored) {
                        // best effort cleanup
                    }
                });
    }

    @Test
    @DisplayName("should allocate new id when comp id unseen")
    void shouldAllocateNewIdWhenCompIdUnseen() throws IOException {
        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        int alpha = a.allocateOrGet("ALPHA");
        int beta = a.allocateOrGet("BETA");
        a.close();

        assertThat(alpha).isEqualTo(1);
        assertThat(beta).isEqualTo(2);
    }

    @Test
    @DisplayName("should return same id when comp id seen again")
    void shouldReturnSameIdWhenCompIdSeenAgain() throws IOException {
        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        int first = a.allocateOrGet("ALPHA");
        int second = a.allocateOrGet("ALPHA");
        a.close();

        assertThat(second).isEqualTo(first);
    }

    @Test
    @DisplayName("should persist mapping across simulated restart")
    void shouldPersistMappingAcrossSimulatedRestart() throws IOException {
        ParticipantIdAllocator first = new ParticipantIdAllocator(allocatorPath);
        first.open();
        int alphaBefore = first.allocateOrGet("ALPHA");
        int betaBefore = first.allocateOrGet("BETA");
        first.close();

        ParticipantIdAllocator second = new ParticipantIdAllocator(allocatorPath);
        second.open();
        int alphaAfter = second.allocateOrGet("ALPHA");
        int betaAfter = second.allocateOrGet("BETA");
        int gammaAfter = second.allocateOrGet("GAMMA");
        second.close();

        assertThat(alphaAfter).isEqualTo(alphaBefore);
        assertThat(betaAfter).isEqualTo(betaBefore);
        assertThat(gammaAfter)
                .as("new compID after restart gets the next sequential id, "
                        + "not a recycled one")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("should write one line per new mapping")
    void shouldWriteOneLinePerNewMapping() throws IOException {
        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        a.allocateOrGet("ALPHA");
        a.allocateOrGet("BETA");
        a.allocateOrGet("ALPHA"); // existing — should NOT append
        a.close();

        assertThat(a.persistedLines())
                .as("repeated lookups for the same compID must not "
                        + "duplicate the on-disk entry")
                .containsExactly("ALPHA\t1", "BETA\t2");
    }

    @Test
    @DisplayName("should skip malformed lines on open")
    void shouldSkipMalformedLinesOnOpen() throws IOException {
        Path file = Path.of(allocatorPath);
        Files.writeString(file,
                "ALPHA\t1\n" +
                "missing-tab-line\n" +
                "BETA\tnotanint\n" +
                "GAMMA\t3\n",
                StandardCharsets.UTF_8);

        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        int alpha = a.allocateOrGet("ALPHA");
        int gamma = a.allocateOrGet("GAMMA");
        int delta = a.allocateOrGet("DELTA");
        a.close();

        assertThat(alpha).isEqualTo(1);
        assertThat(gamma).isEqualTo(3);
        assertThat(delta)
                .as("new compID resumes above the highest valid persisted id")
                .isEqualTo(4);
    }

    @Test
    @DisplayName("should reject comp id containing tab or newline")
    void shouldRejectCompIdContainingTabOrNewline() throws IOException {
        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        try {
            a.allocateOrGet("BAD\tID");
            // unreachable
            assertThat(false).as("tab in compID must be rejected").isTrue();
        } catch (final IllegalArgumentException expected) {
            // ok
        }
        try {
            a.allocateOrGet("BAD\nID");
            assertThat(false).as("newline in compID must be rejected").isTrue();
        } catch (final IllegalArgumentException expected) {
            // ok
        }
        a.close();
    }

    @Test
    @DisplayName("should handle empty file as fresh boot")
    void shouldHandleEmptyFileAsFreshBoot() throws IOException {
        Files.createFile(Path.of(allocatorPath));

        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        int alpha = a.allocateOrGet("ALPHA");
        a.close();

        assertThat(alpha).isEqualTo(1);
    }
}
