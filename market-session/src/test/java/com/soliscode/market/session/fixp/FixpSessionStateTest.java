/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.session.fixp.FixpSessionState.Status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 042 FXS-5, SEQ-3, RTX-6: a configured session's FIXP state, its current and used session
/// ids, cleared at the end of day, and its inbound numbers, in memory and across a reopen.
@Tag("unit")
class FixpSessionStateTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("a new state has no FIXP session and no id used")
    void fresh() {
        try (FixpSessionState state = FixpSessionState.inMemory()) {
            assertThat(state.status()).isEqualTo(Status.NONE);
            assertThat(state.isUsed(0, 0)).isFalse();
            assertThat(state.usedCount()).isZero();
            assertThat(state.usedIdsFull()).isFalse();
            assertThat(state.nextExpected()).isZero();
            assertThat(state.highestAccepted()).isZero();
        }
    }

    @Test
    @DisplayName("a session begun is negotiated with numbers from 1; the one it supersedes joins the used ids")
    void beginSupersedes() {
        try (FixpSessionState state = FixpSessionState.inMemory()) {
            state.begin(1, 2);
            assertThat(state.status()).isEqualTo(Status.NEGOTIATED);
            assertThat(state.sessionIdHigh()).isEqualTo(1);
            assertThat(state.sessionIdLow()).isEqualTo(2);
            assertThat(state.nextExpected()).isEqualTo(1);
            assertThat(state.usedCount()).isZero();
            assertThat(state.isUsed(1, 2)).isTrue();
            state.nextExpected(8);
            state.highestAccepted(7);
            state.keepaliveMillis(500);
            state.status(Status.FINALIZED);

            state.begin(3, 4);
            assertThat(state.sessionIdHigh()).isEqualTo(3);
            assertThat(state.nextExpected()).isEqualTo(1);
            assertThat(state.highestAccepted()).isZero();
            assertThat(state.keepaliveMillis()).isZero();
            assertThat(state.usedCount()).isEqualTo(1);
            assertThat(state.isUsed(1, 2)).isTrue();
            assertThat(state.isUsed(3, 4)).isTrue();
            assertThat(state.isUsed(1, 4)).isFalse();
            assertThat(state.isUsed(3, 2)).isFalse();
        }
    }

    @Test
    @DisplayName("the end-of-day cut forgets the used ids, not the current session")
    void clearUsedIds() {
        try (FixpSessionState state = FixpSessionState.inMemory()) {
            state.begin(1, 2);
            state.begin(3, 4);
            state.clearUsedIds();
            assertThat(state.isUsed(1, 2)).isFalse();
            assertThat(state.isUsed(3, 4)).isTrue();
            assertThat(state.status()).isEqualTo(Status.NEGOTIATED);
        }
    }

    @Test
    @DisplayName("with the trading day's used ids full, a new session is refused and the current one kept")
    void usedIdsFull() {
        try (FixpSessionState state = FixpSessionState.inMemory()) {
            for (int id = 0; id <= FixpSessionState.MAX_USED_IDS; id++) {
                state.begin(id, id);
            }
            assertThat(state.usedIdsFull()).isTrue();
            assertThatThrownBy(() -> state.begin(-1, -1)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("1024 session ids");
            assertThat(state.sessionIdHigh()).isEqualTo(FixpSessionState.MAX_USED_IDS);
            assertThat(state.status()).isEqualTo(Status.NEGOTIATED);
            state.clearUsedIds();
            state.begin(-1, -1);
            assertThat(state.usedCount()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("reopened, the state has its session, numbers and used ids")
    void reopen() {
        Path file = dir.resolve("fixp/C/state.dat");
        try (FixpSessionState state = FixpSessionState.open(file)) {
            state.begin(1, 2);
            state.begin(3, 4);
            state.nextExpected(11);
            state.highestAccepted(10);
            state.keepaliveMillis(250);
        }
        try (FixpSessionState state = FixpSessionState.open(file)) {
            assertThat(state.status()).isEqualTo(Status.NEGOTIATED);
            assertThat(state.sessionIdHigh()).isEqualTo(3);
            assertThat(state.sessionIdLow()).isEqualTo(4);
            assertThat(state.nextExpected()).isEqualTo(11);
            assertThat(state.highestAccepted()).isEqualTo(10);
            assertThat(state.keepaliveMillis()).isEqualTo(250);
            assertThat(state.isUsed(1, 2)).isTrue();
            state.close();
            assertThatThrownBy(state::status).isInstanceOf(IndexOutOfBoundsException.class);
        }
    }

    @Test
    @DisplayName("a file that is not a state, or holds an unknown status, is refused; one that cannot open fails")
    void refusals() throws IOException {
        Path file = dir.resolve("state.dat");
        FixpSessionState.open(file).close();
        putInt(file, FixpSessionState.STATUS_OFFSET, 7);
        try (FixpSessionState state = FixpSessionState.open(file)) {
            assertThatThrownBy(state::status).isInstanceOf(IllegalStateException.class).hasMessageContaining("7");
        }
        putInt(file, FixpSessionState.VERSION_OFFSET, 2);
        assertThatThrownBy(() -> FixpSessionState.open(file)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version 1");
        Path blocker = dir.resolve("blocker");
        Files.write(blocker, new byte[] {1});
        assertThatThrownBy(() -> FixpSessionState.open(blocker.resolve("state.dat")))
                .isInstanceOf(UncheckedIOException.class);
    }

    private static void putInt(final Path file, final long offset, final int value) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.nativeOrder()).putInt(0, value), offset);
        }
    }
}
