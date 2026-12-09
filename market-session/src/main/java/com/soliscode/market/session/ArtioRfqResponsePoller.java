/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.TradingDates;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;
import com.soliscode.market.session.artiogen.builder.InstrumentEncoder;
import com.soliscode.market.session.artiogen.builder.PartiesEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteStatusReportEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

/// Artio replacement for the former QFJ `RfqResponsePoller`. T-0129 Slice 3 — drains the
/// shared RFQ outbound queue and delivers FIX messages to Artio
/// `Session` instances via [Session#trySend].
///
/// **Mapping shape.** Where the QFJ-side keyed `Map<Integer, SessionID>`,
/// the Artio sibling keys `Map<Integer, Session>` — the live session
/// reference returned by Artio's `SessionAcquireHandler`. The owner is
/// the [ArtioMarketAcceptor]; this poller reads but does not mutate.
///
/// **The messages (T-0302, api-contracts "RFQ over FIX 4.4", ADR 047).** Each RFQ event becomes
/// the FIX 4.4 message the contract names: the invitation a QuoteRequest (35=R), a quote shown to
/// the requester a Quote (35=S), an outcome or counter told to a dealer a QuoteResponse (35=AJ), a
/// refused request a QuoteRequestReject (35=AG), a status a QuoteStatusReport (35=AI), a fill an
/// ExecutionReport (35=8). Each carries the ids the target knows: the requester its own QuoteReqID
/// and the venue's QuoteIDs, a dealer the venue's RFQ id and its own QuoteIDs.
///
/// **Lists (T-0355, Feature 011 design "Lists").** An event of a group ([RfqEvent#groupSize] above 0)
/// is held until its group is complete and the group sent as one message: a dealer's invitations to
/// the lines of a list invited `WHOLE_LIST`, one QuoteRequest with the list's id; the refusals of a
/// list refused as a whole, one QuoteRequestReject naming every line. A group cut short (an event
/// that does not continue it, or the journal's end at start-up) is dropped if it is invitations and
/// sent as far as it got if it is refusals. Every message to a dealer about a line of a `WHOLE_LIST`
/// list names it by the list's id; a `PER_LINE` invitation carries the list's id in RFQReqID (644).
///
/// **ADR 065 (T-0310).** The ids it echoes come from the journal: each `PARTICIPANT` and `RFQ_CONTEXT`
/// record is taken into [RfqIds] as it is read ([RfqIds#onJournaled]), and an event names its target by the
/// RFQ participant number, routed to the participant's live session or, by its CompID, to the session held
/// for it offline. Its start reads the journal from its first record to its end for those records,
/// delivering nothing ([#takeInContext]), then delivers from its reported position. It answers the engine's
/// risk checks ([RfqRiskAnswers]) and offers again, at each pass, the commands its senders keep for a full
/// queue ([#addOutbox]).
///
/// Thread safety: single-threaded consumer of the MPSC queue. Outbound
/// session.trySend calls happen on this thread.
public final class ArtioRfqResponsePoller implements Runnable {

    /// T-0363: the Text of a QuoteStatus 9 answer from the engine.
    static final String NOTHING_FOUND = "No RFQ or quote of this session's found";

    /// ADR 048: the RFQ journal's stream in the derived-ExecID space (ADR 045).
    static final long RFQ_EXEC_ID_STREAM = (1L << 62) | (0x3FFFL << 48);
    /// T-0614 (ADR 066): RFQ's shard number on its cluster, in its records' identity.
    static final int RFQ_SHARD = 15;

    /// T-0313: PartyRole (452) values naming an RFQ's other side.
    static final int PARTY_ROLE_ORDER_ORIGINATION_FIRM = 13;
    static final int PARTY_ROLE_CONTRA_FIRM = 17;
    static final int PARTY_ROLE_LIQUIDITY_PROVIDER = 35;
    /// T-0357: QuoteRespType 2, a counter passed on to the countered dealer.
    static final int QUOTE_RESP_COUNTER = 2;
    /// T-0314: the QuoteRespTypes of the venue's notices that can carry the traded price.
    static final int QUOTE_RESP_COVER = 4;
    /// T-0314: see [#QUOTE_RESP_COVER].
    static final int QUOTE_RESP_DONE_AWAY = 5;

    /// T-0312: the RFQ event schema version from which a notice's and a status answer's `side` is meant.
    private static final int TRADED_SIDE_SCHEMA_VERSION = 15;
    private static final Logger LOG = LoggerFactory.getLogger(ArtioRfqResponsePoller.class);
    private static final long IDLE_PARK_NANOS = 100_000L;



    /// FIX UTCTimestamp with milliseconds.
    private static final DateTimeFormatter UTC =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    // T-0129 slice 4c2h — events older than PENDING_MAX_AGE_NANOS are
    // dropped from the pending retry queue.
    private static final long PENDING_MAX_AGE_NANOS = 5_000_000_000L; // 5s
    /// T-0305: how often a pending ExecutionReport asks the offline route again. Asking the holder for
    /// a session can wait on the engine, so it is not asked on every pass.
    private static final long OFFLINE_RETRY_NANOS = 250_000_000L;

    /// ADR 048: the RFQ engine's events, and the position reported so far.
    private final OeOutboundSender oeSender;
    private final RfqEventReader journal;
    private final Map<Integer, Session> sessionIdToFixSession;
    /// ADR 048: the journal position of the event being handled (a pending one's while it is sent).
    private long position;
    /// ADR 048: the position of the last event read from the journal. Positions are the journal's own
    /// (a Chronicle index has gaps at each daily roll), never computed.
    private long lastRead;
    /// The position read before the event being handled.
    private long readBefore;
    /// ADR 048: where the position handled so far is kept; never past the oldest pending report.
    private LongConsumer reportedSink = p -> { };
    private long reported;
    /// T-0301: each client's own ids, put on the messages it is sent.
    private RfqIds rfqIds = new RfqIds(1);
    /// T-0303 (Feature 011 Rule DC-3): opened when the engine has withdrawn a dealer's quotes.
    private volatile RfqLogonGate rfqLogonGate = new RfqLogonGate();
    /// T-0303: where an RFQ ExecutionReport for a participant that is away goes; see [#setOfflineRoute].
    private volatile @Nullable Function<String, @Nullable Session> offlineSessions;
    private volatile Function<String, @Nullable Session> liveSessions = compId -> null;
    /// ADR 065: the risk checks' answers, where the venue checks RFQ risk; the outboxes offered again.
    private @Nullable RfqRiskAnswers riskAnswers;
    private final List<RfqCommandOutbox> outboxes = new CopyOnWriteArrayList<>();
    /// T-0302: the instruments (Symbol and reference data), the venue clock, the trading dates.
    private volatile @Nullable InstrumentService instruments;
    private volatile VenueClock clock = VenueClock.SYSTEM;
    private volatile @Nullable RejectCodeMapper rejectCodes;
    private volatile @Nullable TradingDates tradingDates;
    private final FixInstrumentFields fixFields = new FixInstrumentFields();
    private volatile boolean running = true;
    private @Nullable Thread thread;

    /// T-0307 (ADR 049): told of RFQ trades for the downstream consumers.
    private final List<RfqTradeListener> tradeListeners = new CopyOnWriteArrayList<>();
    /// T-0614 (ADR 066, section 5): whether a CompID's session is this gateway's; every one in a venue of one
    /// gateway.
    private Predicate<String> ownCompId = compId -> true;
    /// T-0617 (ADR 067, section 2): the first record past the reported position, read by the start's one pass
    /// ([#takeInContextUpTo]) and delivered first by [#catchUp]; `null` for none.
    private @Nullable RfqEvent ahead;
    private long aheadPosition;
    /// T-0614 (ADR 066, section 9): the trades before the poller's start, counted at its start; `null` for none.
    private @Nullable RfqTotalsRebuild totalsRebuild;
    /// T-0309: audit's feed of best-execution records, where the RFQ journal is not durable.
    private final List<Consumer<RfqBestExecution>> bestExecutionListeners = new CopyOnWriteArrayList<>();
    /// T-0307: a trade's first leg (the requester's), waiting for its second; the reported position
    /// stays before it meanwhile, so a restart between the two legs reads both again.
    private @Nullable RfqEvent firstLeg;
    private long firstLegReadBefore;
    /// T-0307: an account's name (Account, 1), from the venue's id; `null` when unknown.
    private volatile IntFunction<@Nullable String> accountNames = id -> null;
    /// T-0313: a participant's firm from its CompID, 0 for a session with no firm.
    private volatile ToIntFunction<@Nullable String> firmOfCompId = compId -> 0;
    /// T-0313: the counterparties named that map to no CompID, each warned of once.
    private final Set<Integer> unknownCounterparties = ConcurrentHashMap.newKeySet();

    // T-0305: RFQ ExecutionReports whose participant has no session yet, retried for up to 5 s
    // (api-contracts "RFQ over FIX 4.4", 10). No other RFQ message waits here.
    private final Deque<PendingEvent> pendingEvents = new ArrayDeque<>();
    /// The refused QuoteRespID of the parked report being delivered: resolved when it was parked, since
    /// the one refused-id slot it came from is cleared by the next event read (T-0310 review).
    private @Nullable String parkedRefusedEcho;
    private long offlineRetryNanos = OFFLINE_RETRY_NANOS;

    /// T-0355: the events of the group being held, in order; the reported position stays before the
    /// first meanwhile.
    private final List<RfqEvent> heldGroup = new ArrayList<>();
    private long heldReadBefore;
    /// T-0355: whether a `PER_LINE` invitation to a line of a list carries the list's id in RFQReqID.
    private volatile boolean perLineListId = true;

    /// Creates a poller reading the RFQ event journal (ADR 048).
    ///
    /// @param journalArg a reader of the RFQ event journal, after the position last reported
    /// @param sessionIdToFixSessionArg maps int sessionId to Artio Session
    /// @param sessionRegistryArg participant metadata (no longer read: T-0301 routes by the
    ///     target's session, or its participant's CompID)
    /// @param oeSenderArg sends each message in its session's dialect
    public ArtioRfqResponsePoller(
            final RfqEventReader journalArg,
            final Map<Integer, Session> sessionIdToFixSessionArg,
            final SessionRegistry sessionRegistryArg,
            final OeOutboundSender oeSenderArg) {
        this.oeSender = oeSenderArg;
        this.journal = journalArg;
        this.sessionIdToFixSession = sessionIdToFixSessionArg;
        this.reported = journalArg.position();
        this.position = reported;
        this.lastRead = reported;
    }

    /// ADR 048: where the position handled so far is kept (the reported position).
    ///
    /// @param sink called with each new reported position
    public void setReportedSink(final LongConsumer sink) {
        this.reportedSink = sink;
    }

    /// T-0355 (`market.rfq.list.per-line-list-id`): whether each invitation to a line of a list invited
    /// `PER_LINE` carries the list's id in RFQReqID (644); `true` unless set.
    ///
    /// @param carry `true` to carry it (`RFQ_REQ_ID`), `false` for none (`NONE`)
    public void setPerLineListId(final boolean carry) {
        this.perLineListId = carry;
    }

    /// ADR 048: at start-up, before logons: handles every event from the reported position to the
    /// journal's end, each sent to its participant's session (held offline, or live) by participant
    /// id, the restart's notices among them. Not the engine's journal-only records, the
    /// withdrawals-done signal, or answers to an earlier run's QuoteStatusRequests.
    ///
    /// @return the number of events sent
    public int catchUp() {
        int sent = 0;
        RfqEvent event;
        while ((event = next()) != null) {
            readBefore = lastRead;
            lastRead = position;
            if (catchUpOne(event)) {
                sent++;
            }
            advanceReported();
        }
        // T-0617 (ADR 067, section 2): a group the catch-up ends part way through is held for the live reading to
        // complete: a record is read once it is recorded, so the rest of a group comes or is waited for.
        RfqRiskAnswers risk = riskAnswers;
        if (risk != null) {
            risk.answerWaiting();
        }
        LOG.info("RFQ start-up: {} event(s) of the last run sent, reported position {}", sent, reported);
        return sent;
    }

    /// ADR 065 (T-0310, section 4): the start's first pass, before anything is delivered: the journal read
    /// from its first record to its end, every `PARTICIPANT` and `RFQ_CONTEXT` record (and what each event
    /// says of its RFQ) taken into the ids, nothing delivered and no risk check answered. A notice or fill
    /// after the reported position so finds its participant and the client id it echoes, however long
    /// before its context records are.
    ///
    /// @param fromStart a reader of the journal from its first record; read to its end, not closed
    /// @return the number of events read
    public long takeInContext(final RfqEventReader fromStart) {
        long read = 0L;
        RfqEvent event;
        while ((event = fromStart.poll()) != null) {
            takeIn(event, fromStart.position());
            read++;
        }
        return contextTaken(read);
    }

    /// T-0617 (ADR 067, section 2): the start's one pass, over the poller's own reader, which reads from the first
    /// record: the records up to `upTo` (the reported position) taken in as [#takeInContext(RfqEventReader)] takes
    /// them, nothing delivered; the pass stops before the first record past `upTo`, which [#catchUp] delivers first,
    /// with the records after it. So the output is read once at a start, and no record is delivered twice.
    ///
    /// @param upTo the reported position: a record number, 0 to deliver from the first record, [Long#MAX_VALUE] to
    ///        take in the whole output as the reader finds it and deliver none of it (a new gateway), the reported
    ///        position then being the last record taken in
    /// @return the number of records taken in
    public long takeInContextUpTo(final long upTo) {
        reported = upTo;
        position = upTo;
        lastRead = upTo;
        long read = 0L;
        long last = 0L;
        RfqEvent event;
        while ((event = journal.poll()) != null) {
            long at = journal.position();
            if (at > upTo) {
                ahead = event;
                aheadPosition = at;
                break;
            }
            takeIn(event, at);
            last = at;
            read++;
        }
        if (upTo == Long.MAX_VALUE) {
            reported = last;
            position = last;
            lastRead = last;
            reportedSink.accept(last);
        }
        return contextTaken(read);
    }

    /// One record of the start's context: its ids, its trade legs' totals, its risk check.
    private void takeIn(final RfqEvent event, final long at) {
        rfqIds.onJournaled(event);
        RfqTotalsRebuild totals = totalsRebuild;
        if (totals != null) {
            totals.onJournaled(event, at);
        }
        RfqRiskAnswers risk = riskAnswers;
        if (risk != null) {
            // T-0614 (ADR 066, section 9): every check the journal holds unresolved, wherever it is
            // against the reported position, is answered at the catch-up's end.
            risk.read(event, false);
        }
    }

    /// The end of the start's context: what was read, logged.
    private long contextTaken(final long read) {
        RfqTotalsRebuild totals = totalsRebuild;
        rfqIds.clearRefused();
        if (totals != null) {
            LOG.info("RFQ start-up: {} trade leg(s) before the reported position counted in positions and volumes",
                    totals.finish());
        }
        LOG.info("RFQ start-up: {} journal record(s) read for the participants and the clients' ids", read);
        return read;
    }

    /// T-0614 (ADR 066, section 5): this gateway delivers to its own participants only (the sessions reference
    /// data assigns to it); every event is still taken in by the ids, the risk answers and the downstream
    /// counters before this filter.
    ///
    /// @param ownCompIdArg whether a CompID's session is this gateway's; `null` for a single gateway, every session's
    public void setOwnCompIds(final @Nullable Predicate<String> ownCompIdArg) {
        this.ownCompId = ownCompIdArg != null ? ownCompIdArg : compId -> true;
    }

    /// T-0614 (ADR 066, section 9): the positions and daily volumes of the trades before the poller's start, counted
    /// by [#takeInContext]; set before it.
    ///
    /// @param rebuild the rebuild
    public void setTotalsRebuild(final RfqTotalsRebuild rebuild) {
        this.totalsRebuild = rebuild;
    }

    /// The next event to handle, with [#position] set to its position: the one the start's one pass read ahead,
    /// then the reader's.
    private @Nullable RfqEvent next() {
        RfqEvent event = ahead;
        if (event != null) {
            ahead = null;
            position = aheadPosition;
            return event;
        }
        event = journal.poll();
        if (event != null) {
            position = journal.position();
        }
        return event;
    }

    /// T-0614: whether an event is this gateway's to deliver: one with no participant known (a record) is
    /// handled as before.
    private boolean delivers(final RfqEvent event) {
        String compId = compIdOf(event);
        return compId == null || ownCompId.test(compId);
    }

    /// ADR 065: the engine's journal-only records, never sent.
    private static boolean isRecord(final int type) {
        return type == RfqEvent.ENDED_RECORD || type == RfqEvent.EOD_CUT || type == RfqEvent.BEST_EXECUTION
                || type == RfqEvent.PARTICIPANT || type == RfqEvent.RFQ_CONTEXT || type == RfqEvent.RISK_CHECK
                || type == RfqEvent.RISK_RESOLVED || type == RfqEvent.VENUE_COMMAND_TAKEN;
    }

    /// ADR 065 (section 6): sets who answers the engine's risk checks; its outbox is offered again at each
    /// pass.
    ///
    /// @param answers the answers
    public void setRiskAnswers(final RfqRiskAnswers answers) {
        this.riskAnswers = answers;
        addOutbox(answers.outbox());
    }

    /// ADR 065 (section 2): an outbox whose kept commands this poller offers again at each pass (a sender
    /// that runs no loop of its own: the library thread's session commands, the venue's instrument and
    /// end-of-day commands).
    ///
    /// @param outbox the outbox
    public void addOutbox(final RfqCommandOutbox outbox) {
        if (!outboxes.contains(outbox)) {
            outboxes.add(outbox);
        }
    }

    /// Offers the outboxes' kept commands again.
    ///
    /// @return whether any was kept before
    boolean flushOutboxes() {
        boolean any = false;
        for (final RfqCommandOutbox outbox : outboxes) {
            if (outbox.keptNow() > 0) {
                any = true;
                outbox.flush();
            }
        }
        return any;
    }

    /// One event of the start-up's catch-up: taken into the ids, told downstream, its risk check kept, and
    /// sent to its participant's session (held offline, or live) unless it is one that is never sent then.
    ///
    /// @return whether it was sent
    private boolean catchUpOne(final RfqEvent event) {
        int type = event.eventType();
        rfqIds.onJournaled(event);
        RfqRiskAnswers risk = riskAnswers;
        if (risk != null) {
            risk.read(event, false);
        }
        try {
            downstream(event);
        } catch (final RuntimeException e) {
            LOG.warn("Error telling the downstream consumers of RFQ event type={} rfqId={} at start-up", type,
                    event.rfqId(), e);
        }
        if (!delivers(event) || grouped(event, true) || isRecord(type) || type == RfqEvent.WITHDRAWALS_DONE
                || type == RfqEvent.STATUS_REPORT) {
            return false;
        }
        return sendAtStartUp(event);
    }

    /// An event of the start-up's catch-up sent to its participant's session, held offline or live.
    private boolean sendAtStartUp(final RfqEvent event) {
        int type = event.eventType();
        Session session = sessionIdToFixSession.get(event.targetSessionId());
        if (session == null || event.targetSessionId() == 0) {
            session = offlineSessionOf(event);
        }
        if (session == null) {
            LOG.warn("RFQ event type={} rfqId={} not sent at start-up: no session for participant {}",
                    type, event.rfqId(), event.participantId());
            return false;
        }
        try {
            dispatch(event, session);
            return true;
        } catch (final RuntimeException e) {
            LOG.warn("Error sending RFQ event type={} rfqId={} at start-up", type, event.rfqId(), e);
            return false;
        }
    }

    /// ADR 048: the position the poller has handled, never past the oldest report still pending: then
    /// the position of the event read just before it.
    private void advanceReported() {
        PendingEvent oldest = pendingEvents.peekFirst();
        long safe = oldest != null ? oldest.readBefore : lastRead;
        if (firstLeg != null) {
            safe = Math.min(safe, firstLegReadBefore);
        }
        if (!heldGroup.isEmpty()) {
            safe = Math.min(safe, heldReadBefore);
        }
        if (safe > reported) {
            reported = safe;
            reportedSink.accept(safe);
        }
    }

    /// T-0307 (ADR 049): tells the trade listeners of each RFQ trade's legs and of each end-of-day cut,
    /// and pairs a trade's two legs (consecutive in the journal: one engine thread writes both).
    private void downstream(final RfqEvent event) {
        int type = event.eventType();
        RfqEvent waiting = firstLeg;
        if (waiting != null && type != RfqEvent.TRADE_EXECUTED) {
            // The two legs are consecutive: anything else after a first leg means its partner is missing.
            LOG.warn("RFQ trade {} of RFQ {}: one leg only in the journal; not copied downstream",
                    waiting.tradeId(), waiting.rfqId());
            firstLeg = null;
        }
        if (type == RfqEvent.BEST_EXECUTION) {
            tellBestExecution(event);
            return;
        }
        if (type != RfqEvent.TRADE_EXECUTED && type != RfqEvent.EOD_CUT) {
            return;
        }
        for (final RfqTradeListener listener : tradeListeners) {
            listener.onJournaled(event, position);
        }
        if (type == RfqEvent.TRADE_EXECUTED) {
            pairLeg(event);
        }
    }

    /// T-0309: tells the best-execution listeners of an RFQ's best-execution record.
    private void tellBestExecution(final RfqEvent event) {
        RfqBestExecutionView view = event.bestExecution();
        if (view != null && !bestExecutionListeners.isEmpty()) {
            RfqBestExecution record = RfqBestExecution.copyOf(view);
            for (final Consumer<RfqBestExecution> listener : bestExecutionListeners) {
                listener.accept(record);
            }
        }
    }

    /// T-0307: pairs a trade's leg with the one before it, and tells the trade listeners of the pair.
    private void pairLeg(final RfqEvent event) {
        RfqEvent first = firstLeg;
        if (first == null) {
            firstLeg = event;
            firstLegReadBefore = readBefore;
            return;
        }
        firstLeg = null;
        if (first.tradeId() != event.tradeId()) {
            LOG.warn("RFQ trade {} of RFQ {}: one leg only in the journal; not copied downstream",
                    first.tradeId(), first.rfqId());
            firstLeg = event;
            firstLegReadBefore = readBefore;
            return;
        }
        RfqTradeListener.RfqTrade trade = RfqTradeIds.trade(rfqIds, first, event);
        for (final RfqTradeListener listener : tradeListeners) {
            listener.onTrade(trade);
        }
    }

    /// T-0307: adds a listener of RFQ trades, before the poller starts.
    ///
    /// @param listener the listener
    public void addTradeListener(final RfqTradeListener listener) {
        tradeListeners.add(listener);
    }

    /// T-0309 (RQ-9): adds a listener of best-execution records, before the poller starts: audit's feed
    /// where the RFQ journal is not durable. A listener must not block (the poller is on the session
    /// layer's path).
    ///
    /// @param listener the listener
    public void addBestExecutionListener(final Consumer<RfqBestExecution> listener) {
        bestExecutionListeners.add(listener);
    }

    /// T-0307: where an account's name (Account, 1, on an RFQ ExecutionReport) comes from.
    ///
    /// @param names an account's name from the venue's id, `null` when unknown
    public void setAccountNames(final IntFunction<@Nullable String> names) {
        this.accountNames = names;
    }

    /// T-0313 (RQ-13, Feature 011 design "Disclosure models"): where a counterparty's firm comes from,
    /// for the Parties (453) a message names it in.
    ///
    /// @param firms a participant's firm id from its CompID, 0 for a session with no firm
    public void setFirms(final ToIntFunction<@Nullable String> firms) {
        this.firmOfCompId = firms;
    }

    /// T-0313: the PartyID (448) of the counterparty the event names: its firm id, or the CompID of a
    /// session with no firm; `null` when it names no one, or one that maps to no CompID (warned of
    /// once a participant).
    @Nullable String counterpartyPartyId(final RfqEvent event) {
        int counterparty = event.counterpartyId();
        if (counterparty == 0) {
            return null;
        }
        String compId = rfqIds.compIdOf(counterparty);
        if (compId == null || compId.isEmpty()) {
            if (unknownCounterparties.add(counterparty)) {
                LOG.warn("RFQ {}: counterparty participant {} has no CompID; its message names no one",
                        event.rfqId(), counterparty);
            }
            return null;
        }
        int firm = firmOfCompId.applyAsInt(compId);
        return firm > 0 ? Integer.toString(firm) : compId;
    }

    /// T-0313: names the event's counterparty in `parties` with `role`, when the event names one.
    private void nameCounterparty(final PartiesEncoder parties, final RfqEvent event, final int role) {
        String partyId = counterpartyPartyId(event);
        if (partyId != null) {
            parties.partyIDsGroup(1).partyID(partyId).partyIDSource('D').partyRole(role);
        }
    }

    /// T-0307: the CompID of the participant an event is for, or `null` when not known.
    @Nullable String compIdOf(final RfqEvent event) {
        return RfqTradeIds.compIdOf(rfqIds, event);
    }

    /// The reported position; for tests.
    ///
    /// @return the position
    long reported() {
        return reported;
    }

    /// T-0303: where an RFQ ExecutionReport goes when its target id has no session: the participant's
    /// session held offline, or, when it has logged on again meanwhile (a requester's new logon has a
    /// new session id), its live session; `null` when neither is known.
    @Nullable Session offlineSessionOf(final RfqEvent event) {
        Function<String, @Nullable Session> offline = offlineSessions;
        if (offline == null) {
            return null;
        }
        // ADR 048: by the participant the event names, whose session of an earlier run is gone.
        String compId = compIdOf(event);
        if (compId == null) {
            return null;
        }
        // The participant's live session first, when it is active (a requester logged on again under a
        // new session id); then the one held offline. Asking the holder about a session the library
        // owns costs an engine round trip and a misleading warning.
        Session live = liveSessions.apply(compId);
        if (live != null && live.isActive()) {
            return live;
        }
        Session away = offline.apply(compId);
        if (away != null) {
            return away;
        }
        // Not held: the participant's new logon may have become active meanwhile.
        Session now = liveSessions.apply(compId);
        return now != null && now.isActive() ? now : null;
    }

    /// T-0303: where the RFQ ExecutionReports of a participant that is away go: its session held
    /// offline ([OfflineSessions#sessionFor]), found by its CompID (ADR 065: from the participant number's
    /// `PARTICIPANT` record).
    ///
    /// @param offlineByCompId the session held offline for a CompID, or `null`
    /// @param liveByCompId the participant's live session for a CompID, or `null`
    public void setOfflineRoute(final Function<String, @Nullable Session> offlineByCompId,
                                final Function<String, @Nullable Session> liveByCompId) {
        this.offlineSessions = offlineByCompId;
        this.liveSessions = liveByCompId;
    }

    /// T-0303: sets the RFQ logon gate shared with the acceptor.
    ///
    /// @param gate the gate
    public void setRfqLogonGate(final RfqLogonGate gate) {
        this.rfqLogonGate = gate;
    }

    /// T-0301: sets the RFQ id store shared with the translator.
    ///
    /// @param rfqIdsArg the store
    public void setRfqIds(final RfqIds rfqIdsArg) {
        this.rfqIds = rfqIdsArg;
    }

    /// T-0302: sets the instruments, for the Instrument component of every RFQ message.
    ///
    /// @param instrumentsArg the instrument service
    public void setInstruments(final InstrumentService instrumentsArg) {
        this.instruments = instrumentsArg;
    }

    /// T-0302: sets the venue clock for TransactTime and TradeDate.
    ///
    /// @param clockArg the venue clock
    public void setVenueClock(final VenueClock clockArg) {
        this.clock = clockArg;
    }

    /// T-0302: sets the trading dates for an RFQ fill's TradeDate (T-0291).
    ///
    /// @param tradingDatesArg the trading dates, or `null` for the UTC date
    public void setTradingDates(final @Nullable TradingDates tradingDatesArg) {
        this.tradingDates = tradingDatesArg;
    }

    /// Starts the background poller thread.
    public void start() {
        thread = new Thread(this, "artio-rfq-response-poller");
        thread.setDaemon(true);
        thread.start();
        LOG.info("ArtioRfqResponsePoller started");
    }

    /// Stops the poller thread and waits for termination.
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        LOG.info("ArtioRfqResponsePoller stopped");
    }

    @Override
    public void run() {
        while (running) {
            // ADR 065: the commands kept for a full queue offered again; then newly journaled events.
            boolean didWork = flushOutboxes();
            didWork |= pollOne();
            // Retry pending events whose participant's session may now be known; park when none is.
            if (!pendingEvents.isEmpty() && drainPending()) {
                advanceReported();
                didWork = true;
            }
            if (!didWork) {
                LockSupport.parkNanos(IDLE_PARK_NANOS);
            }
        }
    }

    /// @return whether any pending event was sent
    private boolean drainPending() {
        boolean sent = false;
        Iterator<PendingEvent> it = pendingEvents.iterator();
        while (it.hasNext()) {
            PendingEvent p = it.next();
            Session fixSession = sessionIdToFixSession.get(p.targetId);
            long now = System.nanoTime();
            if (fixSession == null && now - p.nextOfflineTryNanos >= 0) {
                fixSession = offlineSessionOf(p.event);
                now = System.nanoTime();
                // From after the ask: an ask that waited on the engine is not followed by another at once.
                p.nextOfflineTryNanos = now + offlineRetryNanos;
            }
            if (fixSession != null) {
                it.remove();
                sent = true;
                try {
                    position = p.position;
                    parkedRefusedEcho = p.refusedEcho;
                    dispatch(p.event, fixSession);
                } catch (final RuntimeException e) {
                    LOG.warn("Error dispatching pending RFQ event type={} rfqId={}",
                            p.event.eventType(), p.event.rfqId(), e);
                } finally {
                    parkedRefusedEcho = null;
                }
            } else if (now - p.enqueuedNanos > PENDING_MAX_AGE_NANOS) {
                it.remove();
                LOG.warn("Dropping RFQ event type={} rfqId={} — no FIX session for target {} after {}s",
                        p.event.eventType(), p.event.rfqId(), p.targetId,
                        (now - p.enqueuedNanos) / 1_000_000_000L);
            }
        }
        return sent;
    }

    /// Provides a live reference to the session map for runtime
    /// updates.
    ///
    /// @return the mutable session map
    public Map<Integer, Session> sessionMap() {
        return sessionIdToFixSession;
    }

    /// Sets how long a pending ExecutionReport waits between asks of the offline route; for unit tests.
    ///
    /// @param nanos the interval
    void offlineRetryInterval(final long nanos) {
        this.offlineRetryNanos = nanos;
    }

    /// Retries the pending ExecutionReports once, as the poller thread does; for unit tests.
    ///
    /// @return whether any was sent
    boolean retryPending() {
        boolean sent = drainPending();
        advanceReported();
        return sent;
    }

    /// Drains all currently journaled events synchronously, without
    /// starting the background thread. Intended for use in unit tests.
    void drainAll() {
        while (pollOne()) {
            // next
        }
    }

    /// @return whether an event was read
    private boolean pollOne() {
        long before = lastRead;
        RfqEvent event = next();
        if (event == null) {
            return false;
        }
        lastRead = position;
        readBefore = before;
        rfqIds.onJournaled(event);
        try {
            downstream(event);
        } catch (final RuntimeException e) {
            LOG.warn("Error telling the downstream consumers of RFQ event type={} rfqId={}", event.eventType(),
                    event.rfqId(), e);
        }
        RfqRiskAnswers risk = riskAnswers;
        if (risk != null) {
            try {
                risk.read(event, true);
            } catch (final RuntimeException e) {
                LOG.warn("Error answering RFQ risk check {}", event.checkId(), e);
            }
        }
        try {
            if (delivers(event) && !grouped(event, false)) {
                routeEvent(event);
            }
        } catch (final RuntimeException e) {
            LOG.warn("Error processing RFQ event type={} rfqId={}", event.eventType(), event.rfqId(), e);
        }
        advanceReported();
        return true;
    }

    /// T-0355: holds an event of a group, and sends the group once its last event is in. An event that
    /// does not continue the group held first cuts that group short.
    ///
    /// @return whether the event was taken as part of a group (and needs no other handling)
    private boolean grouped(final RfqEvent event, final boolean startUp) {
        if (!heldGroup.isEmpty() && !continuesHeld(event)) {
            cutShort(startUp);
        }
        if (event.groupSize() <= 0) {
            return false;
        }
        if (heldGroup.isEmpty()) {
            heldReadBefore = readBefore;
            if (event.groupIndex() != 0) {
                LOG.warn("RFQ event type={} rfqId={}: group of {} begins at {}, its head missing",
                        event.eventType(), event.rfqId(), event.groupSize(), event.groupIndex());
            }
        }
        heldGroup.add(event);
        if (event.groupIndex() >= event.groupSize() - 1) {
            List<RfqEvent> group = List.copyOf(heldGroup);
            heldGroup.clear();
            if (group.size() == event.groupSize()) {
                sendGroup(group, startUp);
            } else {
                cutShort(group, startUp);
            }
        }
        return true;
    }

    private boolean continuesHeld(final RfqEvent event) {
        RfqEvent last = heldGroup.get(heldGroup.size() - 1);
        return event.groupSize() == last.groupSize() && event.eventType() == last.eventType()
                && event.targetSessionId() == last.targetSessionId() && event.groupIndex() == heldGroup.size();
    }

    /// T-0355: a group the journal will not complete: invitations are dropped (their lines end at the
    /// restart, and every dealer invited is told then); refusals are sent as far as they got, so that the
    /// requester learns its list was refused.
    private void cutShort(final boolean startUp) {
        List<RfqEvent> group = List.copyOf(heldGroup);
        heldGroup.clear();
        cutShort(group, startUp);
    }

    private void cutShort(final List<RfqEvent> group, final boolean startUp) {
        RfqEvent first = group.get(0);
        LOG.warn("RFQ group of {} event(s) type={} rfqId={} cut short at {}", first.groupSize(), first.eventType(),
                first.rfqId(), group.size());
        if (first.eventType() == RfqEvent.REQUEST_REJECTED) {
            sendGroup(group, startUp);
        }
    }

    /// T-0355: a complete group, or a refusal group cut short, as one message to its target. Like the
    /// single messages it stands for, it is not kept for a target that is away (at start-up it goes to
    /// the participant's session held offline).
    private void sendGroup(final List<RfqEvent> group, final boolean startUp) {
        RfqEvent first = group.get(0);
        Session session = sessionIdToFixSession.get(first.targetSessionId());
        if ((session == null || first.targetSessionId() == 0) && startUp) {
            session = offlineSessionOf(first);
        }
        if (session == null) {
            LOG.debug("RFQ group type={} rfqId={} not sent: target {} has no session", first.eventType(),
                    first.rfqId(), first.targetSessionId());
            return;
        }
        try {
            switch (first.eventType()) {
                case RfqEvent.INVITATION -> send(buildListInvitation(group), session);
                case RfqEvent.REQUEST_REJECTED -> send(buildListReject(group), session);
                default -> LOG.warn("RFQ group of event type {} is not sent as one message", first.eventType());
            }
        } catch (final RuntimeException e) {
            LOG.warn("Error sending RFQ group type={} rfqId={}", first.eventType(), first.rfqId(), e);
        }
    }

    private void routeEvent(final RfqEvent event) {
        int targetId = event.targetSessionId();
        if (isRecord(event.eventType())) {
            return; // ADR 048, T-0307, T-0309, ADR 065: the engine's own records, never sent
        }
        if (event.eventType() == RfqEvent.WITHDRAWALS_DONE) {
            // T-0303 (Feature 011 Rule DC-3): no message; the dealer may log on again.
            String compId = compIdOf(event);
            if (compId != null) {
                rfqLogonGate.withdrawn(compId);
            }
            return;
        }
        Session fixSession = sessionIdToFixSession.get(targetId);
        boolean executionReport = event.eventType() == RfqEvent.TRADE_EXECUTED
                || event.eventType() == RfqEvent.RESPONSE_REJECTED;
        if (fixSession == null && executionReport) {
            // T-0303 (api-contracts "RFQ over FIX 4.4", 10): an RFQ ExecutionReport for a participant
            // that is away goes to its session held offline, for its resend request, as order reports
            // do (T-0237).
            fixSession = offlineSessionOf(event);
        }
        if (fixSession == null) {
            if (executionReport) {
                // Retried for a while: the participant's session may be on its way.
                long now = System.nanoTime();
                pendingEvents.addLast(new PendingEvent(event, targetId, now, now + offlineRetryNanos, position,
                        readBefore, refusedEchoOf(event)));
            } else {
                // T-0305 (api-contracts "RFQ over FIX 4.4", 10): no other RFQ notice is kept for a
                // participant that is away. Such notices used to wait and reach the participant's
                // next session, where they were taken for the new RFQ's (#298). A dealer is invited
                // only while logged on, so no invitation is ever early.
                LOG.debug("RFQ event type={} rfqId={} not sent: target {} has no session",
                        event.eventType(), event.rfqId(), targetId);
            }
            return;
        }
        dispatch(event, fixSession);
    }

    /// A pending RFQ ExecutionReport, awaiting a session of its participant.
    private static final class PendingEvent {
        final RfqEvent event;
        final int targetId;
        final long enqueuedNanos;
        /// ADR 048: its journal position, for its ExecID.
        final long position;
        /// ADR 048: the position of the event read before it: the reported position while it waits.
        final long readBefore;
        /// When the offline route may be asked again (it was asked as the event arrived).
        long nextOfflineTryNanos;
        /// ADR 065: a refused acceptance's QuoteRespID, resolved as it was parked; `null` for any other.
        final @Nullable String refusedEcho;

        PendingEvent(final RfqEvent eventArg, final int targetIdArg, final long enqueuedNanosArg,
                     final long nextOfflineTryNanosArg, final long positionArg, final long readBeforeArg,
                     final @Nullable String refusedEchoArg) {
            this.refusedEcho = refusedEchoArg;
            this.event = eventArg;
            this.targetId = targetIdArg;
            this.enqueuedNanos = enqueuedNanosArg;
            this.nextOfflineTryNanos = nextOfflineTryNanosArg;
            this.position = positionArg;
            this.readBefore = readBeforeArg;
        }
    }

    /// ADR 065: the QuoteRespID of a refused acceptance the engine gave no reference (its QuoteRespID used
    /// again), from the refused-id slot, which holds it only until the next event is read.
    private @Nullable String refusedEchoOf(final RfqEvent event) {
        return event.eventType() == RfqEvent.RESPONSE_REJECTED && event.requestRef() == 0L
                ? rfqIds.refusedClientId(event.participantId(), RfqEvent.CLIENT_ID_QUOTE_RESP_ID) : null;
    }

    /// T-0301: the QuoteReqID the target knows the RFQ by: the requester's own, or for a dealer
    /// the venue's RFQ id (`R` and digits).
    /// T-0355: for a dealer, a line of a list invited `WHOLE_LIST` is known by the list's id.
    String quoteReqIdFor(final RfqEvent event) {
        if (event.rfqId() <= 0L) {
            // ADR 065: a request the engine refused before giving it an id (its QuoteReqID used again).
            String refused = rfqIds.refusedClientId(event.participantId(), RfqEvent.CLIENT_ID_QUOTE_REQ_ID);
            return refused != null ? refused : RfqIds.NO_RFQ_ID;
        }
        RfqIds.Rfq rfq = rfqIds.rfq(event.rfqId());
        if (rfq != null && rfq.isRequester(event.participantId())) {
            return rfq.quoteReqId();
        }
        return rfqIds.dealerQuoteReqId(event.rfqId());
    }

    /// T-0301: the QuoteID the target knows the quote by: for the requester the venue's QuoteID
    /// (`Q` and digits), for the dealer its own; `null` when the event names no quote.
    @Nullable String quoteIdFor(final RfqEvent event) {
        return RfqTradeIds.quoteIdFor(rfqIds, event);
    }

    private void dispatch(final RfqEvent event, final Session fixSession) {
        switch (event.eventType()) {
            case RfqEvent.INVITATION -> send(buildInvitation(event), fixSession);
            case RfqEvent.QUOTE_STATUS, RfqEvent.QUOTE_EXPIRED -> send(buildQuoteStatus(event, true), fixSession);
            case RfqEvent.RFQ_ENDED, RfqEvent.REQUEST_ACCEPTED -> send(buildQuoteStatus(event, false), fixSession);
            case RfqEvent.QUOTE_PRESENTED -> send(buildPresentedQuote(event), fixSession);
            case RfqEvent.TRADE_EXECUTED -> send(buildTradeExecuted(event), fixSession);
            case RfqEvent.DEALER_NOTICE -> send(buildDealerNotice(event), fixSession);
            case RfqEvent.REQUEST_REJECTED -> send(buildRequestReject(event), fixSession);
            case RfqEvent.STATUS_REPORT -> send(buildStatusReport(event, fixSession.compositeKey().remoteCompId()),
                    fixSession);
            case RfqEvent.RESPONSE_REJECTED -> send(buildResponseRejected(event), fixSession);
            default -> LOG.warn("Unknown RFQ event type: {}", event.eventType());
        }
    }

    /// ADR 048: the ExecID of the report of the event being handled: the decimal of
    /// `(1 << 62) | (0x3FFF << 48) | position`, the RFQ journal's stream in the derived-ExecID space
    /// (ADR 045). T-0614 (ADR 066, section 1): on RFQ's cluster, the identity of the output record the event was
    /// copied from, as a matching shard's (`VenueIds.execId(incarnation, 15, record number)`).
    ///
    /// @param event the event
    /// @param position its journal position
    /// @return the ExecID
    static String execId(final RfqEvent event, final long position) {
        return event.logIncarnation() != 0L ? VenueIds.execId(event.logIncarnation(), RFQ_SHARD, event.recordNumber())
                : Long.toString(RFQ_EXEC_ID_STREAM | position);
    }

    /// ADR 048: a trade's id on both legs (SecondaryExecID), the decimal of its trade number; T-0614: on RFQ's
    /// cluster, with its log incarnation (`VenueIds.tradeId`), as a matching shard's trade id.
    ///
    /// @param event a leg
    /// @return the trade id
    static String tradeId(final RfqEvent event) {
        return event.logIncarnation() != 0L ? VenueIds.tradeId(event.logIncarnation(), event.tradeId())
                : Long.toString(event.tradeId());
    }

    private void send(final Encoder enc, final Session fixSession) {
        // T-0152: all sends serialize through SessionOutboundWriter. T-0182: in the session's dialect.
        final long pos = oeSender.sendEncoded(fixSession, enc);
        if (pos < 0L) {
            LOG.warn("Artio backpressure on RFQ message {} rc={} session={}",
                    enc.getClass().getSimpleName(), pos, fixSession.compositeKey());
        }
    }

    /// T-0302: the invitation, a QuoteRequest (35=R) with the venue's RFQ id, the instrument, the
    /// requester's side (none for a two-way request), the quantity and when quoting closes; T-0342:
    /// and the QuoteType (537) the requester asked for.
    /// T-0355: a line of a list invited `PER_LINE` carries the list's id in RFQReqID (644), unless
    /// [#setPerLineListId] turned it off.
    QuoteRequestEncoder buildInvitation(final RfqEvent event) {
        QuoteRequestEncoder enc = new QuoteRequestEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        RfqIds.Rfq rfq = rfqIds.rfq(event.rfqId());
        if (perLineListId && rfq != null && rfq.listId() != 0L) {
            enc.rFQReqID(RfqIds.venueListId(rfq.listId()));
        }
        invitationEntry(enc.relatedSymGroup(1), event);
        enc.text("Invitation to quote");
        return enc;
    }

    /// T-0355 (`market.rfq.list.invitation: WHOLE_LIST`): a dealer's invitation to a list, one
    /// QuoteRequest (35=R) with the list's id and an entry for each line it is invited to, in line
    /// order, each with the fields of a single invitation.
    ///
    /// @param group the dealer's invitations, one a line
    /// @return the QuoteRequest
    QuoteRequestEncoder buildListInvitation(final List<RfqEvent> group) {
        QuoteRequestEncoder enc = new QuoteRequestEncoder();
        RfqEvent first = group.get(0);
        RfqIds.Rfq rfq = rfqIds.rfq(first.rfqId());
        enc.quoteReqID(rfq != null && rfq.listId() != 0L ? RfqIds.venueListId(rfq.listId())
                : rfqIds.dealerQuoteReqId(first.rfqId()));
        QuoteRequestEncoder.RelatedSymGroupEncoder sym = enc.relatedSymGroup(group.size());
        for (final RfqEvent line : group) {
            invitationEntry(sym, line);
            sym = sym.next();
        }
        enc.text("Invitation to quote");
        return enc;
    }

    /// The NoRelatedSym entry of an invitation: the instrument, the requester's side (none for a
    /// two-way request), the quantity, the QuoteType asked for, when quoting closes and the time.
    private void invitationEntry(final QuoteRequestEncoder.RelatedSymGroupEncoder sym, final RfqEvent event) {
        instrument(sym.instrument(), event.instrumentId());
        if (event.side() == 0 || event.side() == 1) {
            sym.side(event.side() == 0 ? '1' : '2');
        }
        // T-0312 (RQ-12): no OrderQty where the RFQ hides the size; the event keeps the true one.
        if (event.quantity() > 0 && event.status() != RfqEvent.INVITATION_SIZE_HIDDEN) {
            sym.orderQtyData().orderQty(event.quantity(), 0);
        }
        // T-0342: what the requester asked for, 1 Tradeable or 0 Indicative.
        if (event.quoteType() >= 0) {
            sym.quoteType(event.quoteType());
        }
        if (event.expireTimeMs() > 0) {
            sym.expireTime(utc(event.expireTimeMs()));
        }
        sym.transactTime(utc(clock.millis()));
        // T-0313: the requester, when the RFQ's model names it while quoting.
        nameCounterparty(sym.parties(), event, PARTY_ROLE_ORDER_ORIGINATION_FIRM);
    }

    /// T-0302: a QuoteStatusReport (35=AI): about one quote (`withQuote`, with its QuoteID as the
    /// target knows it), or about the whole RFQ (its acknowledgement, with when quoting closes, or
    /// its end).
    /// T-0351: FIX 4.4 requires QuoteID (117) on every QuoteStatusReport. One about the whole RFQ
    /// carries the RFQ's id, `R` and digits, which no quote id the requester is shown can equal (a
    /// dealer tells it from its own QuoteIDs).
    QuoteStatusReportEncoder buildQuoteStatus(final RfqEvent event, final boolean withQuote) {
        QuoteStatusReportEncoder enc = new QuoteStatusReportEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        String quoteId = withQuote ? quoteIdFor(event) : null;
        enc.quoteID(quoteId != null ? quoteId : rfqIds.venueIdOf(event.rfqId()));
        reportInstrument(enc.instrument(), event);
        if (event.expireTimeMs() > 0) {
            enc.expireTime(utc(event.expireTimeMs()));
        }
        enc.quoteStatus(event.status());
        if (!event.text().isEmpty()) {
            enc.text(event.text());
        }
        // T-0357: a report about the requester's counter carries the counter's QuoteRespID.
        String counter = event.requestRef() != 0L ? rfqIds.response(event.requestRef()) : null;
        if (counter != null) {
            enc.quoteRespID(counter);
        }
        return enc;
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", 9): an answer to a QuoteStatusRequest, a
    /// QuoteStatusReport echoing its QuoteStatusReqID, with the quote's ids and prices as the target
    /// knows them; QuoteStatus 9 and no quote when there is none.
    /// T-0351: with no quote, its QuoteID (required by FIX 4.4) is the RFQ's id, or
    /// [RfqIds#NO_RFQ_ID] when no RFQ is named.
    QuoteStatusReportEncoder buildStatusReport(final RfqEvent event) {
        return buildStatusReport(event, null);
    }

    /// T-0363: as [#buildStatusReport(RfqEvent)], to the session of `targetCompId`. A requester is
    /// known by its CompID as well as its session id: what its disconnect ended is reported on a later
    /// logon, under a new session id, with its own QuoteReqID. A QuoteStatus 9 answer echoes the
    /// QuoteID the request named; ExpireTime is when quoting closes on an open RFQ; Text the reason.
    ///
    /// @param event the engine's answer
    /// @param targetCompId the CompID of the session it goes to, or `null` when not known
    /// @return the report
    QuoteStatusReportEncoder buildStatusReport(final RfqEvent event, final @Nullable String targetCompId) {
        QuoteStatusReportEncoder enc = new QuoteStatusReportEncoder();
        String statusReqId = rfqIds.statusRequest(event.requestRef());
        if (statusReqId != null) {
            enc.quoteStatusReqID(statusReqId);
        }
        RfqIds.Rfq rfq = event.rfqId() > 0 ? rfqIds.rfq(event.rfqId()) : null;
        boolean toRequester = rfq != null && isToRequester(rfq, event, targetCompId);
        if (event.rfqId() > 0) {
            enc.quoteReqID(rfq != null && toRequester ? rfq.quoteReqId() : rfqIds.dealerQuoteReqId(event.rfqId()));
        }
        enc.quoteID(statusReportQuoteId(event, toRequester));
        reportInstrument(enc.instrument(), event);
        statusReportPrices(enc, event);
        if (event.expireTimeMs() > 0) {
            enc.expireTime(utc(event.expireTimeMs()));
        }
        statusReportCounter(enc, event);
        enc.quoteStatus(event.status());
        if (!event.text().isEmpty()) {
            enc.text(event.text());
        } else if (event.status() == RfqStatusRefusals.QUOTE_NOT_FOUND) {
            enc.text(NOTHING_FOUND);
        }
        // T-0313: an answer restating a dealer's quote names the dealer, one restating the request to a
        // dealer the requester, when the RFQ's model names them while quoting.
        nameCounterparty(enc.parties(), event,
                toRequester ? PARTY_ROLE_LIQUIDITY_PROVIDER : PARTY_ROLE_ORDER_ORIGINATION_FIRM);
        return enc;
    }

    /// T-0363: whether a status answer goes to the RFQ's requester: its session and participant, or
    /// its CompID when the target's is known.
    private static boolean isToRequester(final RfqIds.Rfq rfq, final RfqEvent event,
                                         final @Nullable String targetCompId) {
        if (rfq.isRequester(event.participantId())) {
            return true;
        }
        return targetCompId != null && !rfq.requesterCompId().isEmpty() && rfq.requesterCompId().equals(targetCompId);
    }

    /// The QuoteID of a status answer: the one the request named, for QuoteStatus 9; the quote's as the
    /// target knows it; or the RFQ's id ([RfqIds#NO_RFQ_ID] when none is named).
    private String statusReportQuoteId(final RfqEvent event, final boolean toRequester) {
        String named = rfqIds.statusRequestQuoteId(event.requestRef());
        if (event.status() == RfqStatusRefusals.QUOTE_NOT_FOUND && named != null) {
            return named;
        }
        if (event.quoteId() > 0) {
            RfqIds.Quote quote = toRequester ? null : rfqIds.quote(event.quoteId());
            return quote != null ? quote.dealerQuoteId() : RfqIds.venueQuoteId(event.quoteId());
        }
        return event.rfqId() > 0 ? rfqIds.venueIdOf(event.rfqId()) : RfqIds.NO_RFQ_ID;
    }

    /// T-0357: a dealer's answer about its countered quote restates the counter's price; T-0312: and the
    /// side the counter trades, which the price is against.
    private static void statusReportCounter(final QuoteStatusReportEncoder enc, final RfqEvent event) {
        if (event.counterPrice() > 0) {
            enc.price(PriceScale.mantissa(event.counterPrice()), PriceScale.exponent(event.counterPrice()));
            if (carriesTradedSide(event)) {
                enc.side(event.side() == 0 ? '1' : '2');
            }
        }
    }

    /// T-0312: a status answer's prices, and the sizes the dealer stated, none where it stated none.
    private static void statusReportPrices(final QuoteStatusReportEncoder enc, final RfqEvent event) {
        if (event.price() > 0) {
            enc.bidPx(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
            if (event.bidSize() > 0) {
                enc.bidSize(event.bidSize(), 0);
            }
        }
        if (event.offerPrice() > 0) {
            enc.offerPx(PriceScale.mantissa(event.offerPrice()), PriceScale.exponent(event.offerPrice()));
            if (event.offerSize() > 0) {
                enc.offerSize(event.offerSize(), 0);
            }
        }
    }

    /// T-0302 (Rule QP-2): a dealer's quote shown to the requester, a Quote (35=S) under the
    /// venue's QuoteID.
    QuoteEncoder buildPresentedQuote(final RfqEvent event) {
        QuoteEncoder enc = new QuoteEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        enc.quoteID(RfqIds.venueQuoteId(event.quoteId()));
        instrument(enc.instrument(), event.instrumentId());
        if (event.quoteType() >= 0) {
            enc.quoteType(event.quoteType());
        }
        // T-0312: the sizes as the dealer sent them, none where it sent none.
        if (event.price() > 0) {
            enc.bidPx(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
            if (event.bidSize() > 0) {
                enc.bidSize(event.bidSize(), 0);
            }
        }
        if (event.offerPrice() > 0) {
            enc.offerPx(PriceScale.mantissa(event.offerPrice()), PriceScale.exponent(event.offerPrice()));
            if (event.offerSize() > 0) {
                enc.offerSize(event.offerSize(), 0);
            }
        }
        if (event.expireTimeMs() > 0) {
            enc.validUntilTime(utc(event.expireTimeMs()));
        }
        enc.transactTime(utc(clock.millis()));
        // T-0357: a re-quote answering the requester's counter carries the counter's QuoteRespID.
        String counter = event.requestRef() != 0L ? rfqIds.response(event.requestRef()) : null;
        if (counter != null) {
            enc.quoteRespID(counter);
        }
        // T-0313: the dealer, when the RFQ's model names it while quoting.
        nameCounterparty(enc.parties(), event, PARTY_ROLE_LIQUIDITY_PROVIDER);
        return enc;
    }

    /// T-0302: a fill, an ExecutionReport (35=8) marked OrdType `D` (Previously Quoted). The
    /// requester's ClOrdID is the QuoteRespID of its hit, the dealer's its own QuoteID; the
    /// OrderID and ExecID are the RFQ's, the same however often the report is built.
    /// T-0303 (api-contracts "RFQ over FIX 4.4", Refusals): a refused acceptance, an
    /// ExecutionReport with ExecType and OrdStatus 8 (Rejected), OrdType D, OrdRejReason 0, the
    /// requester's QuoteRespID as ClOrdID (its QuoteReqID when it sent none), and the reason.
    ExecutionReportEncoder buildResponseRejected(final RfqEvent event) {
        ExecutionReportEncoder enc = new ExecutionReportEncoder();
        String rfqName = RfqIds.venueRfqId(event.rfqId());
        enc.orderID(rfqName + "-1");
        // ADR 048: from the event's journal position, the same in every run.
        enc.execID(execId(event, position));
        RfqIds.Rfq rfq = rfqIds.rfq(event.rfqId());
        String parked = parkedRefusedEcho;
        parkedRefusedEcho = null;
        String hit = event.requestRef() != 0L ? rfqIds.response(event.requestRef())
                : parked != null ? parked : refusedEchoOf(event);
        if (hit != null) {
            enc.clOrdID(hit);
            enc.quoteRespID(hit);
        } else if (rfq != null) {
            enc.clOrdID(rfq.quoteReqId());
        }
        enc.execType('8');
        enc.ordStatus('8');
        enc.ordType('D');
        enc.ordRejReason(ordRejReason(event.text()));
        instrument(enc.instrument(), event.instrumentId());
        int side = event.side() >= 0 ? event.side() : rfq != null ? rfq.side() : 2;
        enc.side(side == 0 ? '1' : side == 1 ? '2' : '7');
        enc.leavesQty(0L, 0);
        enc.cumQty(0L, 0);
        enc.avgPx(0L, 0);
        enc.transactTime(utc(clock.millis()));
        enc.text(event.text());
        return enc;
    }

    /// T-0308 (Feature 011 Rule RK): a risk refusal gets the order's code for its cause, from the venue's
    /// mapper (ADR 021): a kill switch or suspension, or an exceeded limit; every other refusal 0.
    int ordRejReason(final String text) {
        RejectCause cause = ValidationCauses.infer(text);
        if (cause != RejectCause.KILL_SWITCH_ACTIVE && cause != RejectCause.EXCEEDS_LIMIT
                && cause != RejectCause.BREACH_LEVEL) {
            return 0;
        }
        RejectCodeMapper mapper = rejectCodes;
        if (mapper != null) {
            return mapper.ordRejReason(cause);
        }
        return cause == RejectCause.EXCEEDS_LIMIT ? 3 : cause == RejectCause.BREACH_LEVEL ? 99 : 2;
    }

    /// T-0308: the venue's reject codes, for a refused acceptance's OrdRejReason; without them a limit
    /// is 3 and a kill switch 2.
    ///
    /// @param mapper the venue's reject-code mapper
    public void setRejectCodeMapper(final RejectCodeMapper mapper) {
        this.rejectCodes = mapper;
    }

    ExecutionReportEncoder buildTradeExecuted(final RfqEvent event) {
        ExecutionReportEncoder enc = new ExecutionReportEncoder();
        RfqIds.Rfq rfq = rfqIds.rfq(event.rfqId());
        boolean requester = rfq != null && rfq.isRequester(event.participantId());
        String rfqName = RfqIds.venueRfqId(event.rfqId());
        enc.orderID(rfqName + (requester ? "-1" : "-2"));
        // ADR 048: the ExecID from the event's journal position; the trade's id on both legs, in
        // SecondaryExecID (527): FIX 4.4's ExecutionReport has no TradeReportID.
        enc.execID(execId(event, position));
        if (event.tradeId() != 0) {
            enc.secondaryExecID(tradeId(event));
        }
        if (requester) {
            requesterFillIds(enc, event, rfq);
        } else {
            dealerFillIds(enc, event);
        }
        enc.execType('F');
        enc.ordStatus('2');
        enc.ordType('D');
        instrument(enc.instrument(), event.instrumentId());
        enc.side(event.side() == 0 ? '1' : '2');
        enc.orderQtyData().orderQty(event.quantity(), 0);
        enc.lastPx(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
        enc.lastQty(event.quantity(), 0);
        enc.leavesQty(0L, 0);
        enc.cumQty(event.quantity(), 0);
        enc.avgPx(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
        // T-0307 (ADR 049): the time the trade executed, the same in every copy and on a resend; an
        // entry written before T-0307 has none, and takes the clock as before.
        long time = event.transactTimeMs() != 0L ? event.transactTimeMs() : clock.millis();
        enc.transactTime(utc(time));
        enc.tradeDate(tradeDate(event.instrumentId(), time));
        String account = event.accountId() != 0 ? accountNames.apply(event.accountId()) : null;
        if (account != null) {
            enc.account(account);
        }
        // T-0313: the other side, when the RFQ's model names it on the fill: the dealer to the requester
        // as Liquidity Provider, the requester to the dealer as Contra Firm.
        nameCounterparty(enc.parties(), event, requester ? PARTY_ROLE_LIQUIDITY_PROVIDER : PARTY_ROLE_CONTRA_FIRM);
        return enc;
    }

    /// The requester's fill names its QuoteRespID as ClOrdID; T-0303: under AUTO_BEST the requester sent
    /// no QuoteResponse, and its fill names its RFQ.
    private void requesterFillIds(final ExecutionReportEncoder enc, final RfqEvent event,
                                  final RfqIds.@Nullable Rfq rfq) {
        String hit = rfqIds.response(event.requestRef());
        if (hit != null) {
            enc.clOrdID(hit);
            enc.quoteRespID(hit);
        } else if (rfq != null) {
            enc.clOrdID(rfq.quoteReqId());
        }
    }

    /// The dealer's fill names its QuoteID as ClOrdID; T-0357: one from its accept of a counter carries
    /// that accept's QuoteRespID.
    private void dealerFillIds(final ExecutionReportEncoder enc, final RfqEvent event) {
        String quoteId = quoteIdFor(event);
        if (quoteId != null) {
            enc.clOrdID(quoteId);
        }
        String accept = event.requestRef() != 0L ? rfqIds.response(event.requestRef()) : null;
        if (accept != null) {
            enc.quoteRespID(accept);
        }
    }

    /// T-0302: the outcome or a counter, told to a dealer: a QuoteResponse (35=AJ) with the
    /// venue's QuoteRespID, the dealer's own QuoteID and the QuoteRespType.
    /// T-0351: no QuoteReqID, which FIX 4.4's QuoteResponse does not have: the dealer's QuoteID names
    /// the quote, and so the RFQ. The engine tells a dealer without a quote by QuoteStatusReport
    /// instead; should a notice still name no quote, its QuoteID is the RFQ's id.
    /// T-0314: a cover or done-away notice (QuoteRespType 4 or 5) carries the event's price as Price
    /// (44), the traded price under dealer-feedback BEST. T-0357: a counter (2) carries its price as Price
    /// (44), Side (54) and OrderQty (38), and on a two-way request BidPx and OfferPx.
    QuoteResponseEncoder buildDealerNotice(final RfqEvent event) {
        QuoteResponseEncoder enc = new QuoteResponseEncoder();
        // ADR 048: numbered by the notice's journal position, the same in every run.
        enc.quoteRespID(RfqIds.venueRfqId(event.rfqId()) + "-N" + position);
        String quoteId = quoteIdFor(event);
        enc.quoteID(quoteId != null ? quoteId : RfqIds.venueRfqId(event.rfqId()));
        enc.quoteRespType(event.status());
        instrument(enc.instrument(), event.instrumentId());
        if (event.status() == QUOTE_RESP_COVER || event.status() == QUOTE_RESP_DONE_AWAY) {
            coverPrice(enc, event);
        } else if (event.status() == QUOTE_RESP_COUNTER) {
            counterTerms(enc, event);
        } else {
            noticePrices(enc, event);
        }
        if (!event.text().isEmpty()) {
            enc.text(event.text());
        }
        return enc;
    }

    /// T-0314 (RQ-14): under dealer-feedback BEST, a cover or done-away notice's traded price, as Price
    /// (44); T-0312: with the side the requester traded, Side (54).
    private static void coverPrice(final QuoteResponseEncoder enc, final RfqEvent event) {
        if (event.price() > 0) {
            enc.price(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
            if (carriesTradedSide(event)) {
                enc.side(event.side() == 0 ? '1' : '2');
            }
        }
    }

    /// T-0357 (design "Counters"): the counter's price as Price (44), the side the requester trades, the
    /// size; on a two-way request its bid and offer as BidPx and OfferPx too.
    private static void counterTerms(final QuoteResponseEncoder enc, final RfqEvent event) {
        if (event.price() > 0) {
            enc.price(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
        }
        enc.side(event.side() == 0 ? '1' : '2');
        // T-0312: no size where the RFQ hides it (the event's quantity is 0 then).
        if (event.quantity() > 0) {
            enc.orderQtyData().orderQty(event.quantity(), 0);
        }
        // A two-way counter journaled before T-0312, passed on as it was.
        if (event.side() == 2) {
            noticePrices(enc, event);
        }
    }

    /// A notice's prices as BidPx and OfferPx, each where there is one.
    private static void noticePrices(final QuoteResponseEncoder enc, final RfqEvent event) {
        if (event.price() > 0) {
            enc.bidPx(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
        }
        if (event.offerPrice() > 0) {
            enc.offerPx(PriceScale.mantissa(event.offerPrice()), PriceScale.exponent(event.offerPrice()));
        }
    }

    /// T-0312: whether the event's `side` is a traded side: an event this run made (version 0, never
    /// encoded) or one journaled from schema version 15 on. Before, a notice's and a status answer's side
    /// was always 0, which is no side at all.
    private static boolean carriesTradedSide(final RfqEvent event) {
        return event.schemaVersion() == 0 || event.schemaVersion() >= TRADED_SIDE_SCHEMA_VERSION;
    }

    /// T-0302: a refused QuoteRequest, a QuoteRequestReject (35=AG) with the requester's
    /// QuoteReqID, the QuoteRequestRejectReason and the instrument, which FIX 4.4 requires.
    QuoteRequestRejectEncoder buildRequestReject(final RfqEvent event) {
        QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        enc.quoteRequestRejectReason(event.status());
        instrument(enc.relatedSymGroup(1).instrument(), event.instrumentId());
        if (!event.text().isEmpty()) {
            enc.text(event.text());
        }
        return enc;
    }

    /// T-0355: a list refused as a whole, one QuoteRequestReject (35=AG) to the requester: its QuoteReqID,
    /// the reason and Text of the refusal, and NoRelatedSym naming each line refused.
    ///
    /// @param group the lines' refusals, in line order
    /// @return the QuoteRequestReject
    QuoteRequestRejectEncoder buildListReject(final List<RfqEvent> group) {
        QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
        RfqEvent first = group.get(0);
        enc.quoteReqID(quoteReqIdFor(first));
        enc.quoteRequestRejectReason(first.status());
        QuoteRequestRejectEncoder.RelatedSymGroupEncoder sym = enc.relatedSymGroup(group.size());
        for (final RfqEvent line : group) {
            instrument(sym.instrument(), line.instrumentId());
            sym = sym.next();
        }
        if (!first.text().isEmpty()) {
            enc.text(first.text());
        }
        return enc;
    }

    /// T-0351: the Instrument of a QuoteStatusReport, which FIX 4.4 requires: the event's, else its
    /// RFQ's, else [RfqIds#NO_SYMBOL] (a status answer about nothing the venue knows).
    private void reportInstrument(final InstrumentEncoder enc, final RfqEvent event) {
        int instrumentId = event.instrumentId();
        if (instrumentId <= 0) {
            RfqIds.Rfq rfq = event.rfqId() > 0 ? rfqIds.rfq(event.rfqId()) : null;
            instrumentId = rfq != null ? rfq.instrumentId() : 0;
        }
        if (instrumentId > 0) {
            instrument(enc, instrumentId);
        } else {
            enc.symbol(RfqIds.NO_SYMBOL);
        }
    }

    private void instrument(final InstrumentEncoder enc, final int instrumentId) {
        InstrumentService service = instruments;
        Instrument instrument = service != null ? service.findInstrument(instrumentId).orElse(null) : null;
        if (instrument == null) {
            enc.symbol(Integer.toString(instrumentId));
            return;
        }
        enc.symbol(instrument.symbol());
        fixFields.reference(enc, instrument.reference());
    }

    private byte[] tradeDate(final int instrumentId, final long epochMs) {
        TradingDates dates = tradingDates;
        LocalDate date = dates != null ? dates.tradingDateAt(instrumentId, Instant.ofEpochMilli(epochMs))
                : LocalDate.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
        return date.format(DateTimeFormatter.BASIC_ISO_DATE).getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] utc(final long epochMs) {
        return UTC.format(Instant.ofEpochMilli(epochMs)).getBytes(StandardCharsets.US_ASCII);
    }
}
