/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandLogReplayer;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0404 — a command logged before a stop that did not get to write (all) its records to the event
/// log has them written by recovery, each once, in order.
///
/// A reference venue applies a scenario with nothing stopped and its event log is read back. The
/// same scenario is then applied by a venue that stops (a [EventLogWriter.SimulatedStop]) at a given
/// point: after a command's log append and before it is applied, or after some of a command's
/// records. A fresh venue recovers over the same command log and event log, and the event log's
/// counted records (each with its command and index) must equal the reference's, record for record.
@Tag("integration")
class MissingEventsRecoveryTest {

    private static final int I1 = 1;
    private static final int I2 = 2;
    private static final int I3 = 3;
    private static final long PX = 100_0000L;
    private static final long TICK = 1_0000L;

    @TempDir
    private Path dir;

    /// The scenario: resting asks, a sweep through three of them (fills on both sides), orders on two
    /// instruments, a cancel, a fan-out kill switch, a fan-out phase change, and an order for an
    /// instrument not created at start (its processor is made inside the command).
    private static List<MatchingCommand> scenario() {
        return List.of(
                sell(101, I1, PX, 10),
                sell(102, I1, PX + TICK, 10),
                sell(103, I1, PX + 2 * TICK, 10),
                buy(201, I1, PX + 2 * TICK, 30),           // 4: the sweep
                buy(202, I2, PX, 5),
                cancel(202, I2),                            // 6
                buy(203, I1, PX - TICK, 5),
                buy(204, I2, PX - TICK, 5),
                new MutableMatchingCommand()                // 9: the kill switch, on both instruments
                        .commandType(CommandType.KILL_SWITCH_FIRM.wireValue()).instrumentId(-1).firmId(1),
                new MutableMatchingCommand()                // 10: a release, so that later orders trade
                        .commandType(CommandType.KILL_SWITCH_RELEASE.wireValue()).instrumentId(-1).firmId(1)
                        .quantity(KillSwitchScope.FIRM.wireValue()),
                transition(-1, TradingState.HALTED),        // 11: a phase change on both instruments
                transition(-1, TradingState.CONTINUOUS),
                buy(301, I3, PX, 5));                       // 13: creates instrument 3
    }

    @Test
    @DisplayName("a command logged but never applied has all its records written by recovery")
    void aCommandLoggedButNeverAppliedHasAllItsRecordsWritten() {
        assertRecovered(4, Stop.afterLogging());
        assertRecovered(6, Stop.afterLogging());
    }

    @Test
    @DisplayName("a sweep stopped after some of its fills has the rest written, none twice")
    void aSweepStoppedAfterSomeOfItsFillsHasTheRestWritten() {
        for (int k = 1; k < 7; k++) {
            assertRecovered(4, Stop.afterRecords(k));
        }
    }

    @Test
    @DisplayName("a fan-out command stopped part way has the rest written, its kill-switch ack included")
    void aFanOutCommandStoppedPartWayHasTheRestWritten() {
        for (int k = 1; k < 3; k++) {
            assertRecovered(9, Stop.afterRecords(k));
            assertRecovered(11, Stop.afterRecords(k));
        }
    }

    @Test
    @DisplayName("a command that creates an instrument, stopped after its first record, has the rest written")
    void aCommandThatCreatesAnInstrumentHasTheRestWritten() {
        assertRecovered(13, Stop.afterRecords(1));
        assertRecovered(13, Stop.afterLogging());
    }

    @Test
    @DisplayName("a second stop while recovery writes is recovered the same way")
    void aSecondStopWhileRecoveryWritesIsRecoveredTheSameWay() {
        List<MatchingCommand> scenario = scenario();
        List<Rec> expected = reference(scenario.subList(0, 4));
        CommandLog commands = new CommandLog();
        Path events = dir.resolve("stopped");
        runUntilStop(events, commands, scenario.subList(0, 4), 4, Stop.afterRecords(1));

        try (Venue recovering = new Venue(events, commands, true)) {
            recovering.log.failAfterAppends(2);
            assertThatThrownBy(() -> recovering.recover(() -> true)).isInstanceOf(EventLogWriter.SimulatedStop.class);
        }
        try (Venue recovered = new Venue(events, commands, true)) {
            recovered.recover(() -> true);
            assertThat(counted(recovered.log)).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("with a snapshot newer than the last command with records, every later command is written")
    void withASnapshotNewerThanTheLastCommandWithRecords() {
        List<MatchingCommand> scenario = scenario();
        List<Rec> expected = reference(scenario.subList(0, 6));
        CommandLog commands = new CommandLog();
        Path events = dir.resolve("stopped");
        byte[] snapshot;
        try (Venue live = new Venue(events, commands, true)) {
            live.instruments.start();
            for (int i = 0; i < 5; i++) {
                live.shard.onCommand(scenario.get(i));
            }
            snapshot = live.snapshot();
            commands.stopAfterLogging(6);
            assertThatThrownBy(() -> live.shard.onCommand(scenario.get(5)))
                    .isInstanceOf(EventLogWriter.SimulatedStop.class);
        }
        VenueSnapshotStore snapshots = new VenueSnapshotStore(dir.resolve("snapshots"), 2);
        snapshots.write(5L, snapshot);
        try (Venue recovered = new Venue(events, commands, true)) {
            new MatchingRecoveryCoordinator(snapshots, commands, recovered.log, recovered.router, () -> true)
                    .recover();
            assertThat(counted(recovered.log)).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("the first command after a clean restart, stopped before its records, has them written")
    void theFirstCommandAfterACleanRestartHasItsRecordsWritten() {
        List<MatchingCommand> scenario = scenario();
        List<Rec> expected = reference(scenario.subList(0, 4));
        CommandLog commands = new CommandLog();
        Path events = dir.resolve("stopped");
        try (Venue live = new Venue(events, commands, true)) {
            live.instruments.start();
            for (int i = 0; i < 3; i++) {
                live.shard.onCommand(scenario.get(i));
            }
        }
        try (Venue restarted = new Venue(events, commands, true)) {
            restarted.recover(() -> true); // a fence, then the announcements: no counted record after it
            restarted.instruments.start();
            commands.stopAfterLogging(4);
            assertThatThrownBy(() -> restarted.shard.onCommand(scenario.get(3)))
                    .isInstanceOf(EventLogWriter.SimulatedStop.class);
        }
        try (Venue recovered = new Venue(events, commands, true)) {
            recovered.recover(() -> true);
            assertThat(counted(recovered.log)).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("a log whose tail was written before T-0404 is replayed silently, as before")
    void aLogWrittenBeforeTheStampIsReplayedSilently() {
        List<MatchingCommand> scenario = scenario();
        CommandLog commands = new CommandLog();
        Path events = dir.resolve("stopped");
        List<Rec> beforeStop;
        try (Venue live = new Venue(events, commands, true)) {
            live.instruments.start();
            for (int i = 0; i < 3; i++) {
                live.shard.onCommand(scenario.get(i));
            }
            appendOldFormatRecord(live.log);
            beforeStop = counted(live.log);
            commands.stopAfterLogging(4);
            assertThatThrownBy(() -> live.shard.onCommand(scenario.get(3)))
                    .isInstanceOf(EventLogWriter.SimulatedStop.class);
        }
        try (Venue recovered = new Venue(events, commands, true)) {
            recovered.recover(() -> true);
            assertThat(counted(recovered.log)).as("nothing of command 4 written").isEqualTo(beforeStop);
        }
    }

    @Test
    @DisplayName("without the stamp (the event log is not the journal), or without the lease, nothing is written")
    void withoutTheStampOrTheLeaseNothingIsWritten() {
        List<MatchingCommand> scenario = scenario();
        for (final boolean stamped : new boolean[] {false, true}) {
            CommandLog commands = new CommandLog();
            Path events = dir.resolve("stopped-" + stamped);
            runUntilStop(events, commands, scenario.subList(0, 4), 4, Stop.afterLogging());
            List<Rec> beforeStop;
            try (Venue reader = new Venue(events, new CommandLog(), stamped)) {
                beforeStop = counted(reader.log);
            }
            try (Venue recovered = new Venue(events, commands, stamped)) {
                recovered.recover(() -> false); // with the stamp, a lease not held
                assertThat(counted(recovered.log)).isEqualTo(beforeStop);
            }
        }
    }

    @Test
    @DisplayName("an event log ahead of the command log is left as it is")
    void anEventLogAheadOfTheCommandLogIsLeftAsItIs() {
        List<MatchingCommand> scenario = scenario();
        CommandLog commands = new CommandLog();
        Path events = dir.resolve("ahead");
        List<Rec> before;
        try (Venue live = new Venue(events, commands, true)) {
            live.instruments.start();
            for (int i = 0; i < 4; i++) {
                live.shard.onCommand(scenario.get(i));
            }
            before = counted(live.log);
        }
        try (Venue recovered = new Venue(events, commands.firstOnly(2), true)) {
            recovered.recover(() -> true); // the command log has lost the commands with records
            assertThat(counted(recovered.log)).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("a command whose replay does not match its last record or makes fewer events has no more written")
    void aCommandWhoseReplayDoesNotMatchItsLastRecordOrMakesFewerEventsHasNothingMoreWritten() {
        List<MatchingCommand> scenario = scenario();
        MatchingCommand[] replacements = {
            buy(201, I1, PX + 2 * TICK, 25), // the same order, another quantity: diverges
            cancel(999, I1),                 // one event where the log holds two: fewer
        };
        for (final MatchingCommand replacement : replacements) {
            CommandLog commands = new CommandLog();
            Path events = dir.resolve("replaced-" + System.nanoTime());
            runUntilStop(events, commands, scenario.subList(0, 4), 4, Stop.afterRecords(2));
            List<Rec> beforeStop;
            try (Venue reader = new Venue(events, new CommandLog(), true)) {
                beforeStop = counted(reader.log);
            }
            commands.replace(3, replacement);
            try (Venue recovered = new Venue(events, commands, true)) {
                recovered.recover(() -> true);
                assertThat(counted(recovered.log)).as("replaced by %s", replacement).isEqualTo(beforeStop);
            }
        }
    }

    // ---------------------------------------------------------------- harness

    /// Applies `scenario` up to command `stopAt`, stopping as `stop` says, then recovers and
    /// compares with the reference run of the same commands.
    private void assertRecovered(final int stopAt, final Stop stop) {
        List<MatchingCommand> commandsToApply = scenario().subList(0, stopAt);
        List<Rec> expected = reference(commandsToApply);
        CommandLog commands = new CommandLog();
        Path events = dir.resolve("stopped-" + stopAt + "-" + stop.records + "-" + System.nanoTime());
        runUntilStop(events, commands, commandsToApply, stopAt, stop);
        try (Venue recovered = new Venue(events, commands, true)) {
            recovered.recover(() -> true);
            assertThat(counted(recovered.log)).as("stopped at command %d, %s", stopAt, stop).isEqualTo(expected);
        }
    }

    private static void runUntilStop(final Path events, final CommandLog commands,
            final List<MatchingCommand> commandsToApply, final int stopAt, final Stop stop) {
        try (Venue live = new Venue(events, commands, true)) {
            live.instruments.start();
            for (int i = 0; i < stopAt - 1; i++) {
                live.shard.onCommand(commandsToApply.get(i));
            }
            if (stop.records < 0) {
                commands.stopAfterLogging(stopAt);
            } else {
                live.log.failAfterAppends(stop.records);
            }
            assertThatThrownBy(() -> live.shard.onCommand(commandsToApply.get(stopAt - 1)))
                    .as("the stop at command %d", stopAt).isInstanceOf(EventLogWriter.SimulatedStop.class);
        }
    }

    private List<Rec> reference(final List<MatchingCommand> commandsToApply) {
        try (Venue reference = new Venue(dir.resolve("reference-" + System.nanoTime()), new CommandLog(), true)) {
            reference.instruments.start();
            for (final MatchingCommand command : commandsToApply) {
                reference.shard.onCommand(command);
            }
            List<Rec> records = counted(reference.log);
            assertThat(records).as("the reference run writes counted records").isNotEmpty();
            return records;
        }
    }

    /// Where a run stops: after the command's log append (`records` -1), or after `records` of the
    /// event-log records it writes.
    private record Stop(int records) {
        static Stop afterLogging() {
            return new Stop(-1);
        }

        static Stop afterRecords(final int records) {
            return new Stop(records);
        }
    }

    /// A counted event-log record, timestamps left out.
    private record Rec(int eventType, long orderId, int execType, long fillId, long fillQuantity, long leaves,
            long seqNo, int index) { }

    /// The event log's counted records (those a command wrote), in log order.
    private static List<Rec> counted(final EventLogWriter log) {
        List<Rec> records = new ArrayList<>();
        ExcerptTailer tailer = log.queue().createTailer();
        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    return records;
                }
                Rec rec = read(dc.wire().bytes());
                if (rec != null && rec.seqNo() > 0 && rec.index() >= 0) {
                    records.add(rec);
                }
            }
        }
    }

    private static @Nullable Rec read(final Bytes<?> bytes) {
        int eventType = bytes.readInt();
        long orderId = bytes.readLong();
        int execType = bytes.readInt();
        bytes.readLong(); // fillPrice
        long fillQuantity = bytes.readLong();
        long leaves = bytes.readLong();
        bytes.readSkip(4L * Long.BYTES);
        if (bytes.readRemaining() == 0) {
            return null;
        }
        bytes.readUtf8();
        if (bytes.readRemaining() < Long.BYTES + 12 + Long.BYTES + Integer.BYTES) {
            return null;
        }
        long fillId = bytes.readLong();
        bytes.readSkip(12);
        return new Rec(eventType, orderId, execType, fillId, fillQuantity, leaves, bytes.readLong(), bytes.readInt());
    }

    /// A record as written before T-0404 (T-0387's layout, no stamp).
    private static void appendOldFormatRecord(final EventLogWriter log) {
        try (DocumentContext dc = log.queue().createAppender().writingDocument()) {
            Bytes<?> bytes = dc.wire().bytes();
            EventLogWriterStampTest.writeT0387Record(bytes, EventType.BEST_PRICES.wireValue());
        }
    }

    /// The command log, kept across a venue's runs as the durable one would be. It can stop the run
    /// right after logging a command, as a process stopping between the log append and the apply.
    private static final class CommandLog implements MatchingCommandLogger, CommandLogReplayer {
        private final List<Long> seqNos = new ArrayList<>();
        private final List<MatchingCommand> commands = new ArrayList<>();
        private long stopAfter = -1L;

        void stopAfterLogging(final long seqNo) {
            stopAfter = seqNo;
        }

        /// A copy of this log holding its first `count` commands only.
        CommandLog firstOnly(final int count) {
            CommandLog copy = new CommandLog();
            copy.seqNos.addAll(seqNos.subList(0, count));
            copy.commands.addAll(commands.subList(0, count));
            return copy;
        }

        /// Puts another command in place of the one at `index`, under the same sequence number.
        void replace(final int index, final MatchingCommand command) {
            commands.set(index, command);
        }

        @Override
        public void log(final long seqNo, final MatchingCommand command) {
            seqNos.add(seqNo);
            commands.add(command);
            if (seqNo == stopAfter) {
                stopAfter = -1L;
                throw new EventLogWriter.SimulatedStop();
            }
        }

        @Override
        public long replay(final long startSeqNo, final ReplayCallback callback) {
            long replayed = 0;
            for (int i = 0; i < seqNos.size(); i++) {
                if (seqNos.get(i) >= startSeqNo) {
                    callback.onCommand(seqNos.get(i), commands.get(i));
                    replayed++;
                }
            }
            return replayed;
        }

        @Override
        public void close() {
        }
    }

    /// A venue over an event log in `events`: two instruments made at start, the event log as the
    /// journal, stamped or not.
    private static final class Venue implements AutoCloseable {
        private final EventLogWriter log;
        private final MatchingInstruments instruments = new MatchingInstruments(this::processor);
        private final AdminCommandProcessor admin =
                new AdminCommandProcessor(instruments, new FillEntryPool(512), 512, null);
        private final InstrumentRouter router;
        private final MatchingShard shard;
        private final CommandLog commands;

        Venue(final Path events, final CommandLog commandsArg, final boolean stamped) {
            this.log = new EventLogWriter(events.toString());
            this.commands = commandsArg;
            instruments.setInitializer(processor -> processor.setAdminCommandProcessor(admin));
            if (stamped) {
                instruments.setCommandEventStamp(log);
            }
            instruments.getOrCreate(I1);
            instruments.getOrCreate(I2);
            router = new InstrumentRouter(instruments, admin);
            shard = new MatchingShard(0, instruments, new NoTransport(), commandsArg);
        }

        void recover(final BooleanSupplier routed) {
            new MatchingRecoveryCoordinator(null, commands, log, router, routed).recover();
        }

        byte[] snapshot() {
            SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
            VenueSnapshots.write(out, instruments.lastSequence(), instruments, admin);
            return out.toByteArray();
        }

        @SuppressWarnings("unchecked")
        private InstrumentProcessor processor(final int instrumentId) {
            StopList stopList = new StopList(8, 16, new StopEntryPool(16), new ArrayDequePool<>(16, 4), 4);
            OrderManager orderManager = new OrderManager(64, new OrderStatePool(64), stopList);
            ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
            Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[4];
            Arrays.fill((Object[]) sessionTransports, new NoTransport());
            InstrumentProcessor processor = new InstrumentProcessor(
                    instrumentId, orderManager, EngineFixtures.defaultEngine(), stopList,
                    new BookChangedBufferPool(8, 5),
                    new InstrumentStateStore(instrumentId, TradingState.CONTINUOUS),
                    new AuctionManager(MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, instrumentId),
                    null, new PostCloseManager(PostCloseMode.NO_ENTRY, closingPriceStore), closingPriceStore,
                    PostCloseMode.NO_ENTRY,
                    new NoTransport(), sessionTransports, null, null,
                    new TestSyntheticCommand(), log, null);
            processor.setEventJournal(log); // ADR 045: the event log is the journal (B and C)
            return processor;
        }

        @Override
        public void close() {
            log.close();
        }
    }

    /// A transport that takes everything and delivers nothing.
    private static final class NoTransport implements Transport<MatchingCommand, MatchingEvent> {
        @Override
        public boolean send(final MatchingCommand command) {
            return true;
        }

        @Override
        public @Nullable MatchingEvent poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<MatchingEvent> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }

    private static MutableMatchingCommand buy(final long orderId, final int instrumentId, final long price,
            final long qty) {
        return MatchingCommandFixtures.limitBuy(orderId, price, qty).instrumentId(instrumentId);
    }

    private static MutableMatchingCommand sell(final long orderId, final int instrumentId, final long price,
            final long qty) {
        return MatchingCommandFixtures.limitSell(orderId, price, qty).instrumentId(instrumentId);
    }

    private static MutableMatchingCommand cancel(final long orderId, final int instrumentId) {
        return MatchingCommandFixtures.cancel(orderId).instrumentId(instrumentId);
    }

    private static MutableMatchingCommand transition(final int instrumentId, final TradingState state) {
        return new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(instrumentId)
                .quantity(state.wireValue())
                .displayQuantity(AuctionSubPhase.NONE.wireValue() + 1L);
    }
}
