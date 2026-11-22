/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.features.ExecInstFlags;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0378 — an order's pending cancel or cancel/replace request survives a restart (the context
/// log) and reaches the spare (the session journal's codec), and its end, named by its `ClOrdID`,
/// ends only that request.
@Tag("unit")
class PendingRequestDurabilityTest {

    private static final long ORDER_ID = (3L << 48) | 7L;

    @TempDir
    Path tempDir;

    private static OrderContext terms(final String clOrdId, final long price, final long quantity,
                                      final int execInst) {
        return new OrderContext(ORDER_ID, clOrdId, 4, 3, 1, 2, 6, price, quantity, 10L, 5L, 8, 9,
                1_700_000_000_000L, 42L, "20261231", 0L, (byte) 0, 0, 0L, execInst);
    }

    private static MutableOrderContext order(final String clOrdId) {
        return new MutableOrderContext(terms(clOrdId, 1_000_000L, 100L, 0), "AAPL", "ACCT1", "CLIENT");
    }

    private static MutableOrderContext.PendingRequest replaceRequest() {
        return new MutableOrderContext.PendingRequest(true, "RPL-2", "RPL-1", "ORD-1",
                true, (byte) 3, -2, 990_000L, true, 4, true, 1_000_000L, true, 1_000_000L,
                terms("RPL-2", 2_000_000L, 50L, 16));
    }

    private static void assertRecovered(final MutableOrderContext.PendingRequest recovered) {
        assertThat(recovered.cancelReplace()).isTrue();
        assertThat(recovered.requestClOrdId()).isEqualTo("RPL-2");
        assertThat(recovered.priorClOrdId()).isEqualTo("RPL-1");
        assertThat(recovered.priorPrevClOrdId()).isEqualTo("ORD-1");
        assertThat(recovered.priorPegOverridden()).isTrue();
        assertThat(recovered.priorPegType()).isEqualTo((byte) 3);
        assertThat(recovered.priorPegOffset()).isEqualTo(-2);
        assertThat(recovered.priorPegLimitPrice()).isEqualTo(990_000L);
        assertThat(recovered.priorExecInstOverridden()).isTrue();
        assertThat(recovered.priorExecInst()).isEqualTo(4);
        assertThat(recovered.sessionExposureChanged()).as("no exposure to undo").isFalse();
        assertThat(recovered.priorSessionNotional()).isEqualTo(-1L);
        assertThat(recovered.firmExposureChanged()).isFalse();
        assertThat(recovered.priorFirmNotional()).isEqualTo(-1L);
        assertThat(recovered.replacement()).as("the terms, ExecInst included")
                .isEqualTo(terms("RPL-2", 2_000_000L, 50L, 16));
    }

    // ---------------------------------------------------------------- the journal's codec

    @Test
    @DisplayName("the codec carries a replace request and its terms")
    void theCodecCarriesAReplaceRequestAndItsTerms() {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[PendingRequestCodec.MAX_LENGTH + 16]);
        int length = PendingRequestCodec.encode(ORDER_ID, replaceRequest(), buffer, 16);

        PendingRequestCodec.Decoded decoded = PendingRequestCodec.decode(buffer, 16);

        assertThat(length).isPositive().isLessThanOrEqualTo(PendingRequestCodec.MAX_LENGTH);
        assertThat(decoded.orderId()).isEqualTo(ORDER_ID);
        assertRecovered(decoded.request());
    }

    @Test
    @DisplayName("the codec carries a cancel request with no previous ClOrdID and no terms")
    void theCodecCarriesACancelRequest() {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[PendingRequestCodec.MAX_LENGTH]);
        MutableOrderContext.PendingRequest cancel = PendingRequestCodec.recovered(false, "CXL-1", "ORD-1", null,
                false, (byte) 0, 0, 0L, false, 0, null);
        PendingRequestCodec.encode(ORDER_ID, cancel, buffer, 0);

        MutableOrderContext.PendingRequest decoded = PendingRequestCodec.decode(buffer, 0).request();

        assertThat(decoded.cancelReplace()).isFalse();
        assertThat(decoded.requestClOrdId()).isEqualTo("CXL-1");
        assertThat(decoded.priorClOrdId()).isEqualTo("ORD-1");
        assertThat(decoded.priorPrevClOrdId()).isNull();
        assertThat(decoded.replacement()).isNull();
    }

    @Test
    @DisplayName("the codec carries a request's end with its ClOrdID and whether it was refused")
    void theCodecCarriesARequestsEnd() {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[PendingRequestCodec.END_MAX_LENGTH]);
        int length = PendingRequestCodec.encodeEnd(ORDER_ID, "CXL-1", true, buffer, 0);

        assertThat(length).isEqualTo(8 + 2 + 5 + 1);
        assertThat(buffer.getLong(0)).isEqualTo(ORDER_ID);
        assertThat(OrderContextCodec.getString(buffer, 8)).isEqualTo("CXL-1");
        assertThat(PendingRequestCodec.endRefused(buffer, 0)).isTrue();
        PendingRequestCodec.encodeEnd(ORDER_ID, "CXL-1", false, buffer, 0);
        assertThat(PendingRequestCodec.endRefused(buffer, 0)).isFalse();
    }

    // ---------------------------------------------------------------- the context log

    private OrderContextStore replayed() {
        OrderContextStore store = new OrderContextStore();
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            log.replayInto(store);
        }
        return store;
    }

    @Test
    @DisplayName("a restart gives the order its pending replace, its flags and its terms")
    void aRestartGivesTheOrderItsPendingReplace() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            OrderContextStore store = new OrderContextStore();
            store.setLogWriter(log);
            MutableOrderContext ctx = order("RPL-1");
            store.put(ctx);
            log.appendRequest(ORDER_ID, replaceRequest());
            store.updateClOrdId(ORDER_ID, "RPL-2");
        }

        MutableOrderContext restored = Objects.requireNonNull(replayed().get(ORDER_ID));

        assertRecovered(Objects.requireNonNull(restored.pendingRequest()));
        assertThat(restored.isPendingReplace()).isTrue();
        assertThat(restored.isCancelRequested()).isFalse();
        assertThat(restored.clOrdId()).isEqualTo("RPL-2");
    }

    @Test
    @DisplayName("a restart gives the order its pending cancel, recorded by the store, and its flag")
    void aRestartGivesTheOrderItsPendingCancel() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            OrderContextStore store = new OrderContextStore();
            store.setLogWriter(log);
            MutableOrderContext ctx = order("ORD-1");
            store.put(ctx);
            ctx.beginRequest(false, "CXL-1");
            store.requestBegun(ctx);
            store.updateClOrdId(ORDER_ID, "CXL-1");
        }

        MutableOrderContext restored = Objects.requireNonNull(replayed().get(ORDER_ID));

        MutableOrderContext.PendingRequest pending = Objects.requireNonNull(restored.pendingRequest());
        assertThat(pending.cancelReplace()).isFalse();
        assertThat(pending.requestClOrdId()).isEqualTo("CXL-1");
        assertThat(pending.priorClOrdId()).isEqualTo("ORD-1");
        assertThat(restored.isCancelRequested()).isTrue();
        assertThat(restored.isPendingReplace()).isFalse();
    }

    @Test
    @DisplayName("a request's end leaves no request after a restart")
    void aRequestsEndLeavesNoRequestAfterARestart() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            OrderContextStore store = new OrderContextStore();
            store.setLogWriter(log);
            MutableOrderContext ctx = order("ORD-1");
            store.put(ctx);
            ctx.beginRequest(false, "CXL-1");
            store.requestBegun(ctx);
            store.updateClOrdId(ORDER_ID, "CXL-1");
            store.requestEnded(ORDER_ID, "CXL-1", false);
        }

        MutableOrderContext restored = Objects.requireNonNull(replayed().get(ORDER_ID));

        assertThat(restored.pendingRequest()).isNull();
        assertThat(restored.isCancelRequested()).isFalse();
    }

    /// The poller resolves RPL-1, the inbound thread accepts RPL-2 and records it, then the
    /// poller records RPL-1's end: RPL-2 must survive.
    @Test
    @DisplayName("the end of an earlier request recorded after the next one began leaves the next one")
    void theEndOfAnEarlierRequestLeavesTheNextOne() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            log.appendPut(order("RPL-1"));
            log.appendRequest(ORDER_ID, replaceRequest());
            log.appendRequestEnd(ORDER_ID, "RPL-1", false);
        }

        MutableOrderContext restored = Objects.requireNonNull(replayed().get(ORDER_ID));

        assertThat(Objects.requireNonNull(restored.pendingRequest()).requestClOrdId()).isEqualTo("RPL-2");
        assertThat(restored.isPendingReplace()).isTrue();
    }

    @Test
    @DisplayName("a request for an order no longer held is ignored on a restart")
    void aRequestForAnOrderNoLongerHeldIsIgnored() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            log.appendPut(order("ORD-1"));
            log.appendRemove(ORDER_ID);
            log.appendRequest(ORDER_ID, replaceRequest());
            log.appendRequestEnd(ORDER_ID, "RPL-2", false);
        }

        assertThat(replayed().get(ORDER_ID)).isNull();
    }

    @Test
    @DisplayName("a refusal undone on the active records the request's end")
    void aRefusalUndoneRecordsTheRequestsEnd() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            OrderContextStore store = new OrderContextStore();
            store.setLogWriter(log);
            MutableOrderContext ctx = order("ORD-1");
            store.put(ctx);
            ctx.beginRequest(false, "CXL-1");
            store.requestBegun(ctx);
            store.updateClOrdId(ORDER_ID, "CXL-1");
            store.restoreAfterRefusal(ORDER_ID, Objects.requireNonNull(ctx.pendingRequest()));
        }

        MutableOrderContext restored = Objects.requireNonNull(replayed().get(ORDER_ID));

        assertThat(restored.pendingRequest()).isNull();
        assertThat(restored.clOrdId()).isEqualTo("ORD-1");
    }

    /// A replace that pegs the order and adds CINB, accepted as the translator accepts it: begun,
    /// applied, recorded, renamed.
    private static void acceptPeggingReplace(final OrderContextStore store, final MutableOrderContext ctx) {
        ctx.beginRequest(true, "RPL-1", false, -1L, false, -1L, terms("RPL-1", 2_000_000L, 50L, ExecInstFlags.CINB));
        ctx.updatePegParams((byte) 2, 3, 1_100_000L);
        ctx.updateExecInst(ExecInstFlags.CINB);
        store.execInstChanged(ctx);
        store.requestBegun(ctx);
        ctx.setPendingReplace(true);
        store.updateClOrdId(ORDER_ID, "RPL-1");
    }

    private static boolean cinbIndexed(final OrderContextStore store) {
        List<MutableOrderContext> cinb = new ArrayList<>();
        store.enumerateCinbByInstrument(4, cinb::add);
        return cinb.stream().anyMatch(c -> c.orderId() == ORDER_ID);
    }

    @Test
    @DisplayName("a restart gives a pending replace's peg and ExecInst changes to the order, CINB index included")
    void aRestartGivesAPendingReplacesPegAndExecInstChanges() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            OrderContextStore store = new OrderContextStore();
            store.setLogWriter(log);
            MutableOrderContext ctx = order("ORD-1");
            store.put(ctx);
            acceptPeggingReplace(store, ctx);
        }

        OrderContextStore store = replayed();
        MutableOrderContext restored = Objects.requireNonNull(store.get(ORDER_ID));

        assertThat(restored.pegType()).isEqualTo((byte) 2);
        assertThat(restored.pegOffset()).isEqualTo(3);
        assertThat(restored.pegLimitPrice()).isEqualTo(1_100_000L);
        assertThat(restored.execInst()).isEqualTo(ExecInstFlags.CINB);
        assertThat(cinbIndexed(store)).as("in the CINB index").isTrue();
    }

    @Test
    @DisplayName("a restart after a replace was refused finds the order as before the replace")
    void aRestartAfterARefusedReplaceFindsTheOrderAsBefore() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            OrderContextStore store = new OrderContextStore();
            store.setLogWriter(log);
            MutableOrderContext ctx = order("ORD-1");
            store.put(ctx);
            acceptPeggingReplace(store, ctx);
            store.restoreAfterRefusal(ORDER_ID, Objects.requireNonNull(ctx.pendingRequest()));
        }

        OrderContextStore store = replayed();
        MutableOrderContext restored = Objects.requireNonNull(store.get(ORDER_ID));

        assertThat(restored.pendingRequest()).isNull();
        assertThat(restored.isPendingReplace()).isFalse();
        assertThat(restored.clOrdId()).isEqualTo("ORD-1");
        assertThat(restored.pegType()).as("the peg as entered").isZero();
        assertThat(restored.pegOffset()).isZero();
        assertThat(restored.execInst()).as("the ExecInst as entered").isZero();
        assertThat(cinbIndexed(store)).as("not in the CINB index").isFalse();
    }

    /// A replace refused, whose end is recorded after the participant's next request (a cancel)
    /// began: the cancel's record puts the order back as it was.
    @Test
    @DisplayName("a restart puts back a refused replace whose end was recorded after the next request began")
    void aRestartPutsBackARefusedReplaceWhoseEndCameAfterTheNextRequest() {
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("ocl").toString())) {
            OrderContextStore store = new OrderContextStore();
            store.setLogWriter(log);
            MutableOrderContext ctx = order("ORD-1");
            store.put(ctx);
            acceptPeggingReplace(store, ctx);
            store.restoreRefused(ORDER_ID, Objects.requireNonNull(ctx.pendingRequest()));
            ctx.beginRequest(false, "CXL-2");
            store.requestBegun(ctx);
            store.updateClOrdId(ORDER_ID, "CXL-2");
            ctx.setCancelRequested(true);
            store.requestEnded(ORDER_ID, "RPL-1", true);
        }

        OrderContextStore store = replayed();
        MutableOrderContext restored = Objects.requireNonNull(store.get(ORDER_ID));

        assertThat(Objects.requireNonNull(restored.pendingRequest()).requestClOrdId()).isEqualTo("CXL-2");
        assertThat(restored.pegType()).as("the peg as entered").isZero();
        assertThat(restored.execInst()).as("the ExecInst as entered").isZero();
        assertThat(cinbIndexed(store)).as("not in the CINB index").isFalse();
    }

    // ---------------------------------------------------------------- the spare

    @Test
    @DisplayName("a spare built from a snapshot puts a refused replace's peg back to the order's as entered")
    void aSpareFromASnapshotPutsARefusedReplacesPegBack() {
        OrderContextStore active = new OrderContextStore();
        MutableOrderContext ctx = order("ORD-1");
        active.put(ctx);
        acceptPeggingReplace(active, ctx);
        // The snapshot: the context as it is now (pegged, renamed), then its request.
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[PendingRequestCodec.MAX_LENGTH + 1024]);
        OrderContextCodec.encode(ctx, buffer, 0);
        OrderContextStore spare = new OrderContextStore();
        spare.putReplica(OrderContextCodec.decode(buffer, 0));
        PendingRequestCodec.encode(ORDER_ID, Objects.requireNonNull(ctx.recordedRequest()), buffer, 0);
        PendingRequestCodec.Decoded decoded = PendingRequestCodec.decode(buffer, 0);
        spare.requestReplica(decoded.orderId(), decoded.request());
        MutableOrderContext taken = Objects.requireNonNull(spare.get(ORDER_ID));
        assertThat(taken.prevClOrdId()).as("the snapshot's rename linked").isEqualTo("ORD-1");

        spare.clOrdIdReplica(ORDER_ID, "ORD-1");
        spare.requestEndedReplica(ORDER_ID, "RPL-1", true);

        assertThat(taken.pendingRequest()).isNull();
        assertThat(taken.pegType()).as("the peg as entered").isZero();
        assertThat(taken.execInst()).as("the ExecInst as entered").isZero();
        assertThat(cinbIndexed(spare)).isFalse();
    }

    @Test
    @DisplayName("a spare takes its active's request and ends it only when its end names it")
    void aSpareTakesItsActivesRequestAndEndsItOnlyWhenNamed() {
        OrderContextStore spare = new OrderContextStore();
        spare.putReplica(order("RPL-1"));
        spare.requestReplica(ORDER_ID, PendingRequestCodec.recovered(true, "RPL-2", "RPL-1", "ORD-1", false,
                (byte) 0, 0, 0L, false, 0, terms("RPL-2", 2_000_000L, 50L, 0)));
        MutableOrderContext ctx = Objects.requireNonNull(spare.get(ORDER_ID));
        assertThat(ctx.isPendingReplace()).isTrue();

        spare.requestEndedReplica(ORDER_ID, "RPL-1", false);
        assertThat(ctx.pendingRequest()).as("another request's end").isNotNull();

        spare.requestEndedReplica(ORDER_ID, "RPL-2", false);
        assertThat(ctx.pendingRequest()).isNull();
        assertThat(ctx.isPendingReplace()).isFalse();
    }
}
