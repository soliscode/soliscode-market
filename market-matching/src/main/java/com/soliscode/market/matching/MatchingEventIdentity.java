/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.MatchingEvent;

/// T-0404 — What an event-log record was, as far as recovery compares it with the event a replay
/// makes again: its type, order, exec type, fill id, fill quantity and leaves. Timestamps are left
/// out: a replay reads the clock again.
///
/// Thread safety: not thread-safe; used during recovery only.
final class MatchingEventIdentity {

    private int eventType;
    private long orderId;
    private int execType;
    private long fillId;
    private long fillQuantity;
    private long leavesQuantity;

    void set(final int eventTypeArg, final long orderIdArg, final int execTypeArg, final long fillIdArg,
            final long fillQuantityArg, final long leavesQuantityArg) {
        this.eventType = eventTypeArg;
        this.orderId = orderIdArg;
        this.execType = execTypeArg;
        this.fillId = fillIdArg;
        this.fillQuantity = fillQuantityArg;
        this.leavesQuantity = leavesQuantityArg;
    }

    void copyOf(final MatchingEventIdentity other) {
        set(other.eventType, other.orderId, other.execType, other.fillId, other.fillQuantity,
                other.leavesQuantity);
    }

    boolean matches(final MatchingEvent event) {
        return event.eventType() == eventType
                && event.orderId() == orderId
                && event.execType() == execType
                && event.fillId() == fillId
                && event.fillQuantity() == fillQuantity
                && event.leavesQuantity() == leavesQuantity;
    }

    @Override
    public String toString() {
        return "eventType=" + eventType + " orderId=" + orderId + " execType=" + execType + " fillId=" + fillId
                + " fillQuantity=" + fillQuantity + " leaves=" + leavesQuantity;
    }
}
