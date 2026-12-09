/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.rfq.RfqTradeReporter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0617 (ADR 067, sections 2 and 3): a gateway's reader of RFQ's output: positions are record numbers; its start
/// knows RFQ's log from the first record and splits there at the reported position (a fresh file, or a position of
/// another log, from the first record); it waits for the output's end while it catches up, never after; it prints
/// each trade once, from its first leg, and none while it catches up.
@Tag("unit")
class RfqOutputEventsTest {

    private static final long LOG = 0x51L;
    private static final long LONG = TimeUnit.SECONDS.toNanos(10);

    @TempDir
    Path dir;

    private final List<Long> printed = new ArrayList<>();
    private final RfqTradeReporter prints = new RfqTradeReporter(
            (instrumentId, tradeId, price, quantity, bought, nanos) -> printed.add(tradeId), () -> true);

    /// An RFQ event of a type, a trade id and a record number.
    private record Ev(int eventType, long tradeId, long recordNumber) implements RfqEvent {
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long rfqId() { return 4L; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 1; }
        @Override public int side() { return 0; }
        @Override public long price() { return 100L; }
        @Override public long quantity() { return 5L; }
        @Override public long logIncarnation() { return LOG; }
    }

    /// The output as a test gives it: each poll gives one batch of records; caught up once every batch is given.
    private static class FakeSource implements RfqOutputEvents.Source {
        final ArrayDeque<List<Ev>> batches = new ArrayDeque<>();
        final long log;
        @Nullable RfqOutputEvents reader;
        @Nullable String failure;
        boolean caughtUp;
        boolean started;
        boolean closed;

        FakeSource(final long logArg) {
            this.log = logArg;
        }

        FakeSource batch(final Ev... events) {
            batches.add(List.of(events));
            return this;
        }

        @Override
        public void startPolled() {
            started = true;
        }

        @Override
        public int poll() {
            List<Ev> batch = batches.poll();
            if (batch == null) {
                caughtUp = true;
                return 0;
            }
            for (final Ev event : batch) {
                RfqOutputEvents r = reader;
                if (r != null) {
                    r.onEvent(new Place(log, log, RfqProtocol.SHARD, event.recordNumber(), 1, event.recordNumber(),
                            event.recordNumber() * 64L), event);
                }
            }
            return batch.size();
        }

        @Override
        public boolean caughtUp() {
            return caughtUp;
        }

        @Override
        public @Nullable String failure() {
            return failure;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private RfqOutputEvents reader(final FakeSource source, final long timeout) {
        RfqOutputEvents reader = new RfqOutputEvents(RfqGatewayDir.open(dir.toString()), prints, timeout);
        source.reader = reader;
        return reader;
    }

    private static Ev event(final long record) {
        return new Ev(RfqEvent.RFQ_ENDED, 0L, record);
    }

    private static Ev leg(final long tradeId, final long record) {
        return new Ev(RfqEvent.TRADE_EXECUTED, tradeId, record);
    }

    @Test
    @DisplayName("a fresh file takes in the whole output at the start (none of it delivered); positions are record "
            + "numbers")
    void aFreshFileTakesInTheWholeOutput() {
        FakeSource source = new FakeSource(LOG).batch(event(1), event(2)).batch(event(3));
        try (RfqOutputEvents reader = reader(source, LONG)) {
            assertThat(reader.start(source)).as("to the output's end").isEqualTo(RfqGatewayDir.TO_THE_END);
            assertThat(source.started).isTrue();
            assertThat(reader.startPosition()).isEqualTo(RfqGatewayDir.TO_THE_END);
            List<Long> read = new ArrayList<>();
            while (reader.poll() != null) {
                read.add(reader.position());
            }
            assertThat(read).containsExactly(1L, 2L, 3L);
            assertThat(reader.poll()).as("caught up: it no longer waits").isNull();
        }
        assertThat(source.closed).isTrue();
    }

    @Test
    @DisplayName("the reported position of this log is where the start splits; another log's reads to the end")
    void theReportedPositionOfThisLogIsKept() {
        FakeSource first = new FakeSource(LOG).batch(event(1), event(2), event(3));
        try (RfqOutputEvents reader = reader(first, LONG)) {
            reader.start(first);
            reader.reported(2L);
        }
        FakeSource again = new FakeSource(LOG).batch(event(1), event(2), event(3));
        try (RfqOutputEvents reader = reader(again, LONG)) {
            assertThat(reader.start(again)).as("the same log: its reported position").isEqualTo(2L);
        }
        FakeSource other = new FakeSource(0x99L).batch(event(1));
        try (RfqOutputEvents reader = reader(other, LONG)) {
            assertThat(reader.start(other)).as("another log: to the output's end").isEqualTo(RfqGatewayDir.TO_THE_END);
        }
        FakeSource back = new FakeSource(LOG).batch(event(1));
        try (RfqOutputEvents reader = reader(back, LONG)) {
            assertThat(reader.start(back)).as("the position was replaced with the other log's")
                    .isEqualTo(RfqGatewayDir.TO_THE_END);
        }
    }

    @Test
    @DisplayName("an output with no event delivers the first, once one comes")
    void anEmptyOutputDeliversFromTheFirst() {
        FakeSource first = new FakeSource(LOG).batch(event(1));
        try (RfqOutputEvents reader = reader(first, LONG)) {
            reader.start(first);
            reader.reported(1L);
        }
        // A new log whose recording holds the gateway's fence only (no event yet): the log is named, and taken to
        // its end at the start.
        FakeSource empty = new FakeSource(0x99L) {
            @Override
            public long firstIncarnation() {
                return 0x99L;
            }
        };
        try (RfqOutputEvents reader = reader(empty, LONG)) {
            assertThat(reader.start(empty)).isEqualTo(RfqGatewayDir.TO_THE_END);
            assertThat(reader.poll()).isNull();
            empty.batch(event(1));
            assertThat(reader.poll()).isNotNull();
            assertThat(reader.position()).isEqualTo(1L);
        }
        FakeSource again = new FakeSource(0x99L).batch(event(1));
        try (RfqOutputEvents reader = reader(again, LONG)) {
            assertThat(reader.start(again)).as("the old log's position was replaced at the new log's first record")
                    .isZero();
        }
    }

    /// T-0617 (ADR 067, section 6): once the start has read RFQ's output to its end, the take-up is told the
    /// highest count of this producer's venue command ids RFQ took; other producers' are left out; told once.
    @Test
    @DisplayName("the start takes up the highest count of this producer's venue command ids in RFQ's output")
    void theStartTakesUpThisProducersHighestVenueId() {
        FakeSource source = new FakeSource(LOG).batch(
                new Ev(RfqEvent.VENUE_COMMAND_TAKEN, com.soliscode.market.api.VenueCommandIds.of(3, 12L), 1),
                new Ev(RfqEvent.VENUE_COMMAND_TAKEN, com.soliscode.market.api.VenueCommandIds.of(4, 99L), 2),
                new Ev(RfqEvent.VENUE_COMMAND_TAKEN, com.soliscode.market.api.VenueCommandIds.of(3, 7L), 3));
        List<Long> takenUp = new ArrayList<>();
        try (RfqOutputEvents reader = reader(source, LONG)) {
            reader.takeUpVenueIds(3, takenUp::add);
            reader.start(source);
            assertThat(takenUp).as("not before the output is read to its end").isEmpty();
            while (reader.poll() != null) {
                // the catch-up
            }
            assertThat(takenUp).containsExactly(12L);
            source.batch(new Ev(RfqEvent.VENUE_COMMAND_TAKEN, com.soliscode.market.api.VenueCommandIds.of(3, 13L),
                    4));
            while (reader.poll() != null) {
                // live
            }
            assertThat(takenUp).as("once").containsExactly(12L);
        }
    }

    @Test
    @DisplayName("each trade is printed once from its first leg, and none while catching up")
    void eachTradeIsPrintedOnceAndNoneWhileCatchingUp() {
        FakeSource source = new FakeSource(LOG).batch(leg(1L, 1), leg(1L, 2));
        try (RfqOutputEvents reader = reader(source, LONG)) {
            reader.start(source);
            while (reader.poll() != null) {
                // the catch-up
            }
            assertThat(printed).as("the past is not printed again").isEmpty();

            source.batch(leg(2L, 3), leg(2L, 4), event(5), leg(3L, 6));
            source.batch(leg(3L, 7));
            while (reader.poll() != null) {
                // live
            }
            assertThat(printed).containsExactly(2L, 3L);
        }
    }

    /// T-0617 (ADR 067, section 2, as built; the branch review): after a restart, a follower whose recording ends
    /// before the reported position is behind: the start waits for the records up to it, which are not delivered or
    /// printed again, and refuses past its time-out.
    @Test
    @DisplayName("the start waits for the reported position on a follower behind it, and refuses past its time-out")
    void theStartWaitsForTheReportedPosition() {
        FakeSource first = new FakeSource(LOG).batch(leg(1L, 1), leg(1L, 2), leg(2L, 3), leg(2L, 4));
        try (RfqOutputEvents reader = reader(first, LONG)) {
            reader.start(first);
            reader.reported(4L);
        }
        printed.clear();
        LateSource behind = new LateSource(List.of(leg(2L, 3), leg(2L, 4), event(5)));
        behind.batch(leg(1L, 1), leg(1L, 2));
        try (RfqOutputEvents reader = reader(behind, LONG)) {
            assertThat(reader.start(behind)).isEqualTo(4L);
            List<Long> read = new ArrayList<>();
            RfqEvent event;
            while ((event = reader.poll()) != null) {
                read.add(event.recordNumber());
            }
            assertThat(read).as("the start reads to the reported position, then on").containsExactly(1L, 2L, 3L, 4L,
                    5L);
            assertThat(printed).as("nothing the start read is printed").isEmpty();
        }
        FakeSource short1 = new FakeSource(LOG).batch(leg(1L, 1), leg(1L, 2));
        try (RfqOutputEvents reader = reader(short1, TimeUnit.MILLISECONDS.toNanos(300))) {
            assertThat(reader.start(short1)).isEqualTo(4L);
            assertThatThrownBy(() -> {
                while (reader.poll() != null) {
                    // the start
                }
            }).hasMessageContaining("read to record 2 in time, not to record 4");
        }
    }

    /// Codex's branch review (pass 2): a follower whose recording holds control records only still names RFQ's log,
    /// so a restarted gateway keeps its reported position and waits for it; and one that reported a position waits
    /// for a record of a log rather than take an output with none as empty.
    @Test
    @DisplayName("a recording of control records only keeps the reported position; none at all is waited for")
    void controlRecordsOnlyKeepTheReportedPosition() {
        FakeSource first = new FakeSource(LOG).batch(event(1), event(2), event(3));
        try (RfqOutputEvents reader = reader(first, LONG)) {
            reader.start(first);
            reader.reported(3L);
        }
        LateSource controlOnly = new LateSource(List.of(event(1), event(2), event(3), event(4))) {
            @Override
            public long firstIncarnation() {
                return LOG;
            }
        };
        try (RfqOutputEvents reader = reader(controlOnly, LONG)) {
            assertThat(reader.start(controlOnly)).as("the log named by its control records: its position")
                    .isEqualTo(3L);
            List<Long> read = new ArrayList<>();
            RfqEvent event;
            while ((event = reader.poll()) != null) {
                read.add(event.recordNumber());
            }
            assertThat(read).containsExactly(1L, 2L, 3L, 4L);
        }
        FakeSource none = new FakeSource(LOG);
        try (RfqOutputEvents reader = reader(none, TimeUnit.MILLISECONDS.toNanos(300))) {
            assertThatThrownBy(() -> reader.start(none)).hasMessageContaining("not read to its end in time");
        }
    }

    /// A follower behind: caught up at the end of its batches, then gives the late records.
    private static class LateSource extends FakeSource {
        private @Nullable List<Ev> late;

        LateSource(final List<Ev> lateArg) {
            super(LOG);
            this.late = lateArg;
        }

        @Override
        public int poll() {
            List<Ev> pending = late;
            if (batches.isEmpty() && caughtUp && pending != null) {
                late = null;
                batches.add(pending);
            }
            return super.poll();
        }
    }

    @Test
    @DisplayName("a failure, or no end in time, refuses the start; live, a failure is reported once")
    void aFailureRefusesTheStart() {
        FakeSource failed = new FakeSource(LOG);
        failed.failure = "no member";
        try (RfqOutputEvents reader = reader(failed, LONG)) {
            assertThatThrownBy(() -> reader.start(failed)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("no member");
        }
        FakeSource slow = new FakeSource(LOG) {
            @Override
            public int poll() {
                return 0;
            }
        };
        try (RfqOutputEvents reader = reader(slow, 0L)) {
            assertThatThrownBy(() -> reader.start(slow)).hasMessageContaining("not read to its end in time");
        }
        FakeSource live = new FakeSource(LOG).batch(event(1));
        try (RfqOutputEvents reader = reader(live, LONG)) {
            reader.start(live);
            assertThat(reader.poll()).isNotNull();
            assertThat(reader.poll()).isNull();
            live.failure = "lost";
            assertThat(reader.poll()).isNull();
            assertThat(reader.poll()).isNull();
        }
    }

    @Test
    @DisplayName("nothing is read before the start")
    void nothingIsReadBeforeTheStart() {
        FakeSource source = new FakeSource(LOG).batch(event(1));
        try (RfqOutputEvents reader = reader(source, LONG)) {
            assertThat(reader.poll()).isNull();
            assertThat(reader.position()).isZero();
        }
        assertThat(source.closed).isFalse();
    }
}
