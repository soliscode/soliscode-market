/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.features.ExecInstFlags;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: a pending request as the context log records it ([MutableOrderContext#recordedRequest])
/// and as a recovered context takes it back ([MutableOrderContext#restoreRequest]), for a cancel and
/// a replace, with the order's peg and `ExecInst` values as entered or overridden; and the
/// [OrderContextStore] cases of an order released and a `ClOrdID` replayed that the other tests leave out.
@Tag("unit")
class OrderContextRequestRecordTest {

    private static final long ORDER_ID = (1L << 48) | 5L;
    private static final byte MID = PegType.MID_PEG.wireValue();
    private static final byte LAST = PegType.LAST_PEG.wireValue();

    // ------------------------------------------------------- recordedRequest

    @Test
    @DisplayName("an order with no request pending records none")
    void anOrderWithNoRequestRecordsNone() {
        assertThat(order().recordedRequest()).isNull();
    }

    @Test
    @DisplayName("a cancel of an order as entered records its entered peg and ExecInst as what to put back")
    void aCancelRecordsTheEnteredValues() {
        MutableOrderContext ctx = order();
        ctx.beginRequest(false, "CXL-1");

        MutableOrderContext.PendingRequest r = ctx.recordedRequest();

        assertThat(r).isNotNull();
        assertThat(r.cancelReplace()).isFalse();
        assertThat(r.priorPegOverridden()).isTrue();
        assertThat(r.priorPegType()).isEqualTo(MID);
        assertThat(r.priorPegOffset()).isEqualTo(2);
        assertThat(r.priorPegLimitPrice()).isEqualTo(900L);
        assertThat(r.priorExecInstOverridden()).isTrue();
        assertThat(r.priorExecInst()).isEqualTo(ExecInstFlags.AON);
        assertThat(r.replacement()).isNull();
    }

    @Test
    @DisplayName("a replace records the overridden values to put back and the applied values in its terms")
    void aReplaceRecordsTheOverriddenAndTheAppliedValues() {
        MutableOrderContext ctx = order();
        ctx.updatePegParams(LAST, 4, 800L);        // an earlier replace's
        ctx.updateExecInst(ExecInstFlags.DNI);
        ctx.beginRequest(true, "RPL-1", true, 10L, false, -1L, terms("RPL-1"));
        ctx.updatePegParams(MID, 7, 700L);         // what this request applies
        ctx.updateExecInst(ExecInstFlags.DNR);

        MutableOrderContext.PendingRequest r = ctx.recordedRequest();

        assertThat(r).isNotNull();
        assertThat(r.priorPegType()).isEqualTo(LAST);
        assertThat(r.priorPegOffset()).isEqualTo(4);
        assertThat(r.priorPegLimitPrice()).isEqualTo(800L);
        assertThat(r.priorExecInst()).isEqualTo(ExecInstFlags.DNI);
        assertThat(r.sessionExposureChanged()).isTrue();
        assertThat(r.priorSessionNotional()).isEqualTo(10L);
        OrderContext applied = r.replacement();
        assertThat(applied).isNotNull();
        assertThat(applied.clOrdId()).isEqualTo("RPL-1");
        assertThat(applied.quantity()).isEqualTo(150L);
        assertThat(applied.pegType()).isEqualTo(MID);
        assertThat(applied.pegOffset()).isEqualTo(7);
        assertThat(applied.pegLimitPrice()).isEqualTo(700L);
        assertThat(applied.execInst()).isEqualTo(ExecInstFlags.DNR);
    }

    // -------------------------------------------------------- restoreRequest

    @Test
    @DisplayName("a recovered replace applies its terms' peg and ExecInst and marks the order pending replace")
    void aRecoveredReplaceAppliesItsTerms() {
        MutableOrderContext source = order();
        source.beginRequest(true, "RPL-1", false, -1L, false, -1L, terms("RPL-1"));
        source.updatePegParams(MID, 7, 700L);
        source.updateExecInst(ExecInstFlags.DNR);
        MutableOrderContext.PendingRequest recorded = source.recordedRequest();
        assertThat(recorded).isNotNull();

        MutableOrderContext recovered = order();
        recovered.restoreRequest(recorded);

        assertThat(recovered.isPendingReplace()).isTrue();
        assertThat(recovered.isCancelRequested()).isFalse();
        assertThat(recovered.pegOffset()).isEqualTo(7);
        assertThat(recovered.pegLimitPrice()).isEqualTo(700L);
        assertThat(recovered.execInst()).isEqualTo(ExecInstFlags.DNR);
        assertThat(recovered.prevClOrdId()).as("not renamed yet").isNull();
    }

    @Test
    @DisplayName("a recovered replace without terms leaves the order's values")
    void aRecoveredReplaceWithoutTermsLeavesTheValues() {
        MutableOrderContext recovered = order();
        recovered.restoreRequest(request(true, "RPL-1", "ORD-5", true, LAST, ExecInstFlags.DNI));

        assertThat(recovered.isPendingReplace()).isTrue();
        assertThat(recovered.pegType()).isEqualTo(MID);
        assertThat(recovered.execInst()).isEqualTo(ExecInstFlags.AON);
    }

    @Test
    @DisplayName("a recovered cancel puts back the recorded values and links an order already renamed")
    void aRecoveredCancelPutsBackTheRecordedValues() {
        MutableOrderContext recovered = order();
        recovered.updatePegParams(LAST, 1, 1L);
        recovered.updateExecInst(ExecInstFlags.DNR);
        recovered.updateClOrdId("CXL-1"); // a spare's snapshot is taken after the rename

        recovered.restoreRequest(request(false, "CXL-1", "ORD-5", true, MID, ExecInstFlags.AON));

        assertThat(recovered.isCancelRequested()).isTrue();
        assertThat(recovered.isPendingReplace()).isFalse();
        assertThat(recovered.pegType()).isEqualTo(MID);
        assertThat(recovered.execInst()).isEqualTo(ExecInstFlags.AON);
        assertThat(recovered.prevClOrdId()).isEqualTo("ORD-5");
    }

    @Test
    @DisplayName("a recovered cancel with nothing overridden leaves the order's values")
    void aRecoveredCancelWithNothingOverriddenLeavesTheValues() {
        MutableOrderContext recovered = order();
        recovered.updatePegParams(LAST, 1, 1L);
        recovered.updateExecInst(ExecInstFlags.DNR);

        recovered.restoreRequest(request(false, "CXL-1", "ORD-5", false, MID, ExecInstFlags.AON));

        assertThat(recovered.pegType()).isEqualTo(LAST);
        assertThat(recovered.execInst()).isEqualTo(ExecInstFlags.DNR);
    }

    @Test
    @DisplayName("a request whose ClOrdID is the order's own links no earlier ClOrdID")
    void aRequestNamedAsTheOrderLinksNothing() {
        MutableOrderContext recovered = order();
        recovered.restoreRequest(request(false, "ORD-5", "ORD-5", false, MID, ExecInstFlags.AON));

        assertThat(recovered.prevClOrdId()).isNull();
    }

    // --------------------------------------------------------- the store

    @Test
    @DisplayName("an order removed before its retention ends is skipped, and one with no ClOrdID retires none")
    void anOrderRemovedBeforeItsRetentionEndsIsSkipped() {
        OrderContextStore store = new OrderContextStore();
        store.retention(0L, 100, 0L, 100);
        MutableOrderContext removed = order();
        store.put(removed);
        store.closed(removed, 1_000L);
        store.remove(ORDER_ID);
        MutableOrderContext unnamed = new MutableOrderContext(new OrderContext(ORDER_ID + 1, "", 1, 1, 0, 0, 0,
                10_000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null);
        store.put(unnamed);
        store.closed(unnamed, 1_000L);

        assertThat(store.expire(2_000L)).as("only the order still held").isEqualTo(1);
        assertThat(store.get(ORDER_ID + 1)).isNull();
    }

    @Test
    @DisplayName("a ClOrdID replayed for an unknown order changes nothing, and an empty one is not indexed")
    void aClOrdIdReplayedForAnUnknownOrderChangesNothing() {
        OrderContextStore store = new OrderContextStore();
        store.updateClOrdIdDirect(ORDER_ID, "NEW-1");
        assertThat(store.getOrderIdByClOrdId("NEW-1")).isNegative();

        store.put(order());
        store.updateClOrdIdDirect(ORDER_ID, "");
        assertThat(store.getOrderIdByClOrdId("ORD-5")).as("the old id is let go").isNegative();
        assertThat(store.getOrderIdByClOrdId("")).isNegative();

        store.updateClOrdIdDirect(ORDER_ID, "NEW-2");
        assertThat(store.getOrderIdByClOrdId("NEW-2")).isEqualTo(ORDER_ID);
    }

    // --------------------------------------------------------------- helpers

    /// A mid-peg order (offset 2, limit 900) entered with AON.
    private static MutableOrderContext order() {
        return new MutableOrderContext(new OrderContext(ORDER_ID, "ORD-5", 1, 1, 0, 0, 0, 10_000L, 100L, 0L, 0L,
                0, 0, 0L, 0L, null, 0L, MID, 2, 900L, ExecInstFlags.AON), "AAPL", null);
    }

    private static OrderContext terms(final String clOrdId) {
        return new OrderContext(ORDER_ID, clOrdId, 1, 1, 0, 0, 0, 10_000L, 150L, 0L, 0L, 0, 0, 0L, 0L, null, 0L,
                MID, 2, 900L, ExecInstFlags.AON);
    }

    private static MutableOrderContext.PendingRequest request(final boolean cancelReplace, final String requestId,
            final String priorId, final boolean overridden, final byte pegType, final int execInst) {
        return new MutableOrderContext.PendingRequest(cancelReplace, requestId, priorId, null,
                overridden, pegType, 3, 300L, overridden, execInst, false, -1L, false, -1L, null);
    }
}
