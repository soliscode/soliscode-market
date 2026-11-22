/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.List;

import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqEvent;

/// Events for the audit tests.
final class AuditFixtures {

    static final long T = 1_762_200_000_000L;

    private AuditFixtures() {
    }

    static MatchingEvent fill(final int execType, final long fillId, final long orderId, final int account,
                              final int side, final long price, final long qty) {
        return new MatchingEvent() {
            @Override public int eventType() { return EventType.EXEC_REPORT.wireValue(); }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return price; }
            @Override public long fillQuantity() { return qty; }
            @Override public long leavesQuantity() { return 0L; }
            @Override public long cumulativeQuantity() { return qty; }
            @Override public long eventSeqNo() { return 0L; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return T * 1_000_000L; }
            @Override public long fillId() { return fillId; }
            @Override public int instrumentId() { return 7; }
            @Override public int side() { return side; }
            @Override public int accountId() { return account; }
            @Override public String clOrdId() { return ""; }
        };
    }

    static RfqEvent leg(final long tradeId, final long rfqId, final int account, final int side, final long price,
                        final long qty) {
        return new RfqEvent() {
            @Override public int eventType() { return RfqEvent.TRADE_EXECUTED; }
            @Override public int targetSessionId() { return 1; }
            @Override public int status() { return 0; }
            @Override public long rfqId() { return rfqId; }
            @Override public long quoteId() { return 9L; }
            @Override public int instrumentId() { return 7; }
            @Override public int side() { return side; }
            @Override public long price() { return price; }
            @Override public long quantity() { return qty; }
            @Override public long tradeId() { return tradeId; }
            @Override public int accountId() { return account; }
            @Override public long transactTimeMs() { return T; }
        };
    }

    /// The trade records of a batch, in order (T-0309: a batch also holds best-execution records).
    static List<TradeRecord> trades(final List<? extends AuditRecord> records) {
        return records.stream().filter(TradeRecord.class::isInstance).map(TradeRecord.class::cast).toList();
    }
}
