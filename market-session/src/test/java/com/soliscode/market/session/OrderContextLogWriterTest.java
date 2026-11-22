/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderContextLogWriterTest {

    @TempDir Path tempDir;

    private OrderContextLogWriter writer;
    private OrderContextStore store;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        writer = new OrderContextLogWriter(tempDir.resolve("ocl").toString());
        store = new OrderContextStore();
    }

    @AfterEach
    void tearDown() {
        writer.close();
    }

    @Test
    @DisplayName("append put and replay into restores single context")
    void appendPutAndReplayIntoRestoresSingleContext() {
        MutableOrderContext ctx = ctx(1L, "C-001", 5, 1, 0, 2, 0,
                10_0000L, 100L, 0L, 0L, 1, 2, 0L, null, 0L);
        writer.appendPut(ctx);
        writer.close();

        writer = new OrderContextLogWriter(tempDir.resolve("ocl").toString());
        writer.replayInto(store);

        MutableOrderContext restored = Objects.requireNonNull(store.get(1L));
        assertThat(restored.orderId()).isEqualTo(1L);
        assertThat(restored.clOrdId()).isEqualTo("C-001");
        assertThat(restored.instrumentId()).isEqualTo(5);
        assertThat(restored.price()).isEqualTo(10_0000L);
        assertThat(restored.quantity()).isEqualTo(100L);
    }

    @Test
    @DisplayName("append remove and replay into removes context")
    void appendRemoveAndReplayIntoRemovesContext() {
        MutableOrderContext ctx = ctx(2L, "C-002", 1, 1, 0, 2, 0,
                20_0000L, 50L, 0L, 0L, 1, 2, 0L, null, 0L);
        writer.appendPut(ctx);
        writer.appendRemove(2L);
        writer.close();

        writer = new OrderContextLogWriter(tempDir.resolve("ocl").toString());
        writer.replayInto(store);

        assertThat(store.get(2L)).isNull();
    }

    @Test
    @DisplayName("append update cl ord id and replay into updates cl ord id")
    void appendUpdateClOrdIdAndReplayIntoUpdatesClOrdId() {
        MutableOrderContext ctx = ctx(3L, "C-003", 1, 1, 0, 2, 0,
                10_0000L, 75L, 0L, 0L, 0, 0, 0L, null, 0L);
        writer.appendPut(ctx);
        writer.appendUpdateClOrdId(3L, "C-003-CANCEL");
        writer.close();

        writer = new OrderContextLogWriter(tempDir.resolve("ocl").toString());
        writer.replayInto(store);

        MutableOrderContext restored = Objects.requireNonNull(store.get(3L));
        assertThat(restored.clOrdId()).isEqualTo("C-003-CANCEL");
    }

    @Test
    @DisplayName("replay into empty log is no op")
    void replayIntoEmptyLogIsNoOp() {
        // Write and immediately close without appending anything
        writer.close();
        writer = new OrderContextLogWriter(tempDir.resolve("ocl").toString());
        writer.replayInto(store);

        // Store remains empty
        assertThat(store.snapshotOpenOrderCount(1)).isEqualTo(0);
    }

    @Test
    @DisplayName("append put multiple replay restores all")
    void appendPutMultipleReplayRestoresAll() {
        for (int i = 1; i <= 5; i++) {
            writer.appendPut(ctx((long) i, "C-00" + i, i, 1, 0, 2, 0,
                    10_0000L * i, 100L, 0L, 0L, 0, 0, 0L, null, 0L));
        }
        writer.close();

        writer = new OrderContextLogWriter(tempDir.resolve("ocl").toString());
        writer.replayInto(store);

        for (int i = 1; i <= 5; i++) {
            assertThat(store.get((long) i)).isNotNull();
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static MutableOrderContext ctx(final long orderId, final String clOrdId,
            final int instrumentId, final int sessionId, final int side, final int orderType,
            final int tif, final long price, final long qty, final long displayQty, final long minQty,
            final int accountId, final int firmId, final long gtdExpireAt,
            final @Nullable String expireDate, final long stopPx) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, instrumentId, sessionId,
                side, orderType, tif, price, qty, displayQty, minQty,
                accountId, firmId, gtdExpireAt,
                System.nanoTime(), expireDate, stopPx, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", null);
    }
}
