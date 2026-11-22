/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [MarketStateAdminBroadcastConsumer] (T-0091 Phase C-5).
///
/// Exercises the full publish → tailer-poll → `MarketStateManager.open()` /
/// `.close()` chain over a real `AdminBroadcastChannel` (Chronicle Queue
/// in a `@TempDir`). Uses `drainNow()` rather than the daemon thread for
/// deterministic ordering.
class MarketStateAdminBroadcastConsumerTest {

    @Test
    @DisplayName("market state open record flips manager to open")
    void marketStateOpenRecordFlipsManagerToOpen(final @TempDir Path dir) {
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            MarketStateManager mgr = new MarketStateManager();
            assertThat(mgr.isOpen()).isFalse();

            publishMarketState(writer, AdminCommandType.MARKET_STATE_OPEN, true);

            var consumer = new MarketStateAdminBroadcastConsumer(reader, mgr);
            int drained = consumer.drainNow();

            assertThat(drained).isEqualTo(1);
            assertThat(mgr.isOpen()).isTrue();
        }
    }

    @Test
    @DisplayName("market state close record flips manager to closed")
    void marketStateCloseRecordFlipsManagerToClosed(final @TempDir Path dir) {
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            MarketStateManager mgr = new MarketStateManager();
            mgr.open();
            assertThat(mgr.isOpen()).isTrue();

            publishMarketState(writer, AdminCommandType.MARKET_STATE_CLOSE, false);

            var consumer = new MarketStateAdminBroadcastConsumer(reader, mgr);
            consumer.drainNow();

            assertThat(mgr.isOpen()).isFalse();
        }
    }

    @Test
    @DisplayName("multiple open close records apply in order")
    void multipleOpenCloseRecordsApplyInOrder(final @TempDir Path dir) {
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            MarketStateManager mgr = new MarketStateManager();

            publishMarketState(writer, AdminCommandType.MARKET_STATE_OPEN, true);
            publishMarketState(writer, AdminCommandType.MARKET_STATE_CLOSE, false);
            publishMarketState(writer, AdminCommandType.MARKET_STATE_OPEN, true);

            var consumer = new MarketStateAdminBroadcastConsumer(reader, mgr);
            int drained = consumer.drainNow();

            assertThat(drained).isEqualTo(3);
            // After OPEN → CLOSE → OPEN, market is open
            assertThat(mgr.isOpen()).isTrue();
        }
    }

    @Test
    @DisplayName("unrelated admin command does not change market state")
    void unrelatedAdminCommandDoesNotChangeMarketState(final @TempDir Path dir) {
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            MarketStateManager mgr = new MarketStateManager();
            assertThat(mgr.isOpen()).isFalse();

            // SUSPEND_PARTICIPANT (wire 10) is an unrelated session-direct admin
            // command — its presence on the channel should NOT touch the
            // market gate.
            byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
            int len = AdminBroadcastFrame.encode(
                    scratch,
                    (byte) AdminCommandType.SUSPEND_PARTICIPANT.wireValue(),
                    1L, 0L, "tester", List.of("VENUE_OPERATOR"), "unrelated",
                    List.of(new AdminBroadcastFrame.Entry(
                            "TESTOE1",
                            AdminBroadcastFrame.TypeTag.STRING,
                            AdminBroadcastFrame.encodeString("suspend"))));
            writer.publish(scratch, 0, len);

            var consumer = new MarketStateAdminBroadcastConsumer(reader, mgr);
            int drained = consumer.drainNow();

            assertThat(drained).isEqualTo(1);
            assertThat(mgr.isOpen()).isFalse();
        }
    }

    @Test
    @DisplayName("daemon thread applies records asynchronously")
    void daemonThreadAppliesRecordsAsynchronously(final @TempDir Path dir) throws Exception {
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {

            MarketStateManager mgr = new MarketStateManager();
            var consumer = new MarketStateAdminBroadcastConsumer(
                    reader, mgr, /*parkNanosOnIdle*/ 1_000_000L, "test-consumer");
            consumer.start();
            try {
                publishMarketState(writer, AdminCommandType.MARKET_STATE_OPEN, true);

                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while (!mgr.isOpen() && System.nanoTime() < deadline) {
                    java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
                }
                assertThat(mgr.isOpen()).isTrue();
            } finally {
                consumer.stop();
            }
        }
    }

    @Test
    @DisplayName("start stop are idempotent")
    void startStopAreIdempotent(final @TempDir Path dir) {
        try (AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {
            var consumer = new MarketStateAdminBroadcastConsumer(
                    reader, new MarketStateManager());
            consumer.start();
            consumer.start(); // second call no-ops
            consumer.stop();
            consumer.stop();  // second call no-ops
        }
    }

    private static void publishMarketState(
            final AdminBroadcastChannel channel, final AdminCommandType cmd, final boolean open) {
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(
                scratch,
                (byte) cmd.wireValue(),
                System.nanoTime(),
                System.currentTimeMillis() * 1_000_000L,
                "scheduler",
                List.of("VENUE_OPERATOR"),
                cmd.name(),
                List.of(new AdminBroadcastFrame.Entry(
                        "market.state",
                        AdminBroadcastFrame.TypeTag.BOOLEAN,
                        AdminBroadcastFrame.encodeBoolean(open))));
        channel.publish(scratch, 0, len);
    }
}
