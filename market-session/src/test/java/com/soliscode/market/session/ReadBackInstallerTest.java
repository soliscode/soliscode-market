/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.TimeInForce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0513 (ADR 056, section 4, step 4) — the state that a gateway builds from a replica's answer:
/// a context for each open order from its client block (terms, account, sender, both `ClOrdID`s,
/// quantities, the fills' value, whether it is suspended), the `ClOrdID` index with the used
/// ones, each session's open exposure and resting-order counts, the good-till-date orders and the
/// highest session number. An order of an instrument that the gateway does not know stops it.
@Tag("unit")
class ReadBackInstallerTest {

    private static final int SESSION = 7;
    private static final int FIRM = 3;
    private static final int INSTRUMENT = 1;
    private static final String SYMBOL = "AAPL";
    private static final long RETENTION = 5_000L;
    private static final long NOW = 1_000_000L;

    private final OrderContextStore store = new OrderContextStore();
    private final OpenOrderTrackers exposure = new OpenOrderTrackers(0L);
    private final RestingOrderCounts resting = new RestingOrderCounts(0, 0, 0);
    private final ReadBackInstaller installer = new ReadBackInstaller(store, exposure, resting,
            id -> id == INSTRUMENT ? SYMBOL : null);

    @Test
    @DisplayName("an open order is built from its block: terms, account, sender, both ClOrdIDs, quantities "
            + "and the average price of its fills")
    void anOpenOrderIsBuiltFromItsBlock() {
        long orderId = orderId(SESSION, 11L);
        // 40 filled for a value of 40 x 101.0000: the average price is 101.0000.
        installer.order(block(ClientBlock.TYPE_REPLACE, order(orderId, "CL-1", TimeInForce.DAY.wireValue()), 250L),
                false, 60L, 40L, 40L * 101_0000L, "CL-2", "CL-1");

        MutableOrderContext ctx = store.get(orderId);
        assertThat(ctx).isNotNull();
        assertThat(ctx.orderId()).isEqualTo(orderId);
        assertThat(ctx.instrumentId()).isEqualTo(INSTRUMENT);
        assertThat(ctx.symbol()).isEqualTo(SYMBOL);
        assertThat(ctx.account()).isEqualTo("ACC-1");
        assertThat(ctx.senderCompID()).isEqualTo("SENDER");
        assertThat(ctx.clOrdId()).as("the ClOrdID now, not the block's").isEqualTo("CL-2");
        assertThat(ctx.prevClOrdId()).isEqualTo("CL-1");
        assertThat(ctx.cumQty()).isEqualTo(40L);
        assertThat(ctx.leavesQty()).isEqualTo(60L);
        assertThat(ctx.averagePrice()).isEqualTo(101_0000L);
        assertThat(ctx.isSuspended()).isFalse();
        assertThat(ctx.isPendingReplace()).as("no request is pending on an order read back").isFalse();
        assertThat(ctx.closedStatus()).isEqualTo((char) 0);

        assertThat(store.lookupByClOrdId("CL-2")).isEqualTo(orderId);
        assertThat(exposure.exposureOf(SESSION)).isEqualTo(250L);
        assertThat(resting.countOfSession(SESSION)).isEqualTo(1);
        assertThat(resting.countOfFirm(FIRM)).isEqualTo(1);
        assertThat(resting.total()).isEqualTo(1);
        assertThat(installer.orders()).isEqualTo(1);
        assertThat(installer.suspended()).isZero();
        assertThat(installer.clashes()).isZero();
        assertThat(installer.goodTillDate()).isEmpty();
        assertThat(installer.highestSession()).isEqualTo(SESSION);
    }

    @Test
    @DisplayName("a suspended order is suspended, is not counted in the session's exposure, and is counted in its "
            + "session's resting orders as the live path counts it (T-0584)")
    void aSuspendedOrderIsNotCounted() {
        long orderId = orderId(SESSION, 12L);
        installer.order(block(ClientBlock.TYPE_SUSPENDED, order(orderId, "CL-S", TimeInForce.DAY.wireValue()), 250L),
                true, 100L, 0L, 0L, "CL-S", "");

        MutableOrderContext ctx = store.get(orderId);
        assertThat(ctx).isNotNull();
        assertThat(ctx.isSuspended()).isTrue();
        assertThat(ctx.prevClOrdId()).as("an empty previous ClOrdID is none").isNull();
        assertThat(ctx.averagePrice()).isZero();
        assertThat(store.lookupByClOrdId("CL-S")).isEqualTo(orderId);
        assertThat(exposure.exposureOf(SESSION)).isZero();
        assertThat(exposure.ordersTracked()).isZero();
        assertThat(resting.total()).as("counted in its session, as when it was accepted").isEqualTo(1);
        assertThat(installer.orders()).isEqualTo(1);
        assertThat(installer.suspended()).isEqualTo(1);
    }

    @Test
    @DisplayName("an order for which nothing was counted is in the resting orders but not in the exposure")
    void anOrderWithNothingCountedHasNoExposure() {
        long orderId = orderId(SESSION, 13L);
        installer.order(block(ClientBlock.TYPE_ORDER, order(orderId, "CL-0", TimeInForce.DAY.wireValue()), 0L),
                false, 100L, 0L, 0L, "CL-0", "");

        assertThat(exposure.ordersTracked()).isZero();
        assertThat(exposure.notionalOf(orderId)).isEqualTo(-1L);
        assertThat(resting.countOfSession(SESSION)).isEqualTo(1);
    }

    @Test
    @DisplayName("good-till-date orders are given for the expiry monitor, and the highest session number is kept")
    void goodTillDateOrdersAndTheHighestSession() {
        assertThat(installer.highestSession()).as("no order yet").isZero();
        long gtd = orderId(9, 21L);
        long day = orderId(4, 22L);
        installer.order(block(ClientBlock.TYPE_ORDER, order(gtd, "CL-GTD", TimeInForce.GTD.wireValue()), 10L), false,
                100L, 0L, 0L, "CL-GTD", "");
        installer.order(block(ClientBlock.TYPE_ORDER, order(day, "CL-DAY", TimeInForce.DAY.wireValue()), 10L), false,
                100L, 0L, 0L, "CL-DAY", "");

        assertThat(installer.goodTillDate()).extracting(MutableOrderContext::orderId).containsExactly(gtd);
        assertThat(installer.goodTillDate().get(0)).isSameAs(store.get(gtd));
        assertThat(installer.highestSession()).as("the highest, not the last").isEqualTo(9);
        assertThat(exposure.exposureOf(9)).isEqualTo(10L);
        assertThat(exposure.exposureOf(4)).isEqualTo(10L);
    }

    @Test
    @DisplayName("an order of an instrument that the gateway does not know stops the read-back, and nothing "
            + "of it is stored")
    void anUnknownInstrumentIsRefused() {
        long orderId = orderId(SESSION, 31L);
        OrderContext unknown = new OrderContext(orderId, "CL-X", 99, SESSION, 1, 2, TimeInForce.DAY.wireValue(),
                100_0000L, 100L, 0L, 0L, 1, FIRM, 0L, 5L, null, 0L, (byte) 0, 0, 0L, 0);

        assertThatThrownBy(() -> installer.order(block(ClientBlock.TYPE_ORDER, unknown, 10L), false, 100L, 0L, 0L,
                "CL-X", "")).isInstanceOf(IllegalStateException.class).hasMessageContaining("99")
                .hasMessageContaining(String.valueOf(orderId));

        assertThat(store.get(orderId)).isNull();
        assertThat(installer.orders()).isZero();
        assertThat(resting.total()).isZero();
    }

    @Test
    @DisplayName("two orders with one ClOrdID are both built, and the clash is counted")
    void aClashIsCountedAndBothAreStored() {
        long first = orderId(SESSION, 41L);
        long second = orderId(SESSION, 42L);
        installer.order(block(ClientBlock.TYPE_ORDER, order(first, "CL-SAME", TimeInForce.DAY.wireValue()), 10L),
                false, 100L, 0L, 0L, "CL-SAME", "");
        assertThat(installer.clashes()).isZero();
        installer.order(block(ClientBlock.TYPE_ORDER, order(second, "CL-SAME", TimeInForce.DAY.wireValue()), 10L),
                false, 100L, 0L, 0L, "CL-SAME", "");

        assertThat(installer.clashes()).isEqualTo(1);
        assertThat(store.get(first)).isNotNull();
        assertThat(store.get(second)).isNotNull();
        assertThat(store.lookupByClOrdId("CL-SAME")).as("the index names the later one").isEqualTo(second);
        assertThat(installer.orders()).isEqualTo(2);
    }

    @Test
    @DisplayName("the same order given twice is no clash")
    void theSameOrderTwiceIsNoClash() {
        long orderId = orderId(SESSION, 43L);
        ClientBlock.Order block = block(ClientBlock.TYPE_ORDER, order(orderId, "CL-R", TimeInForce.DAY.wireValue()),
                10L);
        installer.order(block, false, 100L, 0L, 0L, "CL-R", "");
        installer.order(block, false, 100L, 0L, 0L, "CL-R", "");

        assertThat(installer.clashes()).isZero();
        assertThat(exposure.exposureOf(SESSION)).as("counted once").isEqualTo(10L);
        assertThat(resting.total()).isEqualTo(1);
    }

    @Test
    @DisplayName("a used ClOrdID that is an open order's current one is skipped; any other is refused as used "
            + "until the ClOrdID retention ends")
    void aUsedClOrdIdIsKeptForTheRetention() {
        store.retention(1_000L, 10, RETENTION, 100);
        long orderId = orderId(SESSION, 51L);
        installer.order(block(ClientBlock.TYPE_REPLACE, order(orderId, "CL-A", TimeInForce.DAY.wireValue()), 10L),
                false, 100L, 0L, 0L, "CL-B", "CL-A");

        installer.usedClOrdId("CL-B", orderId, NOW);
        assertThat(installer.usedClOrdIds()).as("the open order's current one is in the index already").isZero();
        assertThat(store.retiredClOrdIds()).isZero();

        installer.usedClOrdId("CL-A", orderId, NOW);
        installer.usedClOrdId("CL-GONE", orderId(SESSION, 50L), NOW);
        assertThat(installer.usedClOrdIds()).isEqualTo(2);
        assertThat(store.isClOrdIdUsed("CL-A")).isTrue();
        assertThat(store.isClOrdIdUsed("CL-GONE")).isTrue();
        assertThat(store.lookupByClOrdId("CL-GONE")).isEqualTo(orderId(SESSION, 50L));

        store.expire(NOW + RETENTION - 1L);
        assertThat(store.isClOrdIdUsed("CL-A")).as("within the retention").isTrue();
        store.expire(NOW + RETENTION);
        assertThat(store.isClOrdIdUsed("CL-A")).as("released").isFalse();
        assertThat(store.isClOrdIdUsed("CL-GONE")).isFalse();
        assertThat(store.isClOrdIdUsed("CL-B")).as("the open order's stays").isTrue();
        assertThat(store.get(orderId)).isNotNull();
    }

    @Test
    @DisplayName("a context made for a report holds the record's ClOrdIDs and quantities and is not stored; "
            + "a negative value of fills gives no average price")
    void aContextOfARecordIsNotStored() {
        long orderId = orderId(SESSION, 61L);
        ClientBlock.Order block = block(ClientBlock.TYPE_ORDER, order(orderId, "CL-1", TimeInForce.DAY.wireValue()),
                10L);

        MutableOrderContext negative = ReadBackInstaller.contextOf(block, SYMBOL, 70L, 30L, -30L * 5_0000L, "CL-1",
                "");
        assertThat(negative.cumQty()).isEqualTo(30L);
        assertThat(negative.leavesQty()).isEqualTo(70L);
        assertThat(negative.cumNotionalHi()).as("the value's sign is carried into the high half").isEqualTo(-1L);
        assertThat(negative.cumNotionalLo()).isEqualTo(-30L * 5_0000L);
        assertThat(negative.averagePrice()).isZero();
        assertThat(negative.prevClOrdId()).isNull();
        assertThat(negative.clOrdId()).isEqualTo("CL-1");

        MutableOrderContext replaced = ReadBackInstaller.contextOf(block, SYMBOL, 70L, 30L, 30L * 5_0000L, "CL-3",
                "CL-2");
        assertThat(replaced.clOrdId()).isEqualTo("CL-3");
        assertThat(replaced.prevClOrdId()).isEqualTo("CL-2");
        assertThat(replaced.cumNotionalHi()).isZero();
        assertThat(replaced.averagePrice()).isEqualTo(5_0000L);
        assertThat(store.get(orderId)).isNull();
    }

    @Test
    @DisplayName("a gateway that tracks neither exposure nor resting orders still builds its orders")
    void noTrackersAreNeeded() {
        ReadBackInstaller bare = new ReadBackInstaller(store, null, null, id -> SYMBOL);
        long orderId = orderId(SESSION, 71L);
        bare.order(block(ClientBlock.TYPE_ORDER, order(orderId, "CL-N", TimeInForce.DAY.wireValue()), 10L), false,
                100L, 0L, 0L, "CL-N", "");

        assertThat(store.get(orderId)).isNotNull();
        assertThat(bare.orders()).isEqualTo(1);
    }

    @Test
    @DisplayName("T-0584: with the firm tracker set, each open order's firmCounted is installed, suspended ones too")
    void theFirmTrackerIsSeededFromFirmCounted() {
        FirmOpenOrderTracker firms = new FirmOpenOrderTracker(Map.of(FIRM, 1L));
        installer.firmExposure(firms);
        long open = orderId(SESSION, 81L);
        long suspendedOrder = orderId(SESSION, 82L);
        long uncounted = orderId(SESSION, 83L);

        installer.order(block(ClientBlock.TYPE_ORDER, order(open, "CL-O", TimeInForce.DAY.wireValue()), 10L, 700L,
                true), false, 100L, 0L, 0L, "CL-O", "");
        installer.order(block(ClientBlock.TYPE_SUSPENDED, order(suspendedOrder, "CL-S",
                TimeInForce.DAY.wireValue()), 10L, 300L, false), true, 100L, 0L, 0L, "CL-S", "");
        installer.order(block(ClientBlock.TYPE_ORDER, order(uncounted, "CL-U", TimeInForce.DAY.wireValue()), 10L, 0L,
                false), false, 100L, 0L, 0L, "CL-U", "");

        assertThat(firms.notionalOf(open)).isEqualTo(700L);
        assertThat(firms.notionalOf(suspendedOrder)).as("the live path counts a suspended order").isEqualTo(300L);
        assertThat(firms.notionalOf(uncounted)).as("no firm-wide limit counted it").isEqualTo(-1L);
        assertThat(firms.exposureOf(FIRM)).as("over the tracker's limit: open already").isEqualTo(1_000L);
    }

    @Test
    @DisplayName("T-0584: a suspended order is installed in its session's resting orders, and in its firm's only "
            + "when its block says the firm counted it")
    void aSuspendedOrderWithRestingCountedIsCounted() {
        long counted = orderId(SESSION, 91L);
        long notCounted = orderId(SESSION, 92L);

        installer.order(block(ClientBlock.TYPE_SUSPENDED, order(counted, "CL-RC", TimeInForce.DAY.wireValue()), 250L,
                0L, true), true, 100L, 0L, 0L, "CL-RC", "");
        installer.order(block(ClientBlock.TYPE_SUSPENDED, order(notCounted, "CL-RN", TimeInForce.DAY.wireValue()),
                250L, 0L, false), true, 100L, 0L, 0L, "CL-RN", "");

        assertThat(resting.countedForFirm(counted)).isTrue();
        assertThat(resting.countedForFirm(notCounted)).isFalse();
        assertThat(resting.countOfSession(SESSION)).isEqualTo(2);
        assertThat(resting.countOfFirm(FIRM)).isEqualTo(1);
        assertThat(resting.total()).isEqualTo(2);
        assertThat(exposure.ordersTracked()).as("a suspended order's session exposure is not counted").isZero();
        assertThat(installer.suspended()).isEqualTo(2);
    }

    @Test
    @DisplayName("T-0584: without the firm tracker set, firmCounted is read and nothing else changes")
    void withoutTheFirmTrackerNothingIsSeeded() {
        long orderId = orderId(SESSION, 95L);
        installer.order(block(ClientBlock.TYPE_ORDER, order(orderId, "CL-F", TimeInForce.DAY.wireValue()), 10L, 700L,
                true), false, 100L, 0L, 0L, "CL-F", "");

        assertThat(store.get(orderId)).isNotNull();
        assertThat(resting.countOfFirm(FIRM)).isEqualTo(1);
        assertThat(exposure.exposureOf(SESSION)).isEqualTo(10L);
    }

    private static ClientBlock.Order block(final int type, final OrderContext order, final long counted,
            final long firmCounted, final boolean restingCounted) {
        ClientBlock block = new ClientBlock();
        assertThat(block.encode(type, order, "ACC-1", "SENDER", null)).isTrue();
        block.counted(counted);
        block.firmCounts(firmCounted, restingCounted, NotionalBasis.DEFAULT);
        return ClientBlock.decode(block.bytes(), 0, block.length());
    }

    private static long orderId(final int session, final long count) {
        return ((long) session << 48) | count;
    }

    private static OrderContext order(final long orderId, final String clOrdId, final int timeInForce) {
        boolean gtd = timeInForce == TimeInForce.GTD.wireValue();
        return new OrderContext(orderId, clOrdId, INSTRUMENT, (int) (orderId >>> 48), 1, 2, timeInForce, 100_0000L,
                100L, 0L, 0L, 1, FIRM, gtd ? 1_800_000_000_000L : 0L, 5L, gtd ? "20270115" : null, 0L, (byte) 0, 0,
                0L, 0);
    }

    private static ClientBlock.Order block(final int type, final OrderContext order, final long counted) {
        return block(type, order, "ACC-1", counted);
    }

    private static ClientBlock.Order block(final int type, final OrderContext order, final @Nullable String account,
            final long counted) {
        ClientBlock block = new ClientBlock();
        assertThat(block.encode(type, order, account, "SENDER", null)).isTrue();
        block.counted(counted);
        return ClientBlock.decode(block.bytes(), 0, block.length());
    }
}
