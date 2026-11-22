/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextCodec;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.PendingRequestCodec;
import com.soliscode.market.session.SessionJournal;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0378 — the spare takes an order's pending request from its active's journal (REQUEST, then
/// REQUEST_END naming it), and a spare that took over gives its own spare the requests pending
/// in its snapshot.
@Tag("unit")
class SessionJournalRequestRecordsTest {

    private static final long ORDER_ID = (2L << 48) | 5L;

    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[64 * 1024]);
    private final OrderContextStore storeUnderTest = new OrderContextStore();

    private static MutableOrderContext order(final String clOrdId) {
        return new MutableOrderContext(new OrderContext(ORDER_ID, clOrdId, 1, 2, 0, 2, 0, 1_000_000L, 100L, 0L,
                0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1", "CLIENT");
    }

    private static MutableOrderContext.PendingRequest cancel(final String requestClOrdId, final String prior) {
        return new MutableOrderContext.PendingRequest(false, requestClOrdId, prior, null, false, (byte) 0, 0, 0L,
                false, 0, false, -1L, false, -1L, null);
    }

    private boolean apply(final int type) {
        return SessionJournalFollower.applyContextRecord(type, buffer, 0, storeUnderTest);
    }

    @Test
    @DisplayName("the spare takes its active's request in order with the rename, and its end")
    void theSpareTakesItsActivesRequestAndItsEnd() {
        OrderContextCodec.encode(order("ORD-1"), buffer, 0);
        apply(SessionJournalRecords.PUT);
        PendingRequestCodec.encode(ORDER_ID, cancel("CXL-1", "ORD-1"), buffer, 0);
        assertThat(apply(SessionJournalRecords.REQUEST)).isTrue();
        buffer.putLong(0, ORDER_ID);
        OrderContextCodec.putString(buffer, 8, "CXL-1");
        apply(SessionJournalRecords.CL_ORD_ID);

        MutableOrderContext ctx = Objects.requireNonNull(storeUnderTest.get(ORDER_ID));
        assertThat(ctx.clOrdId()).isEqualTo("CXL-1");
        assertThat(Objects.requireNonNull(ctx.pendingRequest()).priorClOrdId()).isEqualTo("ORD-1");
        assertThat(ctx.isCancelRequested()).isTrue();

        PendingRequestCodec.encodeEnd(ORDER_ID, "CXL-1", false, buffer, 0);
        assertThat(apply(SessionJournalRecords.REQUEST_END)).isTrue();
        assertThat(ctx.pendingRequest()).isNull();
        assertThat(ctx.isCancelRequested()).isFalse();
    }

    @Test
    @DisplayName("an end naming another request leaves the one pending")
    void anEndNamingAnotherRequestLeavesTheOnePending() {
        OrderContextCodec.encode(order("CXL-2"), buffer, 0);
        apply(SessionJournalRecords.PUT);
        PendingRequestCodec.encode(ORDER_ID, cancel("CXL-2", "ORD-1"), buffer, 0);
        apply(SessionJournalRecords.REQUEST);
        PendingRequestCodec.encodeEnd(ORDER_ID, "RPL-1", false, buffer, 0);
        apply(SessionJournalRecords.REQUEST_END);

        assertThat(Objects.requireNonNull(storeUnderTest.get(ORDER_ID)).pendingRequest()).isNotNull();
    }

    @Test
    @DisplayName("a spare's snapshot of a renamed order and its request links the order to its ClOrdID before it")
    void aSnapshotOfARenamedOrderLinksItsPriorClOrdId() {
        OrderContextCodec.encode(order("CXL-1"), buffer, 0);
        apply(SessionJournalRecords.PUT);
        PendingRequestCodec.encode(ORDER_ID, cancel("CXL-1", "ORD-1"), buffer, 0);
        apply(SessionJournalRecords.REQUEST);

        MutableOrderContext ctx = Objects.requireNonNull(storeUnderTest.get(ORDER_ID));
        assertThat(ctx.prevClOrdId()).as("the cancel's confirmation carries it as OrigClOrdID").isEqualTo("ORD-1");
    }

    @Test
    @DisplayName("a refused request's end puts the order back on the spare, an answered one does not")
    void aRefusedRequestsEndPutsTheOrderBack() {
        assertThat(pegAfterEnd(true)).as("refused: the peg as before the replace").isZero();
        assertThat(pegAfterEnd(false)).as("answered: the replace's peg").isEqualTo((byte) 2);
    }

    /// A replace that pegs the order, then its end; returns the order's peg type after it.
    private byte pegAfterEnd(final boolean refused) {
        OrderContextStore store = new OrderContextStore();
        OrderContextCodec.encode(order("ORD-1"), buffer, 0);
        SessionJournalFollower.applyContextRecord(SessionJournalRecords.PUT, buffer, 0, store);
        OrderContext pegged = new OrderContext(ORDER_ID, "RPL-1", 1, 2, 0, 2, 0, 1_000_000L, 100L, 0L,
                0L, 1, 1, 0L, 0L, null, 0L, (byte) 2, 3, 0L, 0);
        PendingRequestCodec.encode(ORDER_ID, new MutableOrderContext.PendingRequest(true, "RPL-1", "ORD-1", null,
                true, (byte) 0, 0, 0L, true, 0, false, -1L, false, -1L, pegged), buffer, 0);
        SessionJournalFollower.applyContextRecord(SessionJournalRecords.REQUEST, buffer, 0, store);
        MutableOrderContext ctx = Objects.requireNonNull(store.get(ORDER_ID));
        assertThat(ctx.pegType()).as("the replace's peg, taken with its request").isEqualTo((byte) 2);

        PendingRequestCodec.encodeEnd(ORDER_ID, "RPL-1", refused, buffer, 0);
        assertThat(SessionJournalFollower.applyContextRecord(SessionJournalRecords.REQUEST_END, buffer, 0, store))
                .isTrue();
        assertThat(ctx.pendingRequest()).isNull();
        assertThat(ctx.isPendingReplace()).isFalse();
        return ctx.pegType();
    }

    @Test
    @DisplayName("a record of another kind is not a context record")
    void aRecordOfAnotherKindIsNotAContextRecord() {
        assertThat(apply(SessionJournalRecords.ROUTED)).isFalse();
        assertThat(apply(99)).isFalse();
    }

    @Test
    @DisplayName("a snapshot records each context, then the request pending for it")
    void aSnapshotRecordsEachContextThenItsRequest() {
        List<String> recorded = new ArrayList<>();
        SessionJournal journal = recording(recorded);
        MutableOrderContext withRequest = order("ORD-1");
        withRequest.beginRequest(false, "CXL-1");
        MutableOrderContext without = new MutableOrderContext(new OrderContext(ORDER_ID + 1, "ORD-2", 1, 2, 0, 2, 0,
                1_000_000L, 100L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null, null);

        SessionJournalPublisher.snapshotContext(journal, withRequest);
        SessionJournalPublisher.snapshotContext(journal, without);

        assertThat(recorded).containsExactly("PUT " + ORDER_ID, "REQUEST " + ORDER_ID + " CXL-1",
                "PUT " + (ORDER_ID + 1));
    }

    private static SessionJournal recording(final List<String> recorded) {
        return new SessionJournal() {
            @Override public boolean covers(final Session session) { return false; }
            @Override public void onSent(final Session session, final DirectBuffer b, final int offset,
                    final int length, final int seqNum, final long messageType) { }
            @Override public void onPut(final MutableOrderContext ctx) { recorded.add("PUT " + ctx.orderId()); }
            @Override public void onRemove(final long orderId) { recorded.add("REMOVE " + orderId); }
            @Override public void onClOrdId(final long orderId, final String clOrdId) { }
            @Override public void onReplaced(final MutableOrderContext ctx) { }
            @Override public void onRouted(final long streamEventId) { }
            @Override public void onRequest(final long orderId, final MutableOrderContext.PendingRequest r) {
                recorded.add("REQUEST " + orderId + " " + r.requestClOrdId());
            }
            @Override public void onRequestEnded(final long orderId, final String requestClOrdId,
                    final boolean refused) { }
        };
    }
}
