/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit coverage for `AdminBroadcastChannel` — verifies that records
/// written by one instance are readable by a concurrent reader over the
/// same Chronicle Queue directory. Feature 031 Phase 2.
@Tag("unit")
class AdminBroadcastChannelTest {

    @Test
    @DisplayName("writer and reader share records over shared directory")
    void writerAndReaderShareRecordsOverSharedDirectory(final @TempDir Path dir) {
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            byte[] payload = encode("risk.max-order-notional", 5_000_000L);
            writer.publish(payload, 0, payload.length);

            List<AdminBroadcastFrame.Decoded> received = new ArrayList<>();
            boolean gotOne = false;
            for (int i = 0; i < 200 && !gotOne; i++) {
                gotOne = reader.poll(received::add);
                if (!gotOne) {
                    LockSupport.parkNanos(5_000_000L);
                }
            }
            assertThat(received).hasSize(1);
            AdminBroadcastFrame.Decoded d = received.get(0);
            assertThat(d.entries()).hasSize(1);
            assertThat(d.entries().get(0).keyName()).isEqualTo("risk.max-order-notional");
            assertThat(d.entries().get(0).asLong()).isEqualTo(5_000_000L);
        }
    }

    @Test
    @DisplayName("reader tail from start replays prior writes")
    void readerTailFromStartReplaysPriorWrites(final @TempDir Path dir) {
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false)) {
            byte[] p1 = encode("k1", 1L);
            byte[] p2 = encode("k2", 2L);
            writer.publish(p1, 0, p1.length);
            writer.publish(p2, 0, p2.length);
        }

        try (AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            List<AdminBroadcastFrame.Decoded> got = new ArrayList<>();
            while (reader.poll(got::add)) {
                // drain
            }
            assertThat(got).hasSize(2);
            assertThat(got.get(0).entries().get(0).keyName()).isEqualTo("k1");
            assertThat(got.get(1).entries().get(0).keyName()).isEqualTo("k2");
        }
    }

    @Test
    @DisplayName("reader tail from end skips prior writes")
    void readerTailFromEndSkipsPriorWrites(final @TempDir Path dir) {
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false)) {
            byte[] p1 = encode("k1", 1L);
            writer.publish(p1, 0, p1.length);
        }

        try (AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), false)) {
            List<AdminBroadcastFrame.Decoded> got = new ArrayList<>();
            while (reader.poll(got::add)) {
                // drain
            }
            assertThat(got).isEmpty();
        }
    }

    @Test
    @DisplayName("empty poll returns false")
    void emptyPollReturnsFalse(final @TempDir Path dir) {
        try (AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            assertThat(reader.poll(d -> { })).isFalse();
        }
    }

    private static byte[] encode(final String keyName, final long value) {
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(
                scratch, (byte) 0x41, 1L, 0L,
                "test", List.of("VENUE_OPERATOR"), "unit test",
                List.of(new AdminBroadcastFrame.Entry(
                        keyName,
                        AdminBroadcastFrame.TypeTag.LONG,
                        AdminBroadcastFrame.encodeLong(value))));
        byte[] out = new byte[len];
        System.arraycopy(scratch, 0, out, 0, len);
        return out;
    }
}
