/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0219 — the refusal marker on a matching event: reason wire values, the default of "not a
/// refusal", and the order-type classes a cancel/replace may not cross.
@Tag("unit")
class RefusalReasonTest {

    @Test
    @DisplayName("wire values are distinct and round trip")
    void wireValuesAreDistinctAndRoundTrip() {
        Set<Integer> seen = new HashSet<>();
        for (final RefusalReason reason : RefusalReason.values()) {
            assertThat(seen.add(reason.wireValue())).as(reason.name()).isTrue();
            assertThat(RefusalReason.fromWire(reason.wireValue())).isEqualTo(reason);
        }
        assertThat(RefusalReason.NONE.wireValue()).isZero();
    }

    @Test
    @DisplayName("unknown wire value is other")
    void unknownWireValueIsOther() {
        assertThat(RefusalReason.fromWire(200)).isEqualTo(RefusalReason.OTHER);
        assertThat(RefusalReason.fromWire(-1)).isEqualTo(RefusalReason.OTHER);
    }

    @Test
    @DisplayName("event is not a refusal by default")
    void eventIsNotARefusalByDefault() {
        MatchingEvent event = plainEvent();

        assertThat(event.refusedCommandType()).isZero();
        assertThat(event.refusalReason()).isZero();
        assertThat(event.isRequestRefusal()).isFalse();
    }

    @Test
    @DisplayName("event with a refused command type is a refusal")
    void eventWithARefusedCommandTypeIsARefusal() {
        MatchingEvent refusal = new Delegating(plainEvent()) {
            @Override public int refusedCommandType() { return CommandType.CANCEL_REPLACE.wireValue(); }
            @Override public int refusalReason() { return RefusalReason.ORDER_TYPE_CHANGE.wireValue(); }
        };

        assertThat(refusal.isRequestRefusal()).isTrue();
        assertThat(RefusalReason.fromWire(refusal.refusalReason())).isEqualTo(RefusalReason.ORDER_TYPE_CHANGE);
    }

    @Test
    @DisplayName("reported class groups order types as a participant sees them")
    void reportedClassGroupsOrderTypesAsAParticipantSeesThem() {
        int limit = OrderType.LIMIT.wireValue();
        assertThat(OrderType.reportedClass(OrderType.MARKET.wireValue())).isEqualTo(OrderType.MARKET.wireValue());
        assertThat(OrderType.reportedClass(OrderType.STOP.wireValue())).isEqualTo(OrderType.STOP.wireValue());
        assertThat(OrderType.reportedClass(OrderType.STOP_LIMIT.wireValue()))
                .isEqualTo(OrderType.STOP_LIMIT.wireValue());
        for (final OrderType type : OrderType.values()) {
            if (type != OrderType.MARKET && type != OrderType.STOP && type != OrderType.STOP_LIMIT) {
                assertThat(OrderType.reportedClass(type.wireValue())).as(type.name()).isEqualTo(limit);
            }
        }
    }

    private static MatchingEvent plainEvent() {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return 1L; }
            @Override public int execType() { return ExecType.REJECTED.wireValue(); }
            @Override public long fillPrice() { return 0L; }
            @Override public long fillQuantity() { return 0L; }
            @Override public long leavesQuantity() { return 0L; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return 0L; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return ""; }
        };
    }

    /// Forwards the required accessors to another event.
    private abstract static class Delegating implements MatchingEvent {
        private final MatchingEvent delegate;

        Delegating(final MatchingEvent delegateArg) {
            this.delegate = delegateArg;
        }

        @Override public int eventType() { return delegate.eventType(); }
        @Override public long orderId() { return delegate.orderId(); }
        @Override public int execType() { return delegate.execType(); }
        @Override public long fillPrice() { return delegate.fillPrice(); }
        @Override public long fillQuantity() { return delegate.fillQuantity(); }
        @Override public long leavesQuantity() { return delegate.leavesQuantity(); }
        @Override public long cumulativeQuantity() { return delegate.cumulativeQuantity(); }
        @Override public long eventSeqNo() { return delegate.eventSeqNo(); }
        @Override public long receiptTimestampNs() { return delegate.receiptTimestampNs(); }
        @Override public long executionTimestampNs() { return delegate.executionTimestampNs(); }
        @Override public String clOrdId() { return delegate.clOrdId(); }
    }
}
