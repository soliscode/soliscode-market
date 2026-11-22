/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.OrderEntryCoreFixture.RecordingRejects;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelRequestEncoder;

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
        assertThat(f.core().rejectThrottled('D', "C1", null, (char) 0, f.origin(), rejects, "Rate limit")).isTrue();
        assertThat(f.core().rejectThrottled('F', "C2", null, (char) 0, f.origin(), rejects, "Rate limit")).isTrue();
        assertThat(f.core().rejectThrottled('q', null, null, (char) 0, f.origin(), rejects, "Rate limit")).isTrue();
        assertThat(f.core().rejectThrottled('R', "Q1", null, (char) 0, f.origin(), rejects, "Rate limit")).isFalse();

        assertThat(rejects.rejects()).containsExactly("order 0 Rate limit", "cancel 99 none Rate limit");
        assertThat(f.reports()).containsExactly("mass cancel NONE 7 0 - 99 Rate limit");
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
