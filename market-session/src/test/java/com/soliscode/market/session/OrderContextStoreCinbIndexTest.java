/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.features.ExecInstFlags;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0346 — the store's CINB index: [OrderContextStore#enumerateCinbByInstrument] gives the open
/// CINB orders of one instrument, whichever way an order took CINB, and none that has left the
/// store.
@Tag("unit")
class OrderContextStoreCinbIndexTest {

    private final OrderContextStore store = new OrderContextStore();

    @Test
    @DisplayName("only the instruments open cinb orders are given")
    void onlyTheInstrumentsOpenCinbOrdersAreGiven() {
        MutableOrderContext cinb = put(1L, 1, ExecInstFlags.CINB);
        put(2L, 1, ExecInstFlags.NONE);
        put(3L, 2, ExecInstFlags.CINB);
        MutableOrderContext filled = put(4L, 1, ExecInstFlags.CINB);
        filled.replaced(0L);

        assertThat(cinbOf(1)).containsExactly(cinb);
        assertThat(cinbOf(2)).extracting(MutableOrderContext::orderId).containsExactly(3L);
        assertThat(cinbOf(9)).isEmpty();
    }

    @Test
    @DisplayName("a removed or expired order is not given")
    void aRemovedOrExpiredOrderIsNotGiven() {
        put(1L, 1, ExecInstFlags.CINB);
        MutableOrderContext closed = put(2L, 1, ExecInstFlags.CINB);
        MutableOrderContext replica = new MutableOrderContext(context(3L, 1, ExecInstFlags.CINB), "S", null);
        store.putReplica(replica);
        assertThat(cinbOf(1)).hasSize(3);

        store.remove(1L);
        store.retention(1_000L, 100, 5_000L, 100);
        store.closed(closed, 10_000L);
        store.expire(11_000L);
        store.removeReplica(3L);

        assertThat(cinbOf(1)).isEmpty();
    }

    @Test
    @DisplayName("T-0451: an order reported cancelled is not given while its context is kept")
    void anOrderReportedCancelledIsNotGivenWhileItsContextIsKept() {
        MutableOrderContext open = put(1L, 1, ExecInstFlags.CINB);
        MutableOrderContext cancelled = put(2L, 1, ExecInstFlags.CINB);
        cancelled.setClosedStatus(MutableOrderContext.CLOSED_CANCELLED);
        store.closed(cancelled, 0L);

        assertThat(cinbOf(1)).containsExactly(open);
    }

    @Test
    @DisplayName("an order put again is given once as its new context")
    void anOrderPutAgainIsGivenOnceAsItsNewContext() {
        put(1L, 1, ExecInstFlags.CINB);
        MutableOrderContext again = put(1L, 1, ExecInstFlags.CINB);

        assertThat(cinbOf(1)).containsExactly(again);

        put(1L, 1, ExecInstFlags.NONE);
        assertThat(cinbOf(1)).as("put again without CINB").isEmpty();
    }

    @Test
    @DisplayName("a replace that adds cinb puts the order in the index")
    void aReplaceThatAddsCinbPutsTheOrderInTheIndex() {
        MutableOrderContext ctx = put(1L, 1, ExecInstFlags.NONE);
        assertThat(cinbOf(1)).isEmpty();

        ctx.updateExecInst(ExecInstFlags.CINB);
        store.execInstChanged(ctx);

        assertThat(cinbOf(1)).containsExactly(ctx);
    }

    @Test
    @DisplayName("a replace that drops cinb is not given until a refusal gives it back")
    void aReplaceThatDropsCinbIsNotGivenUntilARefusalGivesItBack() {
        MutableOrderContext ctx = put(1L, 1, ExecInstFlags.CINB);

        ctx.updateExecInst(ExecInstFlags.NONE);
        store.execInstChanged(ctx);
        assertThat(cinbOf(1)).isEmpty();

        // A refusal of the replace puts the earlier ExecInst back without telling the store.
        ctx.updateExecInst(ExecInstFlags.CINB);
        assertThat(cinbOf(1)).containsExactly(ctx);
    }

    @Test
    @DisplayName("an exec inst change of a context no longer stored is not indexed")
    void anExecInstChangeOfAContextNoLongerStoredIsNotIndexed() {
        MutableOrderContext ctx = put(1L, 1, ExecInstFlags.NONE);
        store.remove(1L);

        ctx.updateExecInst(ExecInstFlags.CINB);
        store.execInstChanged(ctx);

        assertThat(cinbOf(1)).isEmpty();
    }

    @Test
    @DisplayName("reset empties the index")
    void resetEmptiesTheIndex() {
        put(1L, 1, ExecInstFlags.CINB);

        store.reset();

        assertThat(cinbOf(1)).isEmpty();
    }

    private List<MutableOrderContext> cinbOf(final int instrumentId) {
        List<MutableOrderContext> given = new ArrayList<>();
        store.enumerateCinbByInstrument(instrumentId, given::add);
        return given;
    }

    private MutableOrderContext put(final long orderId, final int instrumentId, final int execInst) {
        MutableOrderContext ctx = new MutableOrderContext(context(orderId, instrumentId, execInst), "S", null);
        store.put(ctx);
        return ctx;
    }

    private static OrderContext context(final long orderId, final int instrumentId, final int execInst) {
        return new OrderContext(orderId, "C-" + orderId, instrumentId, 7, 0, 0, 0,
                10_000L, 100L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, execInst);
    }
}
