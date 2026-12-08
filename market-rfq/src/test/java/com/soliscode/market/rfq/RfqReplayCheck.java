/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.RecordingCommandLog;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

/// ADR 065 (T-0310), box 1: what [RfqReplayExtension] checks after each test. Every engine a test makes while
/// a check is active registers here with what it was made from ([EngineArgs]) and the settings the test gave
/// it, and logs its commands to a [RecordingCommandLog] (the test's, or one of its own). After the test each
/// command log is replayed, as a start replays it, into a new engine made from the same arguments, on a clock
/// that may not be read: every event the replay makes must equal, byte for byte in the journal's encoding,
/// the event the run journaled at the same place, the journal must end where the replay does, and the new
/// engine's state must equal the run's ([#digest]).
final class RfqReplayCheck {

    private static final ThreadLocal<RfqReplayCheck> ACTIVE = new ThreadLocal<>();

    /// A replay reads no clock: the time of each command is the one logged with it.
    private static final VenueClock NO_CLOCK = new VenueClock() {
        @Override public long millis() {
            throw new AssertionError("the replay read the clock");
        }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };

    private final List<Run> runs = new ArrayList<>();

    /// The arguments an engine was made with, to make its twin: a pool of the same size and dealer slots,
    /// QuoteType rules of the same configuration (copied when the engine was made), the same selection
    /// strategy (each call sets its own scratch state) and the same construction settings.
    record EngineArgs(int poolSize, int poolDealers, boolean requireQuoteType, int defaultQuoteType,
                      int requestDefaultQuoteType, QuoteSelectionStrategy selection, int maxRfqs,
                      boolean allowUpdate, boolean allowNegotiation, int quantityPolicy, int executionMode,
                      int selectionTimeoutSeconds, int negotiationTimeoutSeconds, long maxTimerSeconds) {

        /// The arguments of an engine made on `pool` and `enforcer`.
        static EngineArgs of(final RfqProcessorPool pool, final QuoteTypeEnforcer enforcer,
                             final QuoteSelectionStrategy selection, final int maxRfqs, final boolean allowUpdate,
                             final boolean allowNegotiation, final int quantityPolicy, final int executionMode,
                             final int selectionTimeoutSeconds, final int negotiationTimeoutSeconds,
                             final long maxTimerSeconds) {
            int[] dealers = {1};
            pool.forEach(p -> dealers[0] = Math.max(dealers[0], p.dealerCapacity()));
            return new EngineArgs(pool.available() + pool.claimed(), dealers[0], enforcer.requiresSpecification(),
                enforcer.defaultQuoteType(), enforcer.requestDefaultQuoteType(), selection, maxRfqs, allowUpdate,
                allowNegotiation, quantityPolicy, executionMode, selectionTimeoutSeconds, negotiationTimeoutSeconds,
                maxTimerSeconds);
        }

        /// A new engine made from these arguments, its events going to `publisher`, printing nothing, arming
        /// nothing, on a clock it may not read.
        RfqEngine twin(final RfqEventPublisher publisher) {
            return new RfqEngine(new RfqProcessorPool(poolSize, poolDealers, enforcer()),
                new RfqCommandConsumer(new MpscArrayQueue<>(16)), publisher, selection, RfqTradeReporter.none(), null,
                new RfqTimerCommandPublisher(new RfqEngineTestSupport.NoopTransport()), enforcer(), maxRfqs,
                allowUpdate, allowNegotiation, quantityPolicy, executionMode, selectionTimeoutSeconds,
                negotiationTimeoutSeconds, maxTimerSeconds, NO_CLOCK);
        }

        private QuoteTypeEnforcer enforcer() {
            return new QuoteTypeEnforcer(requireQuoteType, defaultQuoteType, requestDefaultQuoteType);
        }
    }

    /// A setting the test gave an engine, after the command numbered `afterSeqNo` (0: before any).
    private record Setting(long afterSeqNo, Consumer<RfqEngine> apply) { }

    /// One engine of the test: what it was made from, its journal, its command log and its settings.
    static final class Run {
        private final RfqEngine engine;
        private final RfqEventJournal journal;
        private final EngineArgs args;
        private @Nullable RecordingCommandLog log;
        private final List<Setting> settings = new ArrayList<>();

        private Run(final RfqEngine engineArg, final RfqEventJournal journalArg, final EngineArgs argsArg) {
            this.engine = engineArg;
            this.journal = journalArg;
            this.args = argsArg;
        }

        /// The engine logs to `logArg` (`null`: a log the check cannot read, so it is not checked).
        void log(final @Nullable RecordingCommandLog logArg) {
            this.log = logArg;
        }

        /// The test gave the engine a setting after the command numbered `afterSeqNo`.
        void setting(final long afterSeqNo, final Consumer<RfqEngine> apply) {
            settings.add(new Setting(afterSeqNo, apply));
        }

        /// The engine starts: every setting given so far was in force for its whole replay.
        void starting() {
            List<Setting> before = new ArrayList<>(settings);
            settings.clear();
            for (final Setting s : before) {
                settings.add(new Setting(0L, s.apply()));
            }
        }
    }

    /// Begins a check for the test about to run (its instance not yet made).
    static void begin() {
        ACTIVE.set(new RfqReplayCheck());
    }

    /// Ends the check of the test that ran.
    ///
    /// @return the check, or `null` when none was begun
    static @Nullable RfqReplayCheck end() {
        RfqReplayCheck check = ACTIVE.get();
        ACTIVE.remove();
        return check;
    }

    /// Registers an engine the test made, when a check is active.
    ///
    /// @return its run, or `null` when no check is active
    static @Nullable Run register(final RfqEngine engine, final RfqEventJournal journal, final EngineArgs args) {
        RfqReplayCheck check = ACTIVE.get();
        if (check == null) {
            return null;
        }
        Run run = new Run(engine, journal, args);
        check.runs.add(run);
        return run;
    }

    /// For each command log, the last engine that logged to it is checked: its log replayed into a twin.
    ///
    /// @throws AssertionError when the replay differs from the run
    void verify() {
        Map<RecordingCommandLog, Run> last = new LinkedHashMap<>();
        for (final Run run : runs) {
            RecordingCommandLog log = run.log;
            if (log != null) {
                last.put(log, run);
            }
        }
        last.forEach((log, run) -> {
            if (!log.entries.isEmpty()) {
                verify(run, log);
            }
        });
    }

    private static void verify(final Run run, final RecordingCommandLog log) {
        RfqEventPublisher publisher = new RfqEventPublisher(new ListRfqEventJournal(),
            new RfqEngineTestSupport.AlwaysHeldLeaseManager());
        RfqEngine twin = run.args.twin(publisher);
        List<Setting> settings = new ArrayList<>(run.settings);
        RfqCommandSource source = entry -> log.forEach((seqNo, timeMs, command) -> {
            applySettings(settings, seqNo, twin);
            entry.accept(seqNo, timeMs, command);
        });
        try {
            twin.replay(source, run.journal.readerAfter(0), bytes());
        } catch (final RfqReplayMismatchException e) {
            throw new AssertionError("ADR 065: the replay of the command log differs from the run: "
                + e.getMessage(), e);
        }
        applySettings(settings, Long.MAX_VALUE, twin);
        if (publisher.replayWritten() != 0) {
            throw new AssertionError("ADR 065: the replay made " + publisher.replayWritten()
                + " event(s) past the end of the run's journal");
        }
        String made = digest(twin);
        String ran = digest(run.engine);
        if (!made.equals(ran)) {
            throw new AssertionError("ADR 065: the replay's state differs from the run's.\nrun:    " + ran
                + "\nreplay: " + made);
        }
    }

    private static void applySettings(final List<Setting> settings, final long beforeSeqNo, final RfqEngine twin) {
        while (!settings.isEmpty() && settings.get(0).afterSeqNo() < beforeSeqNo) {
            settings.remove(0).apply().accept(twin);
        }
    }

    /// The journal's comparison: both events encoded as the journal writes them, the bytes equal.
    static RfqEventComparator bytes() {
        RfqEventCodec codec = new RfqEventCodec();
        UnsafeBuffer a = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH]);
        UnsafeBuffer b = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH]);
        return (made, journaled) -> {
            int la = codec.encode(made, a, 0);
            int lb = codec.encode(journaled, b, 0);
            return Arrays.equals(a.byteArray(), 0, la, b.byteArray(), 0, lb);
        };
    }

    /// A digest of the state a replay rebuilds: the engine's own ([RfqEngine#stateDigest]), the last command's
    /// number, and each RFQ open, in RFQ id order, with its deadlines, its selection and its live quotes.
    ///
    /// @param engine the engine
    /// @return the digest
    static String digest(final RfqEngine engine) {
        StringBuilder out = new StringBuilder(engine.stateDigest()).append("\nseq=").append(engine.lastSeqNo());
        engine.forEachOpen(p -> digest(p, out));
        return out.toString();
    }

    private static void digest(final RfqProcessor p, final StringBuilder out) {
        out.append("\nrfq ").append(p.rfqId()).append(' ').append(p.state()).append(" instrument=")
            .append(p.instrumentId()).append(" requester=").append(p.requesterSessionId()).append(" list=")
            .append(p.listId()).append(" type=").append(p.requestedQuoteType()).append(" disclosure=")
            .append(p.disclosure()).append(" size=").append(p.showsSize()).append(" close=")
            .append(p.windowCloseTimeEpochMs()).append(" open=").append(p.quotingOpen()).append(" generation=")
            .append(p.selectionGeneration()).append(" countered=").append(p.counterQuoteId()).append(" invited=");
        for (int i = 0; i < p.invitedCount(); i++) {
            out.append(p.invitedDealer(i)).append(',');
        }
        out.append("\n  held ").append(p.held()).append("\n  selection ").append(p.selection());
        for (final Quote q : p.quoteCollector().collectAllActiveQuotes()) {
            QuoteEntry e = (QuoteEntry) q;
            out.append("\n  quote ").append(e.quoteId()).append(" dealer=").append(e.dealerSessionId())
                .append(' ').append(e.bidPrice()).append('/').append(e.askPrice()).append(" size=")
                .append(e.statedBidQuantity()).append('/').append(e.statedOfferQuantity()).append('/')
                .append(e.quantity()).append(" type=").append(e.quoteType()).append(" until=")
                .append(e.validUntilTime()).append(" account=").append(e.accountId()).append(" tradeable=")
                .append(e.isTradeable());
        }
    }
}
