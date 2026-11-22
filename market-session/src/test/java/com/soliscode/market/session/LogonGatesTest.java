/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Feature 042 design §3.2: the logon gates shared by every order-entry protocol, each with its
/// cause, checked in a fixed order.
@Tag("unit")
class LogonGatesTest {

    private static final String VENUE = "VENUE";
    private static final String CLIENT = "CLIENT1";

    private final PendingCancelAllRegistry pendingCancelAll = mock(PendingCancelAllRegistry.class);

    @Test
    @DisplayName("a venue that starts recovered admits a logon; one that does not, once it has recovered")
    void recovery() {
        assertThat(new LogonGates(true, pendingCancelAll, Map.of()).check(VENUE, CLIENT)).isNull();
        LogonGates gates = new LogonGates(false, pendingCancelAll, Map.of());
        assertThat(gates.recoveryComplete()).isFalse();
        assertThat(gates.check(VENUE, CLIENT)).isEqualTo(LogonGates.Cause.RECOVERING);
        gates.setRecoveryComplete();
        assertThat(gates.recoveryComplete()).isTrue();
        assertThat(gates.check(VENUE, CLIENT)).isNull();
    }

    @Test
    @DisplayName("each gate refuses with its cause, the first that holds answering")
    void eachGateInOrder() {
        RfqLogonGate rfq = new RfqLogonGate();
        LogonGates gates = new LogonGates(false, pendingCancelAll, Map.of(CLIENT, 5));
        gates.setRfqLogonGate(rfq);
        assertThat(gates.rfqLogonGate()).isSameAs(rfq);
        gates.setOverdueExpiryHold(() -> true);
        gates.setQuiescenceWaiting(true);
        when(pendingCancelAll.contains(VENUE, CLIENT)).thenReturn(true);
        rfq.withdrawing(5);

        assertThat(gates.check(VENUE, CLIENT)).isEqualTo(LogonGates.Cause.RECOVERING);
        gates.setRecoveryComplete();
        assertThat(gates.check(VENUE, CLIENT)).isEqualTo(LogonGates.Cause.OVERDUE_EXPIRY);
        gates.setOverdueExpiryHold(() -> false);
        assertThat(gates.check(VENUE, CLIENT)).isEqualTo(LogonGates.Cause.QUIESCING);
        gates.setQuiescenceWaiting(false);
        assertThat(gates.check(VENUE, CLIENT)).isEqualTo(LogonGates.Cause.CANCEL_ALL_PENDING);
        when(pendingCancelAll.contains(VENUE, CLIENT)).thenReturn(false);
        assertThat(gates.check(VENUE, CLIENT)).isEqualTo(LogonGates.Cause.RFQ_WITHDRAWING);
        assertThat(gates.check(VENUE, "NOT-A-DEALER")).isNull();
        rfq.withdrawn(5);
        assertThat(gates.check(VENUE, CLIENT)).isNull();
    }

    @Test
    @DisplayName("each cause states its reason as the venue's log always has")
    void logTexts() {
        assertThat(LogonGates.Cause.RECOVERING.logText()).isEqualTo("recovery not complete");
        assertThat(LogonGates.Cause.OVERDUE_EXPIRY.logText())
                .isEqualTo("overdue good-till-date orders are being expired");
        assertThat(LogonGates.Cause.QUIESCING.logText()).isEqualTo("planned maintenance");
        assertThat(LogonGates.Cause.CANCEL_ALL_PENDING.logText()).isEqualTo("pending CancelAll");
        assertThat(LogonGates.Cause.RFQ_WITHDRAWING.logText()).isEqualTo("RFQ quotes being withdrawn");
    }
}
