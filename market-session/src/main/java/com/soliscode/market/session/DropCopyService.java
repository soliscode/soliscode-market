/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.agrona.DirectBuffer;
import org.agrona.collections.LongArrayList;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.TradingDates;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.artiogen.builder.NewsEncoder;
import com.soliscode.market.session.artiogen.builder.TradeCaptureReportEncoder;
import com.soliscode.market.session.artiogen.builder.TradeCaptureReportRequestAckEncoder;
import com.soliscode.market.session.artiogen.decoder.TradeCaptureReportRequestDecoder;

import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// T-0606 (ADR 064, sections 3 and 4): drop copy's reports and sessions, the same in the drop-copy role (fed from
/// every shard's recorded output) and in a gateway off a matching cluster (fed from its outbound poller).
///
/// - **The window:** the reports kept, in memory ([DropCopyWindow]), for the last `replay-days` trading dates.
///   Its earliest date is one for every instrument: the earliest current trading date among the instruments, and
///   the `replay-days − 1` dates of kept reports before it.
/// - **A session** gets only its firm's trades, on every path. At its Logon it starts at 1, is sent a News message
///   saying what it gets and how far back it can ask, and gets the default subscription (every report of its
///   instrument's current trading date or later, then every report as it is read), or, with the default
///   subscription off, only the reports read from then on.
/// - **A TradeCaptureReportRequest** (35=AD, all trades) is answered with a TradeCaptureReportRequestAck (35=AQ),
///   then a snapshot of the reports read when it arrived, from its start moved back by the recovery margin; under
///   `SubscriptionRequestType` 1 the reports after it carry its `TradeRequestID` until a request of type 2 ends it.
///   A start before the window's earliest date is refused, naming it.
/// - **`PossResend=Y`** marks a report made before the session's Logon (or the request that asked for it) plus
///   the resend margin, in real time.
/// - **A slow session** whose place has left the window is logged out with a text that says how far behind it was.
///
/// Thread safety: [#pairer] is fed from one thread; logons, logoffs and requests come from an Artio library's
/// thread and are posted to the sender thread, which owns every session's state.
public final class DropCopyService {

    /// The settings (`market.drop-copy.*`).
    ///
    /// @param replayDays how many trading dates the window keeps, at least 2
    /// @param resendMarginNs `resend-margin`: a report made up to this after a Logon or request is marked
    /// @param recoveryMarginMs `recovery-margin`: how far, in venue time, a request's start is moved back
    /// @param defaultSubscription `default-subscription`: `true` for `current-date`, `false` for `none`
    public record Settings(int replayDays, long resendMarginNs, long recoveryMarginMs,
            boolean defaultSubscription) {

        /// The defaults: 2 dates, 1 second, 1 minute, `current-date`.
        public static final Settings DEFAULTS = new Settings(2, TimeUnit.SECONDS.toNanos(1),
                TimeUnit.MINUTES.toMillis(1), true);

        /// Checks the settings.
        public Settings {
            if (replayDays < 2) {
                throw new IllegalArgumentException("market.drop-copy.replay-days must be at least 2: " + replayDays);
            }
            if (resendMarginNs < 0 || recoveryMarginMs < 0) {
                throw new IllegalArgumentException("market.drop-copy margins must not be negative");
            }
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(DropCopyService.class);
    private static final long IDLE_PARK_NANOS = TimeUnit.MICROSECONDS.toNanos(100);
    private static final long BOUND_EVERY_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int SENDS_PER_TURN = 64;
    private static final char SNAPSHOT = '0';
    private static final char SNAPSHOT_AND_UPDATES = '1';
    private static final char END = '2';
    private static final int RESULT_SUCCESSFUL = 0;
    private static final int RESULT_TYPE_NOT_SUPPORTED = 8;
    private static final int RESULT_OTHER = 99;
    private static final int STATUS_ACCEPTED = 0;
    private static final int STATUS_COMPLETED = 1;
    private static final int STATUS_REJECTED = 2;
    private static final long[] NO_PLACES = new long[0];
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss[.SSS]");
    /// The fields a TradeCaptureReportRequest may have here: the standard header and trailer, and the request's id,
    /// type, subscription type and its dates (one `TransactTime` or `TradeDate`), and the fields that filter nothing (a
    /// text, the response's transport and destination). Any other (an instrument, a party, an
    /// order, a trade, a security, a side, ...) is a filter this venue does not apply, so the request is refused
    /// rather than answered with every trade (Codex's review).
    /// A length field's data field, whose bytes are not read as fields.
    private static final Map<Integer, Integer> DATA_FIELDS = Map.of(90, 91, 93, 89, 212, 213, 354, 355);
    private static final Set<Integer> REQUEST_FIELDS = Set.of(
            8, 9, 35, 49, 56, 34, 52, 43, 97, 122, 50, 57, 115, 116, 128, 129, 142, 143, 144, 145, 369, 627, 628, 629,
            630, 1128, 1129, 1156, 89, 93, 10, 90, 91, 212, 213, 347,
            568, 569, 263, 580, 75, 60, 58, 354, 355, 725, 726);


    /// A request, as read on the library's thread.
    private record Request(String id, int type, char subscription, @Nullable String transactTime,
            @Nullable String tradeDate, boolean filtered, long realNs) {
    }

    /// One logged-on session's state, owned by the sender thread.
    private static final class Sub {
        private final String key;
        private final Session session;
        private final int firmId;
        private final long startRealNs;
        private final long startVenueMs;
        private final boolean defaultSubscription;
        private final Map<Integer, LocalDate> fromDates = new HashMap<>();
        private long cursor;
        /// The window's end at the Logon: the default subscription's dates hold only for the reports read before it.
        private long logonEnd;
        private boolean newsPending = true;
        private final Queue<TradeCaptureReportRequestAckEncoder> acks = new ArrayDeque<>();
        private @Nullable String requestId;
        private long requestRealNs;
        private boolean tagLive;
        /// A request's snapshot: the places it counted, the next to send, and how many were let go of meanwhile.
        private long[] snapPlaces = NO_PLACES;
        private int snapIndex;
        private int snapLost;
        private long snapFromVenueMs;
        private @Nullable LocalDate snapFromDate;

        Sub(final String keyArg, final Session sessionArg, final int firmIdArg, final long startRealNsArg,
                final long startVenueMsArg, final boolean defaultSubscriptionArg, final long cursorArg) {
            this.key = keyArg;
            this.session = sessionArg;
            this.firmId = firmIdArg;
            this.startRealNs = startRealNsArg;
            this.startVenueMs = startVenueMsArg;
            this.defaultSubscription = defaultSubscriptionArg;
            this.cursor = cursorArg;
        }
    }

    private final Settings settings;
    private final ArtioTradeCaptureReportBuilder builder;
    private final VenueClock clock;
    private final @Nullable TradingDates dates;
    private final @Nullable InstrumentService instruments;
    private final LongSupplier realNanos;
    private final DropCopyWindow window = new DropCopyWindow();
    private final DropCopyPairer pairer;
    /// Logons, logoffs, requests and paired trades, in the one order they came in (Codex's review: a report and a
    /// Logon or request must not change places), on their way to the sender thread, which alone keeps the window.
    private final Queue<Runnable> posted = new ConcurrentLinkedQueue<>();
    private final @Nullable Set<Integer> firms;
    /// T-0617: what else a reset lets go of (the drop-copy role's RFQ pairing).
    private final List<Runnable> onReset = new CopyOnWriteArrayList<>();
    private final Map<String, Sub> sessions = new HashMap<>();
    private final TradeCaptureReportRequestDecoder requestDecoder = new TradeCaptureReportRequestDecoder();
    private volatile boolean running = true;
    private @Nullable Thread thread;
    private long nextBoundNanos;
    private LocalDate earliest = LocalDate.MIN;

    /// Creates the service; nothing is sent until [#start] (or [#sendOnce], in a test).
    ///
    /// @param settingsArg the settings
    /// @param builderArg builds each report
    /// @param pairerFactory makes the pairer from the sink that keeps each report
    /// @param clockArg the venue clock
    /// @param datesArg the trading dates, or `null` (UTC dates)
    /// @param instrumentsArg the instruments, or `null` (the window's dates alone bound it)
    /// @param realNanosArg real time, epoch nanoseconds
    public DropCopyService(final Settings settingsArg, final ArtioTradeCaptureReportBuilder builderArg,
            final Function<DropCopyPairer.Sink, DropCopyPairer> pairerFactory,
            final VenueClock clockArg, final @Nullable TradingDates datesArg,
            final @Nullable InstrumentService instrumentsArg, final LongSupplier realNanosArg) {
        this(settingsArg, builderArg, pairerFactory, clockArg, datesArg, instrumentsArg, realNanosArg, null);
    }

    /// Creates the service of a drop-copy role's partition, which keeps only its firms' trades (ADR 064, section 3).
    ///
    /// @param settingsArg the settings
    /// @param builderArg builds each report
    /// @param pairerFactory makes the pairer from the sink that keeps each report
    /// @param clockArg the venue clock
    /// @param datesArg the trading dates, or `null` (UTC dates)
    /// @param instrumentsArg the instruments, or `null` (the window's dates alone bound it)
    /// @param realNanosArg real time, epoch nanoseconds
    /// @param firmsArg the partition's firms: a trade is kept only if one of its two firms is one; `null` keeps every
    ///        trade (a gateway off a matching cluster)
    public DropCopyService(final Settings settingsArg, final ArtioTradeCaptureReportBuilder builderArg,
            final Function<DropCopyPairer.Sink, DropCopyPairer> pairerFactory,
            final VenueClock clockArg, final @Nullable TradingDates datesArg,
            final @Nullable InstrumentService instrumentsArg, final LongSupplier realNanosArg,
            final @Nullable Set<Integer> firmsArg) {
        this.firms = firmsArg == null ? null : Set.copyOf(firmsArg);
        this.settings = settingsArg;
        this.builder = builderArg;
        this.clock = clockArg;
        this.dates = datesArg;
        this.instruments = instrumentsArg;
        this.realNanos = realNanosArg;
        this.pairer = pairerFactory.apply(this::arrive);
    }

    /// Real time in epoch nanoseconds, from the wall clock.
    ///
    /// @return the time
    public static long realEpochNanos() {
        return RealTime.millis() * 1_000_000L;
    }

    /// A paired trade, on the pairer's thread (a reader of the output, or a gateway's outbound poller): handed to the
    /// sender thread with no lock (T-0606, review: the window's lock must not hold up a gateway's outbound path),
    /// and only if it is one of the partition's firms'.
    private void arrive(final DropCopyReport report) {
        Set<Integer> kept = firms;
        if (kept != null && !kept.contains(report.trade().aggressorFirmId())
                && !kept.contains(report.trade().passiveFirmId())) {
            return;
        }
        posted.offer(() -> window.append(report));
    }

    /// Where the fill records go, to be paired and kept.
    ///
    /// @return the pairer
    public DropCopyPairer pairer() {
        return pairer;
    }

    /// An RFQ trade (off a matching cluster): kept as it is, its id `R` and the trade id.
    ///
    /// @param trade the trade, its time venue time
    /// @param instrumentId its instrument, or -1 if not known
    public void onRfqTrade(final DropCopyTradeRecord trade, final int instrumentId) {
        long venueMs = trade.transactTimeMs();
        arrive(new DropCopyReport(trade, "R" + trade.secondaryExecId(), realNanos.getAsLong(), instrumentId,
                DropCopyPairer.tradeDate(dates, Math.max(instrumentId, 0), venueMs)));
    }

    /// A drop-copy session has logged on (the library's thread).
    ///
    /// @param key the session's key
    /// @param session the Artio session
    /// @param firmId its firm
    public void logon(final String key, final Session session, final int firmId) {
        long now = realNanos.getAsLong();
        long venueNow = clock.venueMillisAt(now / 1_000_000L);
        posted.add(() -> {
            long cursor = settings.defaultSubscription() ? window.base() : window.end();
            Sub sub = new Sub(key, session, firmId, now, venueNow, settings.defaultSubscription(), cursor);
            sub.logonEnd = window.end();
            sessions.put(key, sub);
            LOG.info("Drop copy: session {} of firm {} logged on, from place {}", key, firmId, cursor);
        });
    }

    /// A drop-copy session has gone (the library's thread): nothing is kept for it; its next Logon gets what it
    /// asks for.
    ///
    /// @param key the session's key
    /// @param session the Artio session that went (a late disconnect of a session since replaced changes nothing)
    @SuppressWarnings("ReferenceEquality") // Artio sessions by identity: a re-logon brings a new one
    public void logoff(final String key, final Session session) {
        posted.add(() -> {
            Sub sub = sessions.get(key);
            if (sub != null && sub.session == session) {
                sessions.remove(key);
            }
        });
    }

    /// A TradeCaptureReportRequest on a drop-copy session (the library's thread).
    ///
    /// @param key the session's key
    /// @param buffer the message
    /// @param offset where it starts
    /// @param length its length
    public void onRequest(final String key, final DirectBuffer buffer, final int offset, final int length) {
        requestDecoder.reset();
        requestDecoder.decode(new MutableAsciiBuffer(buffer), offset, length);
        String transactTime = null;
        String tradeDate = null;
        TradeCaptureReportRequestDecoder.DatesGroupDecoder group = requestDecoder.hasNoDatesGroupCounter()
                ? requestDecoder.datesGroup() : null;
        if (group != null) {
            if (group.hasTransactTime()) {
                transactTime = group.transactTimeAsString();
            } else if (group.hasTradeDate()) {
                tradeDate = group.tradeDateAsString();
            }
        }
        boolean filtered = unsupportedField(buffer, offset, length);
        char subscription = requestDecoder.hasSubscriptionRequestType() ? requestDecoder.subscriptionRequestType()
                : SNAPSHOT;
        Request request = new Request(requestDecoder.tradeRequestIDAsString(), requestDecoder.tradeRequestType(),
                subscription, transactTime, tradeDate, filtered, realNanos.getAsLong());
        posted.add(() -> apply(key, request));
    }

    /// Whether a request has a field outside [#REQUEST_FIELDS].
    ///
    /// @param buffer the message
    /// @param offset where it starts
    /// @param length its length
    /// @return `true` if it does
    static boolean unsupportedField(final DirectBuffer buffer, final int offset, final int length) {
        int end = offset + length;
        int i = offset;
        int dataLength = -1;
        int dataTag = 0;
        while (i < end) {
            int tag = 0;
            while (i < end && buffer.getByte(i) != '=') {
                tag = tag * 10 + (buffer.getByte(i) - '0');
                i++;
            }
            i++; // the '='
            if (!REQUEST_FIELDS.contains(tag)) {
                return true;
            }
            if (tag == dataTag && dataLength >= 0) {
                i += dataLength + 1; // a data field's bytes, by its length field (Codex's second review), and its SOH
                dataLength = -1;
                continue;
            }
            int value = 0;
            while (i < end && buffer.getByte(i) != 1) {
                value = value * 10 + (buffer.getByte(i) - '0');
                i++;
            }
            i++; // the SOH
            int data = DATA_FIELDS.getOrDefault(tag, 0);
            if (data != 0) {
                dataTag = data;
                dataLength = value;
            }
        }
        return false;
    }

    /// T-0617 (ADR 067, section 9): something else a [#reset] lets go of: the drop-copy role's waiting RFQ legs.
    ///
    /// @param also run at each reset, on the resetting thread
    public void alsoOnReset(final Runnable also) {
        onReset.add(also);
    }

    /// A test venue's reset (`market.testing.reset-enabled`): the kept reports and the waiting legs are let go of,
    /// so that one test's trades do not reach the next one's sessions.
    public void reset() {
        pairer.clear();
        for (final Runnable also : onReset) {
            also.run();
        }
        posted.add(() -> {
            window.clear();
            for (final Sub sub : sessions.values()) {
                sub.cursor = window.end();
                sub.snapPlaces = NO_PLACES;
            }
        });
    }

    /// Starts the sender thread.
    public void start() {
        Thread started = new Thread(this::run, "drop-copy-sender");
        started.setDaemon(true);
        thread = started;
        started.start();
    }

    /// Stops the sender thread.
    public void stop() {
        running = false;
        Thread started = thread;
        if (started != null) {
            LockSupport.unpark(started);
        }
    }

    private void run() {
        while (running) {
            int work;
            try {
                work = sendOnce();
            } catch (final RuntimeException e) {
                LOG.error("Drop copy: the sender's turn failed; it goes on", e);
                work = 0;
            }
            if (work == 0) {
                LockSupport.parkNanos(IDLE_PARK_NANOS);
            }
        }
    }

    /// One turn of the sender: posted work, the window's bound now and then, and each session's next reports.
    ///
    /// @return how much was done
    int sendOnce() {
        int work = 0;
        for (Runnable task = posted.poll(); task != null; task = posted.poll()) {
            task.run();
            work++;
        }
        long now = System.nanoTime();
        if (now - nextBoundNanos >= 0) {
            nextBoundNanos = now + BOUND_EVERY_NANOS;
            bound();
        }
        for (final Sub sub : new ArrayList<>(sessions.values())) {
            work += send(sub);
        }
        return work;
    }

    /// The window's earliest date kept, for every instrument.
    ///
    /// @return the date
    LocalDate earliest() {
        return earliest;
    }

    /// The reports kept (a test's).
    ///
    /// @return the window
    DropCopyWindow window() {
        return window;
    }

    private void bound() {
        long venueNow = clock.venueMillisAt(realNanos.getAsLong() / 1_000_000L);
        LocalDate current = earliestCurrentDate(venueNow);
        List<LocalDate> kept = window.dates();
        LocalDate bound = current;
        int earlier = 0;
        for (int i = kept.size() - 1; i >= 0 && earlier < settings.replayDays() - 1; i--) {
            if (kept.get(i).isBefore(current)) {
                bound = kept.get(i);
                earlier++;
            }
        }
        earliest = bound;
        window.letGoBefore(bound);
    }

    private LocalDate earliestCurrentDate(final long venueMs) {
        InstrumentService known = instruments;
        LocalDate min = null;
        if (known != null) {
            for (final Instrument instrument : known.allInstruments()) {
                LocalDate date = DropCopyPairer.tradeDate(dates, instrument.id(), venueMs);
                if (min == null || date.isBefore(min)) {
                    min = date;
                }
            }
        }
        return min != null ? min : DropCopyPairer.tradeDate(null, 0, venueMs);
    }

    private int send(final Sub sub) {
        if (!sendPending(sub)) {
            return 0;
        }
        int sent = sendSnapshot(sub);
        if (sent < 0) {
            return -sent - 1;
        }
        return sent + sendLive(sub, SENDS_PER_TURN - sent);
    }

    /// The News at Logon and a request's answer, before any report.
    ///
    /// @return whether both are sent (or none waits)
    private boolean sendPending(final Sub sub) {
        if (sub.newsPending) {
            if (SessionOutboundWriter.sendOnce(sub.session, news(sub)) < 0) {
                return false;
            }
            sub.newsPending = false;
        }
        for (TradeCaptureReportRequestAckEncoder ack = sub.acks.peek(); ack != null; ack = sub.acks.peek()) {
            if (SessionOutboundWriter.sendOnce(sub.session, ack) < 0) {
                return false;
            }
            sub.acks.poll();
        }
        return true;
    }

    /// A request's snapshot, before the live reports: the reports it counted, in their order; the last of them sent
    /// says `LastRptRequested`, and a report let go of before it was sent (a date that left the window meanwhile) is
    /// told of in a second answer, once the rest are sent.
    ///
    /// @return how many were sent, or `-(sent + 1)` if a send was refused (the live reports wait)
    private int sendSnapshot(final Sub sub) {
        int sent = 0;
        while (sub.snapIndex < sub.snapPlaces.length && sent < SENDS_PER_TURN) {
            DropCopyReport report = window.at(sub.snapPlaces[sub.snapIndex]);
            if (report == null) {
                sub.snapLost++;
                sub.snapIndex++;
                continue;
            }
            boolean last = sub.snapIndex == sub.snapPlaces.length - 1;
            if (!sendReport(sub, report, sub.requestRealNs, sub.requestId, last)) {
                return -sent - 1;
            }
            sub.snapIndex++;
            sent++;
        }
        if (sub.snapLost > 0 && sub.snapIndex == sub.snapPlaces.length) {
            TradeCaptureReportRequestAckEncoder shortfall = new TradeCaptureReportRequestAckEncoder();
            shortfall.tradeRequestID(Objects.requireNonNull(sub.requestId)).tradeRequestType(0)
                    .tradeRequestResult(RESULT_OTHER).tradeRequestStatus(STATUS_COMPLETED)
                    .text(sub.snapLost + " of the snapshot's reports left the window before they were sent; the "
                            + "earliest trading date kept is " + earliest.format(DateTimeFormatter.BASIC_ISO_DATE));
            sub.acks.add(shortfall);
            sub.snapLost = 0;
        }
        return sent;
    }

    /// The session's reports as they are read.
    ///
    /// @return how many were sent
    private int sendLive(final Sub sub, final int most) {
        int sent = 0;
        while (sent < most && sub.cursor < window.end()) {
            if (sub.cursor < window.base()) {
                behind(sub);
                return sent;
            }
            DropCopyReport report = window.at(sub.cursor);
            if (report == null) {
                return sent;
            }
            if (!live(sub, report)) {
                sub.cursor++;
                continue;
            }
            if (!sendReport(sub, report, sub.startRealNs, sub.tagLive ? sub.requestId : null, false)) {
                return sent;
            }
            sub.cursor++;
            sent++;
        }
        return sent;
    }

    private boolean live(final Sub sub, final DropCopyReport report) {
        // Codex's review: no filter by the window's earliest date here: a report a shard read late, older than the
        // window, is still the session's to get; only a place that has left the window is lost, and told.
        if (!report.involves(sub.firmId)) {
            return false;
        }
        // Codex's second review: every report read after the Logon is the session's, whatever its date.
        if (!sub.defaultSubscription || sub.cursor >= sub.logonEnd) {
            return true;
        }
        LocalDate from = sub.fromDates.computeIfAbsent(report.instrumentId(),
                id -> DropCopyPairer.tradeDate(dates, Math.max(id, 0), sub.startVenueMs));
        return !report.tradeDate().isBefore(from);
    }

    private boolean inSnapshot(final Sub sub, final DropCopyReport report) {
        // A snapshot holds to the window (Codex's second review): an expired report still behind newer ones is not
        // counted, whatever the request's start moved back by the margin.
        if (!report.involves(sub.firmId) || report.tradeDate().isBefore(earliest)) {
            return false;
        }
        LocalDate fromDate = sub.snapFromDate;
        if (fromDate != null) {
            return !report.tradeDate().isBefore(fromDate);
        }
        return report.trade().transactTimeMs() >= sub.snapFromVenueMs;
    }

    private boolean sendReport(final Sub sub, final DropCopyReport report, final long sinceRealNs,
            final @Nullable String requestId, final boolean last) {
        TradeCaptureReportEncoder encoder;
        try {
            encoder = builder.build(report.trade(), sub.firmId, report.reportId());
        } catch (final RuntimeException e) {
            LOG.warn("Drop copy: report {} cannot be built for {}; passed over", report.reportId(), sub.key, e);
            return true;
        }
        if (report.realTimeNs() < sinceRealNs + settings.resendMarginNs()) {
            encoder.header().possResend(true);
        }
        if (requestId != null) {
            encoder.tradeRequestID(requestId);
            if (last) {
                encoder.lastRptRequested(true);
            }
        }
        return SessionOutboundWriter.sendOnce(sub.session, encoder) >= 0;
    }

    private void behind(final Sub sub) {
        long reports = window.end() - sub.cursor;
        String text = "Drop copy: " + reports + " reports behind, some no longer kept; earliest kept trading date "
                + earliest.format(DateTimeFormatter.BASIC_ISO_DATE)
                + ". Log on again and send a TradeCaptureReportRequest";
        LOG.warn("Drop copy: session {} logged out: {}", sub.key, text);
        sessions.remove(sub.key);
        SessionOutboundWriter.logoutAndDisconnect(sub.session, text);
    }

    private NewsEncoder news(final Sub sub) {
        String kept = earliest.equals(LocalDate.MIN) ? "today" : earliest.format(DateTimeFormatter.BASIC_ISO_DATE);
        String text = sub.defaultSubscription
                ? "Drop copy: every report of each instrument's current trading date, then every new one."
                : "Drop copy: every new report.";
        NewsEncoder news = new NewsEncoder();
        news.headline("Drop copy subscription");
        news.linesOfTextGroup(1).text(text + " Reports are kept from trading date " + kept
                + "; a TradeCaptureReportRequest (35=AD) with TradeDate (75) " + kept + " recovers them all.");
        return news;
    }

    private void apply(final String key, final Request request) {
        Sub sub = sessions.get(key);
        if (sub == null) {
            return;
        }
        TradeCaptureReportRequestAckEncoder ack = new TradeCaptureReportRequestAckEncoder();
        ack.tradeRequestID(request.id()).tradeRequestType(request.type())
                .subscriptionRequestType(request.subscription());
        sub.acks.add(ack);
        if (request.subscription() == END) {
            if (request.id().equals(sub.requestId)) {
                sub.snapPlaces = NO_PLACES;
                sub.tagLive = false;
            }
            ack.tradeRequestResult(RESULT_SUCCESSFUL).tradeRequestStatus(STATUS_ACCEPTED).totNumTradeReports(0);
            return;
        }
        if (request.type() != 0) {
            ack.tradeRequestResult(RESULT_TYPE_NOT_SUPPORTED).tradeRequestStatus(STATUS_REJECTED)
                    .text("Only TradeRequestType 0 (all trades) is supported");
            return;
        }
        if (request.filtered() || (request.subscription() != SNAPSHOT
                && request.subscription() != SNAPSHOT_AND_UPDATES)) {
            ack.tradeRequestResult(RESULT_OTHER).tradeRequestStatus(STATUS_REJECTED)
                    .text("Filters and other subscription types are not supported");
            return;
        }
        String refused = start(sub, request);
        if (refused != null) {
            ack.tradeRequestResult(RESULT_OTHER).tradeRequestStatus(STATUS_REJECTED).text(refused);
            return;
        }
        sub.requestId = request.id();
        sub.requestRealNs = request.realNs();
        sub.tagLive = request.subscription() == SNAPSHOT_AND_UPDATES;
        LongArrayList places = new LongArrayList();
        for (long place = window.base(); place < window.end(); place++) {
            DropCopyReport report = window.at(place);
            if (report != null && inSnapshot(sub, report)) {
                places.addLong(place);
            }
        }
        sub.snapPlaces = places.toLongArray();
        sub.snapIndex = 0;
        sub.snapLost = 0;
        int count = sub.snapPlaces.length;
        ack.tradeRequestResult(RESULT_SUCCESSFUL).tradeRequestStatus(STATUS_ACCEPTED).totNumTradeReports(count);
    }

    /// Sets a request's start on the session, or says why it is refused.
    private @Nullable String start(final Sub sub, final Request request) {
        String date = earliest.format(DateTimeFormatter.BASIC_ISO_DATE);
        // Codex's review: instruments change date at different times, so the date is what to ask from.
        String keptText = "the earliest trading date kept is " + date + "; a request with TradeDate (75) " + date
                + " recovers every report kept";
        if (request.transactTime() != null) {
            long startMs;
            try {
                startMs = LocalDateTime.parse(request.transactTime(), TIMESTAMP).toInstant(ZoneOffset.UTC)
                        .toEpochMilli();
            } catch (final DateTimeParseException e) {
                return "TransactTime cannot be read: " + request.transactTime();
            }
            if (!covered(startMs)) {
                return "The start is before what is kept: " + keptText;
            }
            sub.snapFromDate = null;
            sub.snapFromVenueMs = startMs - settings.recoveryMarginMs();
            return null;
        }
        LocalDate from = earliest;
        if (request.tradeDate() != null) {
            try {
                from = LocalDate.parse(request.tradeDate(), DateTimeFormatter.BASIC_ISO_DATE);
            } catch (final DateTimeParseException e) {
                return "TradeDate cannot be read: " + request.tradeDate();
            }
            if (from.isBefore(earliest)) {
                return "The start is before what is kept: " + keptText;
            }
        }
        sub.snapFromDate = from;
        return null;
    }

    /// Whether every instrument's trading date at a venue time is kept.
    private boolean covered(final long venueMs) {
        InstrumentService known = instruments;
        if (known == null) {
            return !DropCopyPairer.tradeDate(null, 0, venueMs).isBefore(earliest);
        }
        for (final Instrument instrument : known.allInstruments()) {
            if (DropCopyPairer.tradeDate(dates, instrument.id(), venueMs).isBefore(earliest)) {
                return false;
            }
        }
        return true;
    }
}
