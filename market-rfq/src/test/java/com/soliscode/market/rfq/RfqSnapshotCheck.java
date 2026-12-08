/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;

/// ADR 066 (T-0614, section 4): the snapshot's check, run by [RfqReplayExtension] after every engine test (from
/// [RfqReplayCheck]). The test's engine's snapshot is restored into a new engine made from the same arguments;
/// the restored engine's snapshot must equal the first, byte for byte, and so must the state digests. Then the
/// same next commands are applied to both engines (a new QuoteRequest for each instrument used, under the
/// restored settings; a timer past every deadline each RFQ holds; a session down for each live session) and
/// their events must be equal, byte for byte in the journal's encoding.
final class RfqSnapshotCheck {

    private RfqSnapshotCheck() {
    }

    /// Checks the engine's snapshot.
    ///
    /// @param engine the test's engine, after the test
    /// @param journal its journal
    /// @param args what it was made from
    /// @throws AssertionError when the restored engine differs
    static void verify(final RfqEngine engine, final RfqEventJournal journal, final RfqReplayCheck.EngineArgs args) {
        byte[] first = engine.snapshot();
        ListRfqEventJournal restoredJournal = new ListRfqEventJournal();
        RfqEngine restored = args.twin(new RfqEventPublisher(restoredJournal,
            new RfqEngineTestSupport.AlwaysHeldLeaseManager()));
        restored.restore(first);
        if (!engine.canonicalState().equals(restored.canonicalState())) {
            throw new AssertionError("ADR 066: the restored engine's state differs.\nrun:      "
                + engine.canonicalState() + "\nrestored: " + restored.canonicalState());
        }
        if (!Arrays.equals(first, restored.snapshot())
                || !Arrays.equals(engine.stateDigest(), restored.stateDigest())) {
            throw new AssertionError("ADR 066: the restored engine's snapshot differs from the one it was restored "
                + "from");
        }
        long mark = journal.lastPosition();
        Map<Integer, Integer> sessions = engine.liveSessions();
        long now = Math.max(1L, engine.eventPublisher.commandTimeMs());
        applyBoth(engine, restored, requests(engine, sessions, now));
        applyBoth(engine, restored, timers(engine));
        applyBoth(engine, restored, sessionsDown(engine, sessions));
        List<RfqEvent> ran = events(journal.readerAfter(mark));
        List<RfqEvent> made = events(restoredJournal.readerAfter(0));
        RfqEventComparator bytes = RfqReplayCheck.bytes();
        boolean same = ran.size() == made.size();
        for (int i = 0; same && i < ran.size(); i++) {
            same = bytes.same(ran.get(i), made.get(i));
        }
        if (!same) {
            throw new AssertionError("ADR 066: after the same commands the restored engine's events differ.\nrun:      "
                + ran + "\nrestored: " + made);
        }
        if (!engine.canonicalState().equals(restored.canonicalState())) {
            throw new AssertionError("ADR 066: after the same commands the restored engine's state differs.\nrun:      "
                + engine.canonicalState() + "\nrestored: " + restored.canonicalState());
        }
    }

    private record Applied(long timeMs, RfqCommand command) { }

    private static void applyBoth(final RfqEngine engine, final RfqEngine restored, final List<Applied> commands) {
        for (final Applied a : commands) {
            long seqNo = engine.lastSeqNo() + 1;
            engine.applyLogged(seqNo, a.timeMs(), a.command());
            restored.applyLogged(seqNo, a.timeMs(), a.command());
        }
    }

    /// A QuoteRequest for each instrument used (and instrument 1), from the first live session.
    private static List<Applied> requests(final RfqEngine engine, final Map<Integer, Integer> sessions,
                                          final long now) {
        int requester = sessions.isEmpty() ? 1 : new TreeSet<>(sessions.keySet()).first();
        TreeSet<Integer> instruments = new TreeSet<>(List.of(1));
        engine.forEachOpen(p -> instruments.add(p.instrumentId()));
        List<Applied> next = new ArrayList<>();
        for (final int instrument : instruments) {
            TestRfqCommand request = TestRfqCommand.quoteRequest(0L, requester, instrument, 0, 100L);
            request.expireTimeMs = now + 5_000L;
            next.add(new Applied(now, request));
        }
        return next;
    }

    /// A timer past every deadline each open RFQ holds, all applied after the latest.
    private static List<Applied> timers(final RfqEngine engine) {
        List<RfqCommand> timers = new ArrayList<>();
        long[] latest = {Math.max(1L, engine.eventPublisher.commandTimeMs())};
        engine.forEachOpen(p -> timersOf(p, timers, latest));
        long late = latest[0] == Long.MAX_VALUE ? latest[0] : latest[0] + 1L;
        List<Applied> next = new ArrayList<>();
        for (final RfqCommand timer : timers) {
            next.add(new Applied(late, timer));
        }
        return next;
    }

    /// A session down (withdrawing its quotes) for each session live at the snapshot.
    private static List<Applied> sessionsDown(final RfqEngine engine, final Map<Integer, Integer> sessions) {
        long now = engine.eventPublisher.commandTimeMs();
        List<Applied> next = new ArrayList<>();
        for (final int session : new TreeSet<>(sessions.keySet())) {
            TestRfqCommand down = new TestRfqCommand();
            down.commandType = 7;
            down.sessionId = session;
            down.side = 1;
            next.add(new Applied(now, down));
        }
        return next;
    }

    /// Every deadline the RFQ holds, as the timer that fires it.
    private static void timersOf(final RfqProcessor p, final List<RfqCommand> timers, final long[] latest) {
        long rfqId = p.rfqId();
        add(timers, latest, new TimerExpiryCommand(rfqId, 0L, RfqTimers.WINDOW, p.windowCloseTimeEpochMs()));
        for (final Quote q : p.quoteCollector().collectAllActiveQuotes()) {
            long until = ((QuoteEntry) q).validUntilTime();
            if (until > 0) {
                add(timers, latest, new TimerExpiryCommand(rfqId, q.quoteId(), RfqTimers.QUOTE_EXPIRY, until));
            }
        }
        if (p.held().selectionDeadlineMs() > 0) {
            add(timers, latest, new TimerExpiryCommand(rfqId, p.selectionGeneration(), RfqTimers.SELECTION,
                p.held().selectionDeadlineMs()));
        }
        if (p.held().negotiationDeadlineMs() > 0) {
            add(timers, latest, new TimerExpiryCommand(rfqId, p.counterQuoteId(), RfqTimers.NEGOTIATION,
                p.held().negotiationDeadlineMs()));
        }
        if (p.selection().asked()) {
            add(timers, latest, new TimerExpiryCommand(rfqId, p.selection().checkId(), RfqTimers.RISK,
                p.selection().deadlineMs()));
        }
    }

    private static void add(final List<RfqCommand> timers, final long[] latest, final TimerExpiryCommand timer) {
        timers.add(timer);
        latest[0] = Math.max(latest[0], timer.expireTimeMs());
    }

    private static List<RfqEvent> events(final RfqEventReader reader) {
        List<RfqEvent> events = new ArrayList<>();
        for (RfqEvent e = reader.poll(); e != null; e = reader.poll()) {
            events.add(e);
        }
        return events;
    }
}
