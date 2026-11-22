/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/// T-0423 (T-0092): the cluster member's readiness file is written once every member has joined.
@Tag("unit")
class ClusterMemberReadinessTest {

    @Test
    @DisplayName("waits until every member has joined")
    void waitsUntilJoined() {
        AtomicInteger checks = new AtomicInteger();
        assertThat(ClusterMemberConfiguration.awaitJoined(() -> checks.incrementAndGet() >= 3)).isTrue();
        assertThat(checks).hasValue(3);
    }

    @Test
    @DisplayName("stops waiting when the thread is interrupted")
    void stopsWhenInterrupted() {
        Thread.currentThread().interrupt();
        try {
            assertThat(ClusterMemberConfiguration.awaitJoined(() -> false)).isFalse();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("writes the first member's role, making the file's directory")
    void writesTheRole(final @TempDir Path dir) throws IOException {
        Path file = dir.resolve("nested").resolve("ready");
        ClusterMemberConfiguration.writeReadiness(file, 1, "LEADER");
        assertThat(Files.readString(file)).isEqualTo("LEADER");
    }

    @Test
    @DisplayName("a file that cannot be written is logged, not thrown")
    void unwritableFileIsLogged(final @TempDir Path dir) throws IOException {
        Path file = Files.createDirectories(dir.resolve("a-directory"));
        assertThatCode(() -> ClusterMemberConfiguration.writeReadiness(file, 1, "FOLLOWER"))
                .doesNotThrowAnyException();
        assertThat(Files.isDirectory(file)).isTrue();
    }
}
