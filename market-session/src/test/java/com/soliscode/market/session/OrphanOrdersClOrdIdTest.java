/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0543 — a cancel's command carries the cancel's own `ClOrdID`, and so do its reports. An order
/// kept for its resend after a takeover is still found by the order's `ClOrdID`, never by a
/// cancel's.
@Tag("unit")
class OrphanOrdersClOrdIdTest {

    private static final long ORDER = (3L << 48) | 77L;

    private final OrphanOrders orphans = new OrphanOrders(session -> "PARTICIPANT");

    @Test
    @DisplayName("a cancel's confirmation or refusal, kept first, does not name the order: the order's own "
            + "report does")
    void aCancelsReportDoesNotNameTheOrder() {
        assertThat(orphans.offer(event(ExecType.REJECTED, "CANCEL-2", CommandType.CANCEL.wireValue()), false, true))
                .isTrue();
        assertThat(orphans.offer(event(ExecType.CANCELLED, "CANCEL-1", 0), false, true)).isTrue();
        assertThat(orphans.find("PARTICIPANT", "CANCEL-1")).isEqualTo(-1L);
        assertThat(orphans.find("PARTICIPANT", "CANCEL-2")).isEqualTo(-1L);

        assertThat(orphans.offer(event(ExecType.PARTIAL_FILL, "ORDER-1", 0), false, true)).isTrue();

        assertThat(orphans.find("PARTICIPANT", "ORDER-1")).isEqualTo(ORDER);
        assertThat(orphans.find("PARTICIPANT", "CANCEL-1")).isEqualTo(-1L);
    }

    private static MatchingEvent event(final ExecType type, final String clOrdId, final int refused) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.orderId()).thenReturn(ORDER);
        when(event.execType()).thenReturn(type.wireValue());
        when(event.clOrdId()).thenReturn(clOrdId);
        when(event.refusedCommandType()).thenReturn(refused);
        return event;
    }
}
