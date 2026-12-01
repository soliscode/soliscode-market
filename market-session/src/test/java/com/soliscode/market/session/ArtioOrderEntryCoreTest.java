/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.session.OrderEntryCoreFixture.RecordingRejects;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelRequestEncoder;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §4.1 (T-0433): the order-entry core's own steps, beyond what both protocols'
/// parity shows: the session id in the order id, the throttle's rejects per type, and the mass
/// cancel's report deferred under `CONFIRMED` semantics (T-0041) to the requester's sink.
@Tag("unit")
class ArtioOrderEntryCoreTest {

    private static OrderMassCancelRequestEncoder massCancelAll(final String clOrdId) {
        OrderMassCancelRequestEncoder e = new OrderMassCancelRequestEncoder();
        e.clOrdID(clOrdId);
        e.massCancelRequestType('7');
        e.transactTime("20260101-00:00:00.000".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return e;
    }

    @Test
    @DisplayName("an order id carries its session id in its upper 16 bits")
    void orderIds() {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        ArtioOrderEntryCore core = (ArtioOrderEntryCore) f.core();
        long first = core.nextOrderId(9);
        assertThat(first >>> 48).isEqualTo(9L);
        assertThat(core.nextOrderId(9)).isEqualTo(first + 1);
    }

    @Test
    @DisplayName("THR-2: a throttled new order gets an order reject; a type with no reject of its own is left to the "
            + "caller")
    void throttledRejects() {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        RecordingRejects rejects = new RecordingRejects();
        assertThat(f.core().rejectThrottled('D', "C1", null, (char) 0, f.origin(), rejects, "Rate limit"))
                .isEqualTo(OrderEntryCore.ThrottledReject.SENT);
        assertThat(f.core().rejectThrottled('F', "C2", null, (char) 0, f.origin(), rejects, "Rate limit"))
                .isEqualTo(OrderEntryCore.ThrottledReject.SENT);
        for (final char type : new char[] {'7', (char) 0}) { // the type it is given, and none of its own
            assertThat(f.core().rejectThrottled('q', null, null, type, f.origin(), rejects, "Rate limit"))
                    .isEqualTo(OrderEntryCore.ThrottledReject.SENT);
        }
        assertThat(f.core().rejectThrottled('R', "Q1", null, (char) 0, f.origin(), rejects, "Rate limit"))
                .isEqualTo(OrderEntryCore.ThrottledReject.NONE);

        assertThat(rejects.rejects()).containsExactly("order 0 Rate limit", "cancel 99 none Rate limit");
        assertThat(f.reports()).containsExactly("mass cancel  7 0 - 99 Rate limit",
                "mass cancel  " + (char) 0 + " 0 - 99 Rate limit");
    }

    @Test
    @DisplayName("T-0182: a throttled cancel or replace has its own participant's order's details, never another's")
    void aThrottledRequestShowsNothingOfAnothersOrder() {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        f.seedOrder(900L, "O1", "AAPL", 100L);
        OrderEntryOrigin stranger = new OrderEntryOrigin(f.origin().sessionId(), 2, "STRANGER", f.origin().sink());
        for (final char type : new char[] {'F', 'G'}) {
            RecordingRejects own = new RecordingRejects();
            RecordingRejects others = new RecordingRejects();
            f.core().rejectThrottled(type, "C1", "O1", (char) 0, f.origin(), own, "Rate limit");
            f.core().rejectThrottled(type, "C1", "O1", (char) 0, stranger, others, "Rate limit");
            assertThat(own.rejects()).as("%s", type).containsExactly("cancel 99 900 Rate limit");
            assertThat(others.rejects()).as("%s", type).containsExactly("cancel 99 none Rate limit");
        }
    }

    @Test
    @DisplayName("T-0182: while a cancel is pending, another participant's D, G or F with its order's earlier ClOrdID "
            + "is a duplicate, and its owner's are not")
    void aPendingRequestsEarlierClOrdIdIsADuplicateForOthers() {
        for (final boolean owner : new boolean[] {false, true}) {
            OrderEntryCoreFixture f = new OrderEntryCoreFixture();
            f.seedOrder(900L, "X", "AAPL", 100L);
            OrderEntryOrigin other = new OrderEntryOrigin(f.origin().sessionId(), f.origin().firmId(), "STRANGER",
                    f.origin().sink());
            f.core().cancel(request('F', "11=Z|41=X|55=AAPL|54=1|", OeCancelView.class), f.origin(),
                    new RecordingRejects());
            assertThat(f.order(900L).pendingRequest()).as("not answered yet").isNotNull();

            OrderEntryOrigin sender = owner ? f.origin() : other;
            for (final String mine : new String[] {"M1", "M2"}) {
                f.core().newOrder(request('D', "11=" + mine + "|55=AAPL|54=1|38=100|40=2|44=1|59=0|",
                        OeNewOrderView.class), sender, new RecordingRejects());
                assertThat(f.store().isClOrdIdUsed(mine)).as("%s's %s", sender.participantCompId(), mine).isTrue();
            }
            RecordingRejects rejects = new RecordingRejects();
            f.core().cancelReplace(request('G', "11=X|41=M1|55=AAPL|54=1|38=200|40=2|44=1|59=0|",
                    OeCancelReplaceView.class), sender, rejects);
            if (owner) {
                assertThat(rejects.rejects()).as("its own replace").isEmpty();
                continue;
            }
            f.core().cancel(request('F', "11=X|41=M2|55=AAPL|54=1|", OeCancelView.class), sender, rejects);
            f.core().newOrder(request('D', "11=X|55=AAPL|54=1|38=100|40=2|44=1|59=0|", OeNewOrderView.class), sender,
                    rejects);
            assertThat(rejects.rejects()).hasSize(3);
            assertThat(rejects.rejects().get(0)).matches("cancel 6 \\d+ Duplicate ClOrdID: X");
            assertThat(rejects.rejects().get(1)).matches("cancel 6 \\d+ Duplicate ClOrdID: X");
            assertThat(rejects.rejects().get(2)).matches("order \\d+ Duplicate ClOrdID: X");

            f.store().restoreAfterRefusal(900L, Objects.requireNonNull(f.order(900L).pendingRequest()));
            assertThat(f.store().getOrderIdByClOrdId("X", 1, f.origin().participantCompId())).isEqualTo(900L);
        }
    }

    /// A request as FIX 4.4's dialect reads it. FIXP's reach the core as the same views.
    private static <V> V request(final char msgType, final String body, final Class<V> type) {
        String fields = "35=" + msgType + '\u0001' + body.replace('|', '\u0001');
        byte[] message = ("8=FIX.4.4\u00019=" + fields.length() + '\u0001' + fields + "10=000\u0001")
                .getBytes(StandardCharsets.US_ASCII);
        Object[] view = new Object[1];
        new Fix44OeStandardPlugin().decodeApplicationMessage(msgType, message, 0, message.length,
                new OeRequestSink() {
                    @Override
                    public void onNewOrder(final OeNewOrderView request) {
                        view[0] = request;
                    }

                    @Override
                    public void onCancelReplace(final OeCancelReplaceView request) {
                        view[0] = request;
                    }

                    @Override
                    public void onCancel(final OeCancelView request) {
                        view[0] = request;
                    }

                    @Override
                    public void onMassCancel(final OeMassCancelView request) {
                        view[0] = request;
                    }
                });
        return type.cast(view[0]);
    }

    @Test
    @DisplayName("T-0041 CONFIRMED: the report waits for every cancel's confirmation, then goes to the requester's "
            + "sink with the count; with nothing to cancel it goes at once")
    void confirmedMassCancel() {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture(new SessionRegistry(),
                MassCancelTotalAffectedSemantics.CONFIRMED);
        f.seedOrder(900L, "O1", "AAPL", 100L);
        f.seedOrder(901L, "O2", "UST10Y", 100L);
        f.fix(massCancelAll("M1"), new RecordingRejects());

        assertThat(f.commands()).contains("cancel 1 1 900", "cancel 1 2 901");
        assertThat(f.reports()).isEmpty();
        f.confirmCancel(900L);
        assertThat(f.reports()).isEmpty();
        f.confirmCancel(901L);
        assertThat(f.reports()).containsExactly("mass cancel M1 7 7 2 - ");
        f.confirmCancel(901L);
        assertThat(f.reports()).hasSize(1);

        OrderEntryCoreFixture empty = new OrderEntryCoreFixture(new SessionRegistry(),
                MassCancelTotalAffectedSemantics.CONFIRMED);
        empty.fix(massCancelAll("M2"), new RecordingRejects());
        assertThat(empty.reports()).containsExactly("mass cancel M2 7 7 0 - ");
    }

    @Test
    @DisplayName("Feature 042: a mass cancel whose report a storing sink refuses cancels nothing, so its resend is "
            + "applied whole")
    void reportNotStored() {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        f.seedOrder(900L, "O1", "AAPL", 100L);
        f.refuseReports(true);
        f.fix(massCancelAll("M1"), new RecordingRejects());

        assertThat(f.reports()).hasSize(1);
        assertThat(f.commands()).isEmpty();
    }

    @Test
    @DisplayName("T-0182: a mass cancel whose FIX report cannot be written or sent still cancels: only a storing "
            + "sink's refusal stops it")
    void aFixReportThatCannotBeSentDoesNotStopTheMassCancel() {
        for (final long result : new long[] {OeOutboundSender.ENCODE_FAILED, -1L, -2L}) {
            OrderEntryCoreFixture f = new OrderEntryCoreFixture();
            f.seedOrder(900L, "O1", "AAPL", 100L);
            f.massCancelReportResult(result);
            f.fix(massCancelAll("M1"), new RecordingRejects());

            assertThat(f.commands()).as("result %d", result).containsExactly("cancel 1 1 900", "dispatched 2 900");
        }
    }

    @Test
    @DisplayName("T-0451: a mass cancel counts and cancels only the orders still open, not those cancelled, expired, "
            + "rejected or filled, whose contexts are kept")
    void massCancelLeavesClosedOrdersOut() {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        f.seedOrder(900L, "O1", "AAPL", 100L);
        f.seedOrder(901L, "O2", "AAPL", 100L);
        f.seedOrder(902L, "O3", "AAPL", 100L);
        f.seedOrder(903L, "O4", "AAPL", 100L);
        f.seedOrder(904L, "O5", "AAPL", 100L);
        f.order(901L).setClosedStatus(MutableOrderContext.CLOSED_CANCELLED);
        f.order(902L).setClosedStatus(MutableOrderContext.CLOSED_EXPIRED);
        f.order(903L).setClosedStatus(MutableOrderContext.CLOSED_REJECTED);
        f.order(904L).addFill(100L, 1_000_000L);

        f.fix(massCancelAll("M1"), new RecordingRejects());

        assertThat(f.reports()).containsExactly("mass cancel M1 7 7 1 - ");
        assertThat(f.commands()).containsExactly("cancel 1 1 900", "dispatched 2 900");
    }

    @Test
    @DisplayName("a cancel the venue cannot queue counts as failed and the report still goes first")
    void massCancelDispatchFails() {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture();
        f.seedOrder(900L, "O1", "AAPL", 100L);
        f.failDispatch(true);
        f.fix(massCancelAll("M1"), new RecordingRejects());

        assertThat(f.reports()).containsExactly("mass cancel M1 7 7 1 - ");
        assertThat(f.commands()).containsExactly("cancel 1 1 900");
    }
}
