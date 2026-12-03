/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderContext;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0150 — failed matching dispatch must roll back session-side state
/// and produce a deterministic client-visible reject; never a silent drop.
@Tag("unit")
class MatchingDispatchFailureHandlerTest {

    private OrderContextStore store;
    private MatchingDispatchFailureHandler handler;
    private RecordingRejectCallback rejects;

    @BeforeEach
    void setUp() {
        store = new OrderContextStore();
        handler = new MatchingDispatchFailureHandler(store);
        rejects = new RecordingRejectCallback();
    }

    @Test
    @DisplayName("new order failure removes phantom context and rejects order")
    void newOrderFailureRemovesPhantomContextAndRejectsOrder() {
        store.put(context(101L, "NEW-1"));
        handler.onDispatchFailure(command(CommandType.NEW_ORDER, 101L), rejects);

        assertThat(store.get(101L)).as("phantom context removed").isNull();
        assertThat(store.lookupByClOrdId("NEW-1")).isNull();
        assertThat(rejects.orderRejects).containsExactly(101L);
        assertThat(rejects.lastReason).contains("Venue busy");
        assertThat(rejects.cancelRejects).isZero();
    }

    @Test
    @DisplayName("T-0520: a suspended order whose entry was not sent is removed and refused, like a new order")
    void suspendedOrderFailureRemovesTheContextAndRejectsTheOrder() {
        store.put(context(111L, "SUSP-1"));
        handler.onSuspendedDispatchFailure(111L, rejects);
        assertThat(store.get(111L)).isNull();
        assertThat(store.lookupByClOrdId("SUSP-1")).isNull();
        assertThat(rejects.orderRejects).containsExactly(111L);
        assertThat(rejects.lastReason).contains("Venue busy");
        assertThat(rejects.cancelRejects).isZero();
    }

    @Test
    @DisplayName("cancel failure restores cl ord id chain and rejects cancel")
    void cancelFailureRestoresClOrdIdChainAndRejectsCancel() {
        MutableOrderContext order = context(202L, "ORIG-2");
        store.put(order);
        // The translator records the request, then mutates the chain, BEFORE dispatch:
        order.beginRequest(false, "CXL-2");
        store.updateClOrdId(202L, "CXL-2");
        order.setCancelRequested(true);

        handler.onDispatchFailure(command(CommandType.CANCEL, 202L), rejects);

        MutableOrderContext ctx = store.get(202L);
        assertThat(ctx).as("order remains live").isNotNull();
        assertThat(ctx.clOrdId()).as("ClOrdID restored to pre-request value").isEqualTo("ORIG-2");
        assertThat(store.lookupByClOrdId("ORIG-2")).isEqualTo(202L);
        assertThat(ctx.prevClOrdId()).as("previous ClOrdID as before the request").isNull();
        assertThat(ctx.isCancelRequested()).isFalse();
        assertThat(ctx.pendingRequest()).isNull();
        assertThat(rejects.cancelRejects).isEqualTo(1);
        assertThat(rejects.orderRejects).isEmpty();
    }

    /// No event will answer a request matching never had, so its end comes first: a restart
    /// between the two must not leave it pending.
    @Test
    @DisplayName("a failed cancel's end is recorded, refused, before its reject")
    void aFailedCancelsEndIsRecordedBeforeItsReject() {
        List<String> ends = new ArrayList<>();
        store.setJournal(new SessionJournal() {
            @Override public boolean covers(final Session session) { return false; }
            @Override public void onSent(final Session session, final DirectBuffer b, final int offset,
                    final int length, final int seqNum, final long messageType) { }
            @Override public void onPut(final MutableOrderContext ctx) { }
            @Override public void onRemove(final long orderId) { }
            @Override public void onClOrdId(final long orderId, final String clOrdId) { }
            @Override public void onReplaced(final MutableOrderContext ctx) { }
            @Override public void onRouted(final long streamEventId) { }
            @Override public void onRequest(final long orderId, final MutableOrderContext.PendingRequest r) { }
            @Override public void onRequestEnded(final long orderId, final String requestClOrdId,
                    final boolean refused) {
                ends.add(requestClOrdId + " refused=" + refused + " after " + rejects.cancelRejects + " rejects");
            }
        });
        MutableOrderContext order = context(202L, "ORIG-2");
        store.put(order);
        order.beginRequest(false, "CXL-2");
        store.updateClOrdId(202L, "CXL-2");
        order.setCancelRequested(true);

        handler.onDispatchFailure(command(CommandType.CANCEL, 202L), rejects);

        assertThat(ends).containsExactly("CXL-2 refused=true after 0 rejects");
        assertThat(rejects.cancelRejects).isEqualTo(1);
    }

    @Test
    @DisplayName("replace failure clears pending replace restores chain and rejects cancel")
    void replaceFailureClearsPendingReplaceRestoresChainAndRejectsCancel() {
        MutableOrderContext ctx = context(303L, "ORIG-3");
        store.put(ctx);
        ctx.beginRequest(true, "RPL-3");
        ctx.updatePegParams((byte) 3, 2, 0L);
        ctx.updateExecInst(1);
        store.updateClOrdId(303L, "RPL-3");
        ctx.setPendingReplace(true);

        handler.onDispatchFailure(command(CommandType.CANCEL_REPLACE, 303L), rejects);

        assertThat(ctx.isPendingReplace()).as("pendingReplace cleared").isFalse();
        assertThat(ctx.clOrdId()).isEqualTo("ORIG-3");
        assertThat(ctx.pegType()).as("peg override undone").isEqualTo((byte) 0);
        assertThat(ctx.execInst()).as("ExecInst override undone").isZero();
        assertThat(ctx.pendingRequest()).isNull();
        assertThat(rejects.cancelRejects).isEqualTo(1);
    }

    /// T-0221: a new order that cannot be forwarded never produces a terminal event, so the
    /// exposure its pre-trade check counted is released here.
    @Test
    @DisplayName("new order failure releases the exposure counted for the order")
    void newOrderFailureReleasesTheExposureCountedForTheOrder() {
        OpenOrderTrackers openOrders = new OpenOrderTrackers(-1);
        FirmOpenOrderTracker firmOpenOrders = new FirmOpenOrderTracker(null);
        MatchingDispatchFailureHandler guarded = new MatchingDispatchFailureHandler(store,
                new ExposureReleaseHandler(openOrders, firmOpenOrders));
        store.put(context(505L, "NEW-5"));
        openOrders.tryAddOrder(7, 505L, 250_000L);
        firmOpenOrders.tryAddOrder(1, 505L, 250_000L);

        guarded.onDispatchFailure(command(CommandType.NEW_ORDER, 505L), rejects);

        assertThat(openOrders.exposureOf(7)).isZero();
        assertThat(openOrders.ordersTracked()).isZero();
        assertThat(firmOpenOrders.exposureOf(1)).isZero();
    }

    /// T-0221: a cancel/replace that cannot be forwarded puts the order's exposure back to
    /// what was tracked before the request, for the session and the firm.
    @Test
    @DisplayName("replace failure restores the orders exposure")
    void replaceFailureRestoresTheOrdersExposure() {
        OpenOrderTrackers openOrders = new OpenOrderTrackers(-1);
        FirmOpenOrderTracker firmOpenOrders = new FirmOpenOrderTracker(null);
        MatchingDispatchFailureHandler guarded = new MatchingDispatchFailureHandler(store,
                new ExposureReleaseHandler(openOrders, firmOpenOrders));
        MutableOrderContext ctx = context(606L, "ORIG-6");
        store.put(ctx);
        openOrders.tryAddOrder(7, 606L, 100_000L);
        firmOpenOrders.tryAddOrder(ctx.firmId(), 606L, 100_000L);
        // Accepting the replace re-counted the order at 180,000.
        openOrders.tryReplaceOrder(7, 606L, 180_000L);
        firmOpenOrders.tryReplaceOrder(ctx.firmId(), 606L, 180_000L);
        ctx.beginRequest(true, "RPL-6", true, 100_000L, true, 100_000L);
        store.updateClOrdId(606L, "RPL-6");
        ctx.setPendingReplace(true);

        guarded.onDispatchFailure(command(CommandType.CANCEL_REPLACE, 606L), rejects);

        assertThat(openOrders.exposureOf(7)).isEqualTo(100_000L);
        assertThat(firmOpenOrders.exposureOf(ctx.firmId())).isEqualTo(100_000L);
    }

    @Test
    @DisplayName("derived command failure logs only no client reject")
    void derivedCommandFailureLogsOnlyNoClientReject() {
        store.put(context(404L, "DRV-4"));
        handler.onDispatchFailure(command(CommandType.CANCEL_ALL, 404L), null);

        assertThat(store.get(404L)).as("context untouched for derived commands").isNotNull();
        assertThat(rejects.orderRejects).isEmpty();
        assertThat(rejects.cancelRejects).isZero();
    }

    @Test
    @DisplayName("a derived cancel's failure clears its flags, and with no client nothing is sent")
    void aDerivedCancelsFailureClearsItsFlags() {
        MutableOrderContext ctx = context(707L, "DRV-7");
        store.put(ctx);
        ctx.setCancelRequested(true);
        ctx.setPendingReplace(true);

        handler.onDispatchFailure(command(CommandType.CANCEL, 707L), null);

        assertThat(ctx.isCancelRequested()).isFalse();
        assertThat(ctx.isPendingReplace()).isFalse();
        assertThat(ctx.clOrdId()).isEqualTo("DRV-7");
        assertThat(rejects.cancelRejects).isZero();
    }

    @Test
    @DisplayName("a cancel of an order no longer held is still refused to its client")
    void aCancelOfAnOrderNoLongerHeldIsStillRefused() {
        handler.onDispatchFailure(command(CommandType.CANCEL, 808L), rejects);

        assertThat(rejects.cancelRejects).isEqualTo(1);
        assertThat(rejects.lastReason).contains("Venue busy");
    }

    @Test
    @DisplayName("a new order's failure with no client removes its context and sends nothing")
    void aNewOrdersFailureWithNoClientSendsNothing() {
        store.put(context(909L, "NEW-9"));

        handler.onDispatchFailure(command(CommandType.NEW_ORDER, 909L), null);

        assertThat(store.get(909L)).isNull();
        assertThat(rejects.orderRejects).isEmpty();
    }

    // --- fixtures ---

    private static MatchingCommand command(final CommandType type, final long orderId) {
        return new SessionDispatcherTest.StubMatchingCommand(
                type.wireValue(), /*instrumentId*/ 1, /*sessionId*/ 7, orderId);
    }

    private static MutableOrderContext context(final long orderId, final String clOrdId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 7, 1, 2, 1, 100_0000L, 100L,
                0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC", null);
    }

    private static final class RecordingRejectCallback
            implements ArtioFixTranslator.RejectionCallback {
        final List<Long> orderRejects = new ArrayList<>();
        int cancelRejects;
        String lastReason = "";

        @Override
        public void rejectOrder(final long orderId, final String reason) {
            orderRejects.add(orderId);
            lastReason = reason;
        }

        @Override
        public void rejectCancel(final String reason) {
            cancelRejects++;
            lastReason = reason;
        }
    }
}
