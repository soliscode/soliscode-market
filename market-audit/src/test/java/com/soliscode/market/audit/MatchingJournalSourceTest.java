/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0307 (ADR 049 §4): matching's journal as an audit source: after a kept position it records
/// each execution; T-0524: on the first start (no position kept) it records from the first event kept.
@Tag("unit")
class MatchingJournalSourceTest {

    /// A queue of fills at positions 1, 2, …; `failAt` throws when that position is read.
    private static final class Queue {
        final List<MatchingEvent> events = new ArrayList<>();
        long failAt = -1L;
        int opened;

        EventLogTailer openAfter(final long after) {
            opened++;
            return new EventLogTailer() {
                long at = after;

                @Override
                public @Nullable MatchingEvent poll() {
                    if (at >= events.size()) {
                        return null;
                    }
                    if (at + 1 == failAt) {
                        failAt = -1L;
                        throw new IllegalStateException("corrupt entry");
                    }
                    return events.get((int) at++);
                }

                @Override
                public long currentPosition() {
                    return at;
                }
            };
        }
    }

    private static Queue queueOf(final int fills) {
        Queue q = new Queue();
        for (int i = 1; i <= fills; i++) {
            q.events.add(AuditFixtures.fill(2, i, 100L + i, 4, 0, 1L, 10L));
        }
        return q;
    }

    @Test
    @DisplayName("after a kept position each execution is recorded with its position")
    void afterAKeptPositionEachExecutionIsRecordedWithItsPosition() {
        Queue q = queueOf(3);
        MatchingJournalSource source = new MatchingJournalSource(q::openAfter, 1L, TradeDateFunction.UTC);

        List<AuditRecord> records = new ArrayList<>();
        assertThat(source.poll(records, 10)).isEqualTo(2);

        assertThat(AuditFixtures.trades(records)).extracting(TradeRecord::tradeId).containsExactly(2L, 3L);
        assertThat(AuditFixtures.trades(records)).extracting(TradeRecord::position).containsExactly(2L, 3L);
        assertThat(source.position()).isEqualTo(3L);
    }

    @Test
    @DisplayName("T-0524 (#493's finding 2): with no position kept, the first start records from the first event kept")
    void theFirstStartRecordsFromTheFirstEventKept() {
        Queue q = queueOf(3);
        MatchingJournalSource source = new MatchingJournalSource(q::openAfter, -1L, TradeDateFunction.UTC);

        List<AuditRecord> records = new ArrayList<>();
        assertThat(source.poll(records, 10)).isEqualTo(3);
        assertThat(AuditFixtures.trades(records)).extracting(TradeRecord::tradeId).containsExactly(1L, 2L, 3L);
        assertThat(source.position()).isEqualTo(3L);

        q.events.add(AuditFixtures.fill(2, 4L, 104L, 4, 0, 1L, 10L));
        source.poll(records, 10);
        assertThat(AuditFixtures.trades(records)).extracting(TradeRecord::tradeId).containsExactly(1L, 2L, 3L, 4L);
    }

    @Test
    @DisplayName("T-0524: a read that fails on the first start goes on from where it got to, losing nothing")
    void aReadThatFailsOnTheFirstStartGoesOnFromWhereItGotTo() {
        Queue q = queueOf(3);
        q.failAt = 2L;
        MatchingJournalSource source = new MatchingJournalSource(q::openAfter, -1L, TradeDateFunction.UTC);
        List<AuditRecord> records = new ArrayList<>();

        assertThatThrownBy(() -> source.poll(records, 10)).isInstanceOf(IllegalStateException.class);
        source.poll(records, 10);

        assertThat(AuditFixtures.trades(records)).extracting(TradeRecord::tradeId).containsExactly(1L, 2L, 3L);
        assertThat(source.position()).isEqualTo(3L);
    }
}
