/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.transport.codec.sbe.BestExecutionFixtures;
import com.soliscode.market.transport.codec.sbe.RfqBestExecutionCodec;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 048 (T-0306): the RFQ event journal and command log in Chronicle keep every entry, and an
/// event's position, across a reopen (a restart), so the ExecIDs derived from positions are the same
/// in every run.
@Tag("unit")
class ChronicleRfqStoresTest {

    @TempDir
    Path dir;

    private static RfqEventCodec.Journaled event(final long rfqId) {
        return new RfqEventCodec.Journaled(RfqEvent.TRADE_EXECUTED, 3, 0, rfqId, 9L, 1, 0, 100L, 10L, 0L, 0L, 0L,
                0L, -1, 0L, 11, 77L, "", 5, 1_700_000_000_000L);
    }

    @Test
    @DisplayName("positions and events survive a reopen and a reader resumes after a position")
    void positionsAndEventsSurviveAReopenAndAReaderResumesAfterAPosition() {
        List<Long> positions = new ArrayList<>();
        try (ChronicleRfqEventJournal journal = new ChronicleRfqEventJournal(dir.resolve("events"))) {
            positions.add(journal.append(event(1)));
            positions.add(journal.append(event(2)));
        }
        try (ChronicleRfqEventJournal journal = new ChronicleRfqEventJournal(dir.resolve("events"))) {
            positions.add(journal.append(event(3)));
            try (RfqEventReader all = journal.readerAfter(0L)) {
                List<Long> read = new ArrayList<>();
                RfqEvent e;
                while ((e = all.poll()) != null) {
                    read.add(all.position());
                    assertThat(e.participantId()).isEqualTo(11);
                    assertThat(e.tradeId()).isEqualTo(77L);
                }
                assertThat(read).containsExactlyElementsOf(positions);
            }
            try (RfqEventReader after = journal.readerAfter(positions.get(0))) {
                assertThat(after.poll()).extracting(RfqEvent::rfqId).isEqualTo(2L);
                assertThat(after.position()).isEqualTo(positions.get(1));
            }
        }
        assertThat(positions).isSorted().doesNotHaveDuplicates();
        assertThat(positions.get(2)).isLessThan(1L << 48);
    }

    @Test
    @DisplayName("the command log continues its numbering across a reopen")
    void theCommandLogContinuesItsNumberingAcrossAReopen() {
        RfqCommandCodec.Logged command = new RfqCommandCodec.Logged(1, 3, 0, 0, 0xFF, 1L, 0L, 1, 0L, 0L, 0L, 0L,
                10L, 0L, 0, 0L, 11, 0L, 0L, 0, List.of(), 0);
        try (ChronicleRfqCommandLog log = new ChronicleRfqCommandLog(dir.resolve("commands"))) {
            assertThat(log.lastSeqNo()).isZero();
            log.append(1L, 1_000L, command);
            log.append(2L, 1_001L, command);
        }
        try (ChronicleRfqCommandLog log = new ChronicleRfqCommandLog(dir.resolve("commands"))) {
            assertThat(log.lastSeqNo()).isEqualTo(2L);
            List<RfqCommandCodec.Logged> read = new ArrayList<>();
            log.read(read::add);
            assertThat(read).extracting(RfqCommandCodec.Logged::seqNo).containsExactly(1L, 2L);
            assertThat(read).extracting(RfqCommandCodec.Logged::timestampMs).containsExactly(1_000L, 1_001L);
        }
    }

    @Test
    @DisplayName("the command log keeps the dealer firms named and reads a version 9 entry as naming none")
    void theCommandLogKeepsTheDealerFirmsNamedAndReadsAVersion9EntryAsNamingNone() {
        RfqCommandCodec.Logged named = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 1L, 0L, 1, 0L, 0L, 0L, 0L,
                10L, 0L, 0, 0L, 11, 0L, 0L, 4, List.of(2, 5, 6), 9);
        Path commands = dir.resolve("commands-v9");
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(commands).rollCycle(LegacyRollCycles.DAILY).build()) {
            // An entry as version 9 wrote it: the 112-byte block alone.
            UnsafeBuffer block = new UnsafeBuffer(new byte[RfqCommandCodec.length(0)]);
            RfqCommandCodec.Logged plain = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 1L, 0L, 1, 0L, 0L, 0L, 0L,
                    10L, 0L, 0, 0L, 11, 0L, 0L, 0, List.of(), 0);
            new RfqCommandCodec().encode(plain, 1L, 1_000L, block, 0);
            try (DocumentContext dc = queue.acquireAppender().writingDocument()) {
                dc.wire().bytes().write(block.byteArray(), 0, RfqCommandCodec.VERSION_9_LENGTH);
            }
        }
        try (ChronicleRfqCommandLog log = new ChronicleRfqCommandLog(commands)) {
            assertThat(log.lastSeqNo()).isEqualTo(1L);
            log.append(2L, 1_001L, named);
            assertThat(log.lastSeqNo()).isEqualTo(2L);
            List<RfqCommandCodec.Logged> read = new ArrayList<>();
            log.read(read::add);
            assertThat(read).extracting(RfqCommandCodec.Logged::seqNo).containsExactly(1L, 2L);
            assertThat(read.get(0).namedDealerCount()).isZero();
            assertThat(read.get(0).firmId()).isZero();
            assertThat(read.get(1).namedDealers()).containsExactly(2, 5, 6);
            assertThat(read.get(1).firmId()).isEqualTo(4);
            assertThat(read.get(0).accountId()).isZero();
            assertThat(read.get(1).accountId()).isEqualTo(9);
        }
    }

    /// T-0307: an event release 0.1.28 wrote (no marker, the 96-byte block, then its text), read back
    /// through the journal beside one written now: both whole, the old one's account and time 0.
    @Test
    @DisplayName("the event journal reads a version 9 entry with its text beside a new one")
    void theEventJournalReadsAVersion9EntryWithItsTextBesideANewOne() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled old = new RfqEventCodec.Journaled(RfqEvent.ENDED_RECORD, 0, 0, 42L, 7L, 9, 1,
                101_000_000_000L, 5_000L, 102_000_000_000L, 0L, 0L, 0L, -1, 0L, 12, 0L, "Venue restarted", 0, 0L);
        Path events = dir.resolve("events-v9");
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(events).rollCycle(LegacyRollCycles.DAILY).build()) {
            UnsafeBuffer encoded = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH]);
            int length = codec.encode(old, encoded, 0);
            int text = RfqEventCodec.PREFIX_LENGTH
                    + com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder.BLOCK_LENGTH;
            try (DocumentContext dc = queue.acquireAppender().writingDocument()) {
                dc.wire().bytes().write(encoded.byteArray(), RfqEventCodec.PREFIX_LENGTH,
                        RfqEventCodec.VERSION_9_BLOCK_LENGTH);
                dc.wire().bytes().write(encoded.byteArray(), text, length - text);
            }
        }
        try (ChronicleRfqEventJournal journal = new ChronicleRfqEventJournal(events)) {
            journal.append(event(2));
            try (RfqEventReader reader = journal.readerAfter(0L)) {
                RfqEvent then = reader.poll();
                assertThat(then).usingRecursiveComparison().ignoringFields("schemaVersion").isEqualTo(old);
                assertThat(then).extracting(RfqEvent::schemaVersion).isEqualTo(9);
                RfqEvent now = reader.poll();
                assertThat(now).isNotNull();
                assertThat(now.accountId()).isEqualTo(5);
                assertThat(now.transactTimeMs()).isEqualTo(1_700_000_000_000L);
                assertThat(now.rfqId()).isEqualTo(2L);
            }
        }
    }

    /// T-0309: a best-execution entry at its caps, between ordinary ones, reads back whole and in
    /// order, across a reopen; the reused view's later contents are not what was journaled.
    @Test
    @DisplayName("a best execution entry between ordinary ones reads back whole and in order")
    void aBestExecutionEntryBetweenOrdinaryOnesReadsBackWholeAndInOrder() {
        RfqBestExecution longest = BestExecutionFixtures.record(2L, RfqBestExecutionCodec.MAX_DEALERS,
                RfqBestExecutionCodec.MAX_QUOTES, "e".repeat(RfqBestExecutionCodec.MAX_TEXT_BYTES));
        BestExecutionFixtures.MutableView view = new BestExecutionFixtures.MutableView(longest);
        List<Long> positions = new ArrayList<>();
        try (ChronicleRfqEventJournal journal = new ChronicleRfqEventJournal(dir.resolve("events"))) {
            positions.add(journal.append(event(1)));
            positions.add(journal.append(new BestExecutionFixtures.ReusedEvent(view)));
            view.change(99L, "changed", 1L);
            positions.add(journal.append(event(3)));
        }
        try (ChronicleRfqEventJournal journal = new ChronicleRfqEventJournal(dir.resolve("events"));
             RfqEventReader reader = journal.readerAfter(0L)) {
            RfqEvent first = reader.poll();
            assertThat(first).extracting(RfqEvent::rfqId).isEqualTo(1L);
            RfqEvent second = reader.poll();
            assertThat(reader.position()).isEqualTo(positions.get(1));
            assertThat(second).isInstanceOf(RfqBestExecutionEvent.class);
            assertThat(second.schemaVersion()).isEqualTo(RfqEventCodec.SCHEMA_VERSION);
            assertThat(((RfqBestExecutionEvent) second).record()).isEqualTo(longest);
            RfqEvent third = reader.poll();
            assertThat(third).extracting(RfqEvent::rfqId).isEqualTo(3L);
            assertThat(third.participantId()).isEqualTo(11);
            assertThat(reader.poll()).isNull();
            assertThat(journal.lastPosition()).isEqualTo(positions.get(2));
        }
    }

    /// T-0355: the command log keeps an RFQ list's command with its lines, after a single request's.
    @Test
    @DisplayName("the command log keeps a list command with its lines")
    void theCommandLogKeepsAListCommandWithItsLines() {
        RfqCommandCodec.Logged single = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 1L, 0L, 1, 0L, 0L, 0L, 0L,
                10L, 0L, 0, 0L, 11, 0L, 0L, 4, List.of(2), 0);
        List<RfqCommandCodec.Line> lines = List.of(
                new RfqCommandCodec.Line(3L, 1, 0, 10L, 0L, 1, 0, List.of(2, 5), 1),
                new RfqCommandCodec.Line(4L, 2, 1, 20L, 0L, 1, 9, List.of(), 2));
        RfqCommandCodec.Logged list = new RfqCommandCodec.Logged(1, 3, 0, 0, 0xFF, 2L, 0L, 0, 0L, 0L, 0L, 0L,
                0L, 0L, 0, 0L, 11, 0L, 0L, 4, List.of(), 0, lines);
        try (ChronicleRfqCommandLog log = new ChronicleRfqCommandLog(dir.resolve("commands-list"))) {
            log.append(1L, 1_000L, single);
            log.append(2L, 1_001L, list);
        }
        try (ChronicleRfqCommandLog log = new ChronicleRfqCommandLog(dir.resolve("commands-list"))) {
            assertThat(log.lastSeqNo()).isEqualTo(2L);
            List<RfqCommandCodec.Logged> read = new ArrayList<>();
            log.read(read::add);
            assertThat(read.get(0).lineCount()).isZero();
            assertThat(read.get(0).namedDealers()).containsExactly(2);
            assertThat(read.get(1).lines()).isEqualTo(lines);
        }
    }

    /// A scan visits the commands in order, with their numbers, until the visitor stops it.
    @Test
    @DisplayName("the command log scan visits each command in order until the visitor stops")
    void theCommandLogScanVisitsEachCommandInOrderUntilTheVisitorStops() {
        RfqCommandCodec.Logged command = new RfqCommandCodec.Logged(1, 3, 0, 0, 0xFF, 1L, 0L, 1, 0L, 0L, 0L, 0L,
                10L, 0L, 0, 0L, 11, 0L, 0L, 0, List.of(), 0);
        try (ChronicleRfqCommandLog log = new ChronicleRfqCommandLog(dir.resolve("commands-scan"))) {
            List<Long> empty = new ArrayList<>();
            log.scan((seqNo, c) -> empty.add(seqNo));
            assertThat(empty).isEmpty();

            for (long seqNo = 1; seqNo <= 3; seqNo++) {
                log.append(seqNo, 1_000L + seqNo, command);
            }
            List<Long> all = new ArrayList<>();
            log.scan((seqNo, c) -> all.add(seqNo));
            assertThat(all).containsExactly(1L, 2L, 3L);

            List<Long> firstTwo = new ArrayList<>();
            log.scan((seqNo, c) -> {
                firstTwo.add(seqNo);
                return seqNo < 2L;
            });
            assertThat(firstTwo).as("stopped after the visitor said so").containsExactly(1L, 2L);
        }
    }

    /// T-0309: the venue time of the last command logged, 0 for an empty log.
    @Test
    @DisplayName("the command log gives the time of its last command")
    void theCommandLogGivesTheTimeOfItsLastCommand() {
        RfqCommandCodec.Logged command = new RfqCommandCodec.Logged(1, 3, 0, 0, 0xFF, 1L, 0L, 1, 0L, 0L, 0L, 0L,
                10L, 0L, 0, 0L, 11, 0L, 0L, 0, List.of(), 0);
        try (ChronicleRfqCommandLog log = new ChronicleRfqCommandLog(dir.resolve("commands"))) {
            assertThat(log.lastTimestampMs()).isZero();
            log.append(1L, 1_000L, command);
            log.append(2L, 1_700_000_000_042L, command);
            assertThat(log.lastTimestampMs()).isEqualTo(1_700_000_000_042L);
        }
        try (ChronicleRfqCommandLog log = new ChronicleRfqCommandLog(dir.resolve("commands"))) {
            assertThat(log.lastTimestampMs()).isEqualTo(1_700_000_000_042L);
            assertThat(log.lastSeqNo()).isEqualTo(2L);
        }
    }
}
