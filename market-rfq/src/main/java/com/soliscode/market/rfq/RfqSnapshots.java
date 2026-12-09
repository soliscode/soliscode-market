/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqSessionState;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;

/// ADR 066 (T-0614, section 4): the RFQ engine's snapshot is its state, serialised. It holds the counters (RFQ,
/// quote, response reference, the last command number, the run's start), the run's settings, the pool's
/// capacities, the participants and their facts, the sessions online and their participants, the clients' ids
/// with their scopes, the dealers online and reported, the instruments closed, the ended records, the deferred
/// withdrawals, every open RFQ with its processor's state (its terms and kept settings, its quotes, its
/// deadlines, its selection and pending check with its waiting effects, its list membership, its best-execution
/// record, its notional basis), the day's cut held (with its venue command id, ADR 067), and [KeyedRfqTimers]'
/// counter and keys. Every collection is written in a fixed
/// order (by id), so two members write the same bytes; its size is bounded by the capacities, never by the run
/// time (ADR 044).
///
/// The snapshot starts with its version, [#RFQ_SNAPSHOT_VERSION], and the RFQ schema version,
/// [#RFQ_SCHEMA_VERSION]; a snapshot of another is refused (the venue's rule before 1.0.0: never misread).
///
/// Thread safety: the RFQ consumer thread only.
public final class RfqSnapshots {

    /// The snapshot's own version: 2 since ADR 067 (T-0617), with the held day cuts' venue command ids and each
    /// open RFQ's notional basis.
    public static final int RFQ_SNAPSHOT_VERSION = 2;
    /// The RFQ schema version the snapshot was written under: the RFQ codecs' (`market-messages.xml`).
    public static final int RFQ_SCHEMA_VERSION = 21;

    private static final int MAGIC = 0x52465153; // "RFQS"
    private static final int SELECTOR_NONE = 0;
    private static final int SELECTOR_BEST_PRICE = 1;
    private static final int SELECTOR_BEST_PRICE_AND_SIZE = 2;
    private static final int SELECTOR_WEIGHTED = 3;
    /// A strategy given at wiring: the restored engine, made from the same wiring, is given the same.
    private static final int SELECTOR_ENGINE = 4;

    private RfqSnapshots() {
    }

    /// The engine's snapshot.
    ///
    /// @param e the engine
    /// @return the snapshot
    static byte[] write(final RfqEngine e) {
        SnapshotOut out = new SnapshotOut();
        out.putInt(MAGIC);
        out.putInt(RFQ_SNAPSHOT_VERSION);
        out.putInt(RFQ_SCHEMA_VERSION);
        out.putLong(e.lastSeqNo);
        out.putLong(e.nextRfqId);
        out.putLong(e.nextQuoteId);
        out.putLong(e.nextResponseRef);
        out.putLong(e.venueStartTimeMs);
        writeSettings(out, e);
        e.participants.write(out);
        e.clientIds.write(out);
        writeInts(out, e.onlineDealers);
        writeInts(out, e.reportedDealers);
        writeInts(out, e.closedInstruments);
        e.ended.write(out);
        e.withdrawals.write(out);
        out.putInt(e.registry.size());
        e.registry.forEach(p -> writeProcessor(out, p));
        e.dayCut.write(out);
        if (e.timerCommandPublisher instanceof KeyedRfqTimers timers) {
            out.putBoolean(true);
            timers.write(out);
        } else {
            out.putBoolean(false);
        }
        return out.toBytes();
    }

    /// Restores a snapshot into a freshly built engine.
    ///
    /// @param e the engine, which has applied no command
    /// @param state the snapshot
    /// @throws IllegalStateException for another version, a truncated snapshot, or an engine not fresh
    static void read(final RfqEngine e, final byte[] state) {
        SnapshotIn in = new SnapshotIn(state);
        int magic = in.getInt();
        int version = in.getInt();
        int schema = in.getInt();
        if (magic != MAGIC || version != RFQ_SNAPSHOT_VERSION || schema != RFQ_SCHEMA_VERSION) {
            throw new IllegalStateException("RFQ snapshot of snapshot version " + version + " and RFQ schema version "
                + schema + ": this release reads only snapshot version " + RFQ_SNAPSHOT_VERSION + " of schema version "
                + RFQ_SCHEMA_VERSION + "; move the RFQ cluster's directory away to start afresh");
        }
        if (e.lastSeqNo != 0L || e.registry.size() != 0) {
            throw new IllegalStateException("An RFQ snapshot is restored into a fresh engine only");
        }
        e.lastSeqNo = in.getLong();
        e.nextRfqId = in.getLong();
        e.nextQuoteId = in.getLong();
        e.nextResponseRef = in.getLong();
        e.venueStartTimeMs = in.getLong();
        readSettings(in, e);
        e.participants.read(in);
        e.clientIds.read(in);
        readInts(in, e.onlineDealers);
        readInts(in, e.reportedDealers);
        readInts(in, e.closedInstruments);
        e.onlineDealerIdsStale = true;
        e.ended.read(in);
        e.withdrawals.read(in);
        int open = in.getInt();
        for (int i = 0; i < open; i++) {
            RfqProcessor p = Objects.requireNonNull(e.processorPool.claim(), "a free processor");
            p.reset();
            readProcessor(in, p, e.initialSelector);
            e.registry.put(p.rfqId, p);
            if (p.selection.asked()) {
                e.pendingChecks.put(p.selection.checkId(), p);
            }
        }
        e.dayCut.read(in, rfqId -> Objects.requireNonNull(e.registry.get(rfqId), "deferred RFQ " + rfqId));
        if (in.getBoolean()) {
            if (!(e.timerCommandPublisher instanceof KeyedRfqTimers timers)) {
                throw new IllegalStateException("An RFQ cluster's snapshot is restored into an engine on "
                    + "KeyedRfqTimers only");
            }
            timers.read(in);
        }
        if (!in.atEnd()) {
            throw new IllegalStateException("RFQ snapshot: bytes left after its end");
        }
    }

    // --- the run's settings ----------------------------------------------------------------------------

    private static void writeSettings(final SnapshotOut out, final RfqEngine e) {
        out.putInt(e.maxPerRequesterInstrument);
        out.putInt(e.maxLiveRfqs);
        out.putLong(e.windowManager.maxTimerSeconds());
        out.putLong(e.windowManager.minTimerSeconds());
        out.putLong(e.quoteTimerHorizonMs);
        out.putLong(e.selectionTimeoutMonitor.timeoutMs());
        out.putLong(e.negotiationTimeoutMonitor.timeoutMs());
        out.putLong(e.riskAnswerTimeoutMs);
        out.putBoolean(e.allowNegotiation);
        out.putBoolean(e.allowDealerQuoteUpdate);
        out.putInt(e.quantityMatchingPolicy);
        out.putInt(e.executionMode);
        out.putBoolean(e.quoteTypeEnforcer.requiresSpecification());
        out.putInt(e.quoteTypeEnforcer.defaultQuoteType());
        out.putInt(e.quoteTypeEnforcer.requestDefaultQuoteType());
        writeSelector(out, e.quoteSelector);
        out.putString(e.selectionStrategyName);
        out.putBoolean(e.listSettings.rejectWholeList());
        out.putBoolean(e.listSettings.wholeListInvitation());
        out.putInt(e.listSettings.quoteWindowSeconds());
        out.putInt(e.listSettings.selectionTimeoutSeconds());
        out.putLong(e.rememberedRfqs);
        out.putBoolean(e.trackDealerSessions);
        out.putBoolean(e.withdrawOnDealerLimit);
        out.putInt(e.processorPool.size());
        out.putInt(e.processorPool.maxDealerCapacity());
        out.putInt(e.runMaxDealers);
        out.putInt(e.bestExecutionMaxQuotes);
    }

    private static void readSettings(final SnapshotIn in, final RfqEngine e) {
        e.maxPerRequesterInstrument = in.getInt();
        e.maxLiveRfqs = in.getInt();
        e.windowManager.setMaxTimerSeconds(in.getLong());
        e.windowManager.setMinTimerSeconds(in.getLong());
        e.quoteTimerHorizonMs = in.getLong();
        e.selectionTimeoutMonitor.setTimeoutSeconds((int) (in.getLong() / 1000L));
        e.negotiationTimeoutMonitor.setTimeoutSeconds((int) (in.getLong() / 1000L));
        e.riskAnswerTimeoutMs = in.getLong();
        e.allowNegotiation = in.getBoolean();
        e.allowDealerQuoteUpdate = in.getBoolean();
        e.quantityMatchingPolicy = in.getInt();
        e.executionMode = in.getInt();
        boolean require = in.getBoolean();
        int defaultType = in.getInt();
        e.quoteTypeEnforcer.configure(require, defaultType, in.getInt());
        e.quoteSelector = Objects.requireNonNull(readSelector(in, e.initialSelector), "the run's selector");
        String strategyName = in.getString();
        boolean rejectWhole = in.getBoolean();
        boolean wholeInvitation = in.getBoolean();
        int listWindow = in.getInt();
        e.listSettings = new RfqListSettings(rejectWhole, wholeInvitation, listWindow, in.getInt());
        e.rememberedRfqs = in.getLong();
        e.trackDealerSessions = in.getBoolean();
        e.withdrawOnDealerLimit = in.getBoolean();
        int poolSize = in.getInt();
        e.processorPool.ensureCapacity(poolSize, in.getInt());
        e.runMaxDealers = in.getInt();
        if (e.runMaxDealers > 0) {
            int maxDealers = e.runMaxDealers;
            e.processorPool.forEach(p -> p.dealerLimit(maxDealers));
        }
        int maxQuotes = in.getInt();
        if (maxQuotes > 0) {
            e.configureBestExecution(maxQuotes, strategyName);
        } else {
            e.selectionStrategyName = strategyName;
        }
    }

    private static void writeSelector(final SnapshotOut out, final @Nullable QuoteSelector selector) {
        if (selector == null) {
            out.putInt(SELECTOR_NONE);
            return;
        }
        QuoteSelectionStrategy strategy = selector.strategy();
        if (strategy instanceof WeightedStrategy weighted && strategy.getClass() == WeightedStrategy.class) {
            out.putInt(SELECTOR_WEIGHTED);
            out.putDouble(weighted.priceWeight());
            out.putDouble(weighted.sizeWeight());
        } else if (strategy.getClass() == BestPriceAndSizeStrategy.class) {
            out.putInt(SELECTOR_BEST_PRICE_AND_SIZE);
        } else if (strategy.getClass() == BestPriceStrategy.class) {
            out.putInt(SELECTOR_BEST_PRICE);
        } else {
            out.putInt(SELECTOR_ENGINE);
        }
    }

    private static @Nullable QuoteSelector readSelector(final SnapshotIn in, final QuoteSelector engineSelector) {
        return switch (in.getInt()) {
            case SELECTOR_NONE -> null;
            case SELECTOR_BEST_PRICE -> new QuoteSelector(new BestPriceStrategy());
            case SELECTOR_BEST_PRICE_AND_SIZE -> new QuoteSelector(new BestPriceAndSizeStrategy());
            case SELECTOR_WEIGHTED -> {
                double price = in.getDouble();
                yield new QuoteSelector(new WeightedStrategy(price, in.getDouble()));
            }
            case SELECTOR_ENGINE -> engineSelector;
            default -> throw new IllegalStateException("RFQ snapshot: an unknown quote selector");
        };
    }

    private static void writeInts(final SnapshotOut out, final Set<Integer> values) {
        out.putInt(values.size());
        for (final int value : new TreeSet<>(values)) {
            out.putInt(value);
        }
    }

    private static void readInts(final SnapshotIn in, final Set<Integer> values) {
        values.clear();
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            values.add(in.getInt());
        }
    }

    // --- an open RFQ ------------------------------------------------------------------------------------

    private static void writeProcessor(final SnapshotOut out, final RfqProcessor p) {
        out.putLong(p.rfqId);
        out.putInt(p.requesterSessionId);
        out.putInt(p.requesterAccountId);
        out.putInt(p.requesterFirmId);
        out.putInt(p.instrumentId);
        out.putInt(p.side);
        out.putLong(p.requestedQuantity);
        out.putLong(p.windowCloseTimeEpochMs);
        out.putEnum(p.state);
        writeCounter(out, p);
        out.putBoolean(p.quotingOpen);
        out.putLong(p.selectionGeneration);
        out.putBoolean(p.selectionDue);
        out.putBoolean(p.replyWindowDue);
        out.putBoolean(p.sealed);
        out.putBoolean(p.autoBest);
        out.putInt(p.quantityPolicy);
        out.putInt(p.requesterDealerId);
        out.putInt(p.requestedQuoteType);
        out.putInt(p.invitedCount);
        for (int i = 0; i < p.invitedCount; i++) {
            out.putInt(p.invitedDealers[i]);
            out.putBoolean(p.dealerDone[i]);
            out.putBoolean(p.dealerPassed[i]);
            out.putInt(p.invitedFirmIds[i]);
        }
        out.putInt(p.invitedFirmCount);
        out.putLong(p.requestedExpireTimeMs);
        out.putInt(p.requesterParticipantId);
        out.putEnum(p.disclosure);
        out.putEnum(p.feedback);
        out.putBoolean(p.showSize);
        out.putLong(p.minQuoteSize);
        out.putEnum(p.quoteLife);
        out.putEnum(p.notionalBasis.priceBasis());
        out.putLong(p.notionalBasis.multiplier());
        out.putInt(p.refusalReason);
        out.putString(p.refusalText);
        out.putBoolean(p.refusalIsTheLists);
        out.putLong(p.listId);
        out.putInt(p.dealerLimit);
        RfqHeld held = p.held;
        out.putEnum(held.windowType());
        out.putLong(held.windowDurationMs());
        out.putInt(held.windowMinDealers());
        out.putBoolean(held.allowsNegotiation());
        out.putBoolean(held.allowsQuoteUpdate());
        out.putLong(held.selectionTimeoutMs());
        out.putBoolean(held.withdrawOnDealerLimit());
        writeSelector(out, held.selector());
        out.putLong(held.selectionDeadlineMs());
        out.putLong(held.negotiationDeadlineMs());
        p.search.write(out);
        p.selection.write(out);
        p.quoteCollector.write(out);
        p.bestExecution.write(out);
    }

    private static void writeCounter(final SnapshotOut out, final RfqProcessor p) {
        out.putInt(p.counterDealer);
        out.putLong(p.counterQuoteId);
        out.putLong(p.counterPrice);
        out.putLong(p.counterRef);
        out.putInt(p.counterSide);
        out.putLong(p.counterQuantity);
    }

    private static void readProcessor(final SnapshotIn in, final RfqProcessor p, final QuoteSelector engine) {
        p.rfqId = in.getLong();
        p.requesterSessionId = in.getInt();
        p.requesterAccountId = in.getInt();
        p.requesterFirmId = in.getInt();
        p.instrumentId = in.getInt();
        p.side = in.getInt();
        p.requestedQuantity = in.getLong();
        p.windowCloseTimeEpochMs = in.getLong();
        p.state = in.getEnum(RfqSessionState.class);
        p.counterDealer = in.getInt();
        p.counterQuoteId = in.getLong();
        p.counterPrice = in.getLong();
        p.counterRef = in.getLong();
        p.counterSide = in.getInt();
        p.counterQuantity = in.getLong();
        p.quotingOpen = in.getBoolean();
        p.selectionGeneration = in.getLong();
        p.selectionDue = in.getBoolean();
        p.replyWindowDue = in.getBoolean();
        p.sealed = in.getBoolean();
        p.autoBest = in.getBoolean();
        p.quantityPolicy = in.getInt();
        p.requesterDealerId = in.getInt();
        p.requestedQuoteType = in.getInt();
        readInvited(in, p);
        p.requestedExpireTimeMs = in.getLong();
        p.requesterParticipantId = in.getInt();
        p.disclosure = Objects.requireNonNullElse(in.getEnum(RfqDisclosure.class), RfqDisclosure.ANONYMOUS);
        p.feedback = Objects.requireNonNullElse(in.getEnum(RfqDealerFeedback.class),
            RfqDealerFeedback.TRADED_AWAY);
        p.showSize = in.getBoolean();
        p.minQuoteSize = in.getLong();
        p.quoteLife = Objects.requireNonNullElse(in.getEnum(RfqQuoteLife.class), RfqQuoteLife.PAST_CLOSE);
        PriceBasis priceBasis = Objects.requireNonNull(in.getEnum(PriceBasis.class), "the RFQ's price basis");
        p.notionalBasis = new NotionalBasis(priceBasis, in.getLong());
        p.refusalReason = in.getInt();
        p.refusalText = in.getString();
        p.refusalIsTheLists = in.getBoolean();
        p.listId = in.getLong();
        p.dealerLimit = in.getInt();
        RfqWindowType type = in.getEnum(RfqWindowType.class);
        long duration = in.getLong();
        int minDealers = in.getInt();
        boolean negotiation = in.getBoolean();
        boolean update = in.getBoolean();
        long selectionTimeout = in.getLong();
        boolean withdraw = in.getBoolean();
        QuoteSelector selector = readSelector(in, engine);
        long selectionDeadline = in.getLong();
        p.held.restore(type, duration, minDealers, negotiation, update, selectionTimeout, withdraw, selector,
            selectionDeadline, in.getLong());
        p.search.read(in);
        p.selection.read(in);
        p.quoteCollector.read(in);
        p.bestExecution.read(in);
    }

    private static void readInvited(final SnapshotIn in, final RfqProcessor p) {
        int invited = in.getInt();
        if (invited > p.invitedDealers.length) {
            throw new IllegalStateException("RFQ snapshot: RFQ " + p.rfqId + " invited " + invited
                + " dealers, the processor has " + p.invitedDealers.length + " slots");
        }
        p.invitedCount = invited;
        for (int i = 0; i < invited; i++) {
            p.invitedDealers[i] = in.getInt();
            p.dealerDone[i] = in.getBoolean();
            p.dealerPassed[i] = in.getBoolean();
            p.invitedFirmIds[i] = in.getInt();
        }
        p.invitedFirmCount = in.getInt();
    }

    // --- the digest ---------------------------------------------------------------------------------------

    /// SHA-256 of a canonical state.
    ///
    /// @param canonical the canonical state
    /// @return the digest
    static byte[] digest(final String canonical) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /// The engine's state as text: every field the snapshot holds.
    ///
    /// @param e the engine
    /// @return the canonical state
    static String canonicalState(final RfqEngine e) {
        StringBuilder out = new StringBuilder(4096);
        out.append("seq=").append(e.lastSeqNo).append(" ids=").append(e.nextRfqId).append('/').append(e.nextQuoteId)
            .append('/').append(e.nextResponseRef).append(" start=").append(e.venueStartTimeMs);
        out.append("\nsettings ").append(e.maxPerRequesterInstrument).append('/').append(e.maxLiveRfqs).append('/')
            .append(e.windowManager.maxTimerSeconds()).append('/').append(e.windowManager.minTimerSeconds())
            .append('/').append(e.quoteTimerHorizonMs).append('/').append(e.selectionTimeoutMonitor.timeoutMs())
            .append('/').append(e.negotiationTimeoutMonitor.timeoutMs()).append('/').append(e.riskAnswerTimeoutMs)
            .append('/').append(e.allowNegotiation).append('/').append(e.allowDealerQuoteUpdate).append('/')
            .append(e.quantityMatchingPolicy).append('/').append(e.executionMode).append(" quoteType=")
            .append(e.quoteTypeEnforcer.requiresSpecification()).append('/')
            .append(e.quoteTypeEnforcer.defaultQuoteType()).append('/')
            .append(e.quoteTypeEnforcer.requestDefaultQuoteType()).append(" selector=")
            .append(selectorName(e.quoteSelector)).append('/').append(e.selectionStrategyName)
            .append(' ').append(e.listSettings).append(" remembered=").append(e.rememberedRfqs).append(" track=")
            .append(e.trackDealerSessions).append(" withdrawOnLimit=").append(e.withdrawOnDealerLimit)
            .append(" pool=").append(e.processorPool.size()).append('/').append(e.processorPool.maxDealerCapacity())
            .append('/').append(e.runMaxDealers).append('/').append(e.bestExecutionMaxQuotes);
        out.append('\n').append(e.participants).append('\n').append(e.clientIds).append("\nonline=")
            .append(new TreeSet<>(e.onlineDealers)).append(" reported=").append(new TreeSet<>(e.reportedDealers))
            .append(" closed=").append(new TreeSet<>(e.closedInstruments)).append("\nended=").append(e.ended)
            .append(" withdrawing=").append(e.withdrawals).append("\nchecks=")
            .append(new TreeSet<>(e.pendingChecks.keySet())).append(" cut=").append(e.dayCut).append('\n')
            .append(e.timerCommandPublisher instanceof KeyedRfqTimers timers ? timers.toString() : "timers=-");
        e.registry.forEach(p -> canonical(p, out));
        return out.toString();
    }

    private static String selectorName(final @Nullable QuoteSelector selector) {
        SnapshotOut out = new SnapshotOut();
        writeSelector(out, selector);
        return Arrays.toString(out.toBytes());
    }

    private static void canonical(final RfqProcessor p, final StringBuilder out) {
        out.append("\nrfq ").append(p.rfqId).append(' ').append(p.state).append(" instrument=").append(p.instrumentId)
            .append(" requester=").append(p.requesterSessionId).append('/').append(p.requesterAccountId).append('/')
            .append(p.requesterFirmId).append('/').append(p.requesterParticipantId).append('/')
            .append(p.requesterDealerId).append(" side=").append(p.side).append(" qty=").append(p.requestedQuantity)
            .append(" list=").append(p.listId).append(" type=").append(p.requestedQuoteType).append(" disclosure=")
            .append(p.disclosure).append('/').append(p.feedback).append('/').append(p.quoteLife).append(" size=")
            .append(p.showSize).append('/').append(p.minQuoteSize).append(" basis=").append(p.notionalBasis)
            .append(" close=").append(p.windowCloseTimeEpochMs)
            .append('/').append(p.requestedExpireTimeMs).append(" open=").append(p.quotingOpen).append(" generation=")
            .append(p.selectionGeneration).append('/').append(p.selectionDue).append('/').append(p.replyWindowDue)
            .append(" counter=").append(p.counterDealer).append('/').append(p.counterQuoteId).append('/')
            .append(p.counterPrice).append('/').append(p.counterRef).append('/').append(p.counterSide).append('/')
            .append(p.counterQuantity).append(" mode=").append(p.sealed).append('/').append(p.autoBest).append('/')
            .append(p.quantityPolicy).append(" refusal=").append(p.refusalReason).append('/').append(p.refusalText)
            .append('/').append(p.refusalIsTheLists).append(" dealerLimit=").append(p.dealerLimit)
            .append(" invited=");
        for (int i = 0; i < p.invitedCount; i++) {
            out.append(p.invitedDealers[i]).append(p.dealerDone[i] ? "d" : "").append(p.dealerPassed[i] ? "p" : "")
                .append(':').append(p.invitedFirmIds[i]).append(',');
        }
        out.append('/').append(p.invitedFirmCount).append("\n  held ").append(p.held).append(" selector=")
            .append(selectorName(p.held.selector())).append("\n  ").append(p.search)
            .append("\n  selection ").append(p.selection).append("\n  ").append(p.quoteCollector)
            .append("\n  best execution ").append(HexFormat.of().formatHex(digest(bestExecution(p.bestExecution))));
    }

    private static String bestExecution(final BestExecutionLog log) {
        SnapshotOut out = new SnapshotOut();
        log.write(out);
        return Arrays.toString(out.toBytes());
    }
}
