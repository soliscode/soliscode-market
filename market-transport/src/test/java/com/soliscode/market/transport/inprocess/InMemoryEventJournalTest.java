/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 045 — the in-memory event journal (Topology A): matching writes, each reader reads every
/// event once, in order, from its own position; a slot a reader holds is not overwritten; the
/// writer waits only when the slowest reader is a whole ring behind.
@Tag("unit")
class InMemoryEventJournalTest {

    @Test
    @DisplayName("appended events are copied and read in order each once")
    void appendedEventsAreCopiedAndReadInOrderEachOnce() {
        InMemoryEventJournal journal = new InMemoryEventJournal(8);
        EventLogTailer reader = journal.reader(0L);
        MutableMatchingEvent reused = new MutableMatchingEvent();
        for (long orderId = 1; orderId <= 5; orderId++) {
            assertThat(journal.append(reused.orderId(orderId).clOrdId("C-" + orderId))).isEqualTo(orderId);
        }
        List<String> seen = new ArrayList<>();
        MatchingEvent event;
        while ((event = reader.poll()) != null) {
            seen.add(event.orderId() + ":" + event.clOrdId() + "@" + reader.currentPosition());
        }
        assertThat(seen).containsExactly("1:C-1@1", "2:C-2@2", "3:C-3@3", "4:C-4@4", "5:C-5@5");
        assertThat(reader.tailPosition()).isEqualTo(5L);
    }

    @Test
    @DisplayName("each reader reads from its own position")
    void eachReaderReadsFromItsOwnPosition() {
        InMemoryEventJournal journal = new InMemoryEventJournal(8);
        EventLogTailer first = journal.reader(0L);
        MutableMatchingEvent event = new MutableMatchingEvent();
        journal.append(event.orderId(1L));
        journal.append(event.orderId(2L));
        EventLogTailer second = journal.reader(1L);

        assertThat(first.poll().orderId()).isEqualTo(1L);
        assertThat(second.poll().orderId()).isEqualTo(2L);
        assertThat(second.poll()).isNull();
        assertThat(first.poll().orderId()).isEqualTo(2L);
    }

    @Test
    @DisplayName("a slot a reader holds is not overwritten the writer waits for it")
    void aSlotAReaderHoldsIsNotOverwrittenTheWriterWaitsForIt() throws Exception {
        InMemoryEventJournal journal = new InMemoryEventJournal(4);
        EventLogTailer reader = journal.reader(0L);
        MutableMatchingEvent event = new MutableMatchingEvent();
        for (long orderId = 1; orderId <= 4; orderId++) {
            journal.append(event.orderId(orderId));
        }
        MatchingEvent held = reader.poll();
        Thread writer = new Thread(() -> journal.append(new MutableMatchingEvent().orderId(5L)));
        writer.start();
        writer.join(200);
        assertThat(writer.isAlive()).as("the writer waits: the ring is full and slot 1 is held").isTrue();
        assertThat(held.orderId()).isEqualTo(1L);
        assertThat(journal.writerWaits()).isEqualTo(1L);

        reader.poll(); // done with event 1: its slot is free
        writer.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(writer.isAlive()).isFalse();
        List<Long> rest = new ArrayList<>();
        MatchingEvent next;
        while ((next = reader.poll()) != null) {
            rest.add(next.orderId());
        }
        assertThat(rest).containsExactly(3L, 4L, 5L);
    }

    @Test
    @DisplayName("with no reader the writer never waits")
    void withNoReaderTheWriterNeverWaits() {
        InMemoryEventJournal journal = new InMemoryEventJournal(2);
        for (long orderId = 1; orderId <= 100; orderId++) {
            journal.append(new MutableMatchingEvent().orderId(orderId));
        }
        assertThat(journal.writerWaits()).isZero();
        assertThat(journal.tail()).isEqualTo(100L);
    }

    @Test
    @DisplayName("a closed reader holds the writer back no longer")
    void aClosedReaderHoldsTheWriterBackNoLonger() {
        InMemoryEventJournal journal = new InMemoryEventJournal(2);
        EventLogTailer reader = journal.reader(0L);
        reader.close();
        for (long orderId = 1; orderId <= 10; orderId++) {
            journal.append(new MutableMatchingEvent().orderId(orderId));
        }
        assertThat(journal.writerWaits()).isZero();
    }

    @Test
    @DisplayName("many more events than slots each arrives once in order")
    void manyMoreEventsThanSlotsEachArrivesOnceInOrder() throws Exception {
        InMemoryEventJournal journal = new InMemoryEventJournal(16);
        EventLogTailer reader = journal.reader(0L);
        int total = 20_000;
        List<Long> seen = new ArrayList<>();
        Thread consumer = new Thread(() -> {
            while (seen.size() < total) {
                MatchingEvent e = reader.poll();
                if (e != null) {
                    seen.add(e.orderId());
                }
            }
        });
        consumer.start();
        MutableMatchingEvent event = new MutableMatchingEvent();
        for (long orderId = 1; orderId <= total; orderId++) {
            journal.append(event.orderId(orderId));
        }
        consumer.join(10_000);
        assertThat(seen).hasSize(total);
        for (int i = 0; i < total; i++) {
            assertThat(seen.get(i)).isEqualTo(i + 1L);
        }
    }
}
