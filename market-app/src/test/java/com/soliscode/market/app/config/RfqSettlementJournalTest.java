/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.transport.inprocess.InMemoryRfqEventJournal;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (ADR 049): the RFQ trades' settlement records: each trade leg and each `EOD_CUT` of the RFQ
/// event journal, nothing else, after the position asked and the floor the reset moves.
@Tag("unit")
class RfqSettlementJournalTest {

    /// An RFQ event, as the journal holds it.
    private record Event(int eventType, long rfqId, long tradeId, int accountId, int instrumentId, int side,
                         long price, long quantity) implements RfqEvent {
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long quoteId() { return 0L; }
    }

    /// T-0599: a trade leg read at schema version 9, as 0.1.28 journaled it.
    private record OldLeg(long rfqId, long tradeId) implements RfqEvent {
        @Override public int eventType() { return RfqEvent.TRADE_EXECUTED; }
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 3; }
        @Override public int side() { return 1; }
        @Override public long price() { return 10_000L; }
        @Override public long quantity() { return 7L; }
        @Override public int schemaVersion() { return 9; }
    }

    /// What a record says, for comparing.
    private record Seen(int kind, long orderId, long fillId, int accountId, int instrumentId, int side, long price,
                        long quantity) {
    }

    private static List<Seen> read(final RfqSettlementJournal records, final long after) {
        List<Seen> seen = new ArrayList<>();
        try (SettlementRecordReader reader = records.openAfter(after)) {
            while (reader.next()) {
                seen.add(new Seen(reader.kind(), reader.orderId(), reader.fillId(), reader.accountId(),
                        reader.instrumentId(), reader.side(), reader.price(), reader.quantity()));
            }
        }
        return seen;
    }

    @Test
    void theTradeLegsAndCutsAreReadAndNothingElse() {
        InMemoryRfqEventJournal journal = new InMemoryRfqEventJournal(16);
        journal.append(new Event(1, 50L, 0L, 0, 3, 1, 0L, 0L));
        journal.append(new Event(RfqEvent.TRADE_EXECUTED, 50L, 77L, 9, 3, 1, 10_100L, 25L));
        journal.append(new Event(RfqEvent.EOD_CUT, 0L, 0L, 0, 0, 0, 20260105L, 0L));
        journal.append(new Event(RfqEvent.TRADE_EXECUTED, 51L, 78L, 4, 3, 2, 10_200L, 5L));
        RfqSettlementJournal records = new RfqSettlementJournal(journal);

        assertThat(records.isDurable()).isTrue();
        assertThat(records.lastPosition()).isEqualTo(journal.lastPosition());
        assertThat(read(records, 0L)).containsExactly(
                new Seen(SettlementRecordReader.FILL, 50L, 77L, 9, 3, 1, 10_100L, 25L),
                new Seen(SettlementRecordReader.CUT, 0L, 0L, 0, 0, 0, 20260105L, SettlementRecordReader.ANY_EARLIER),
                new Seen(SettlementRecordReader.FILL, 51L, 78L, 4, 3, 2, 10_200L, 5L));

        long cut;
        try (SettlementRecordReader reader = records.openAfter(0L)) {
            reader.next();
            reader.next();
            cut = reader.position();
        }
        assertThat(read(records, cut)).extracting(Seen::fillId).containsExactly(78L);

        records.reset();
        assertThat(read(records, 0L)).as("what the journal held at the reset is no longer read").isEmpty();
        // T-0599 (ADR 062, section 4): a leg 0.1.28 journaled (schema version 9, no account) is left out.
        journal.append(new OldLeg(60L, 90L));
        journal.append(new Event(RfqEvent.TRADE_EXECUTED, 52L, 79L, 4, 3, 2, 10_300L, 1L));
        assertThat(read(records, 0L)).extracting(Seen::fillId).containsExactly(79L);
        assertThat(RfqSettlementJournal.isWithoutAccount(10)).isFalse();
        assertThat(RfqSettlementJournal.isWithoutAccount(0)).as("never encoded: not an old one").isFalse();
    }
}
