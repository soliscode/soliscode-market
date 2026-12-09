/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.matching.InMemoryLeaseManager;
import com.soliscode.market.rfq.KeyedRfqTimers;
import com.soliscode.market.rfq.QuoteTypeEnforcer;
import com.soliscode.market.rfq.RfqCommandConsumer;
import com.soliscode.market.rfq.RfqEngine;
import com.soliscode.market.rfq.RfqEventPublisher;
import com.soliscode.market.rfq.RfqLeaseHolder;
import com.soliscode.market.rfq.RfqProcessorPool;
import com.soliscode.market.rfq.RfqTradeReporter;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;

/// T-0614 (ADR 066): what the RFQ service's tests share: an engine built as market-app's
/// `RfqClusterConfiguration.engineFactory` builds it, the RFQ commands of a requester and a dealer, and the
/// RFQ events read back from a service's output records.
final class RfqClusterFixtures {

    /// The instrument every test's RFQ is for.
    static final int INSTRUMENT = 100;
    static final int FIRM_DEALER = 10;
    static final int FIRM_REQUESTER = 30;
    static final long QTY = 100L;
    static final long OFFER = 100_000L;
    static final int CAPACITY = 8;
    static final int DEALERS = 8;
    /// The longest timer the engine arms, seconds: market-app's default.
    static final long MAX_TIMER_SECONDS = 120L;

    private RfqClusterFixtures() {
    }

    /// The engine a member's service runs, as market-app builds it; each engine's timers are handed to `timers`.
    ///
    /// @param timers receives the timers of each engine built
    /// @return the factory
    static RfqClusteredService.EngineFactory engineFactory(final Consumer<KeyedRfqTimers> timers) {
        return (journal, keyed) -> {
            timers.accept(keyed);
            QuoteTypeEnforcer quoteTypes = new QuoteTypeEnforcer(false, 1, 1);
            InMemoryLeaseManager held = new InMemoryLeaseManager();
            RfqEngine engine = new RfqEngine(new RfqProcessorPool(CAPACITY, DEALERS, quoteTypes),
                    new RfqCommandConsumer((handler, limit) -> 0), new RfqEventPublisher(journal, held),
                    new BestPriceStrategy(), RfqTradeReporter.none(), new RfqLeaseHolder(held), keyed, quoteTypes,
                    CAPACITY, true, false, 0, 0, 0, 0, MAX_TIMER_SECONDS);
            engine.setClustered(true);
            return engine;
        };
    }

    /// A session of a gateway: `(producer << 16) | local` (ADR 057).
    ///
    /// @param producer the gateway
    /// @param local its session
    /// @return the session number
    static int session(final int producer, final int local) {
        return (producer << 16) | local;
    }

    /// The terms of the test's instrument: every dealer logged on is asked, quoting is open for `windowMs`.
    ///
    /// @param sealed whether quotes are shown only when quoting closes
    /// @param windowMs the window
    /// @return the terms
    static RfqInstrumentTerms terms(final boolean sealed, final long windowMs) {
        return new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.TRADED_AWAY, true, 0L,
                RfqQuoteLife.PAST_CLOSE, DEALERS, 1, 1, false, sealed, RfqWindowType.TIMER, windowMs, 1,
                RfqInstrumentTerms.EVERY_DEALER, List.of());
    }

    static Cmd logon(final int session, final String compId, final boolean deals, final int firm) {
        Cmd c = new Cmd(RfqCommandType.SESSION_UP);
        c.sessionId = session;
        c.compId = compId;
        c.firmDeals = deals;
        c.firmId = firm;
        return c;
    }

    /// A one-way buy request for the test's instrument.
    static Cmd request(final int session, final boolean sealed, final long windowMs) {
        Cmd c = new Cmd(RfqCommandType.QUOTE_REQUEST);
        c.sessionId = session;
        c.instrumentId = INSTRUMENT;
        c.quantity = QTY;
        c.firmId = FIRM_REQUESTER;
        c.terms = terms(sealed, windowMs);
        return c;
    }

    /// ADR 067 (T-0617): a request whose terms carry the instrument's notional basis.
    static Cmd request(final int session, final boolean sealed, final long windowMs, final NotionalBasis basis) {
        Cmd c = request(session, sealed, windowMs);
        RfqInstrumentTerms t = terms(sealed, windowMs);
        c.terms = new RfqInstrumentTerms(t.disclosure(), t.dealerFeedback(), t.showsSize(), t.minQuoteSize(),
                t.quoteLife(), t.maxDealers(), t.minDealers(), t.anonymousMinDealers(), t.singleDealerWindow(),
                t.sealedPresentation(), t.windowType(), t.windowDurationMs(), t.windowMinDealers(),
                t.dealerListKind(), t.dealerCompIds(), basis);
        return c;
    }

    /// ADR 067 (T-0617, section 6): the end of a business date, its venue command id in `rfqId`.
    static Cmd cut(final long date, final long venueCommandId) {
        Cmd c = new Cmd(RfqCommandType.EOD_CUT);
        c.quantity = date;
        c.rfqId = venueCommandId;
        return c;
    }

    static Cmd quote(final long rfqId, final int session, final long offer) {
        Cmd c = new Cmd(RfqCommandType.QUOTE);
        c.sessionId = session;
        c.rfqId = rfqId;
        c.bidPrice = offer - 1_000L;
        c.askPrice = offer;
        c.quantity = QTY;
        c.quoteType = 1;
        return c;
    }

    /// A quote valid until a time: its expiry is a timer of its own.
    static Cmd quote(final long rfqId, final int session, final long offer, final long validUntilMs) {
        Cmd c = quote(rfqId, session, offer);
        c.expireTimeMs = validUntilMs;
        return c;
    }

    /// The venue's notice that the test's instrument stopped trading.
    static Cmd halted() {
        Cmd c = new Cmd(RfqCommandType.INSTRUMENT_CLOSED);
        c.instrumentId = INSTRUMENT;
        c.side = 1;
        return c;
    }

    static Cmd hit(final long rfqId, final int session, final long quoteId) {
        Cmd c = new Cmd(RfqCommandType.QUOTE_RESPONSE);
        c.sessionId = session;
        c.rfqId = rfqId;
        c.quoteId = quoteId;
        c.side = RfqCommand.RESPONSE_HIT;
        return c;
    }

    static Cmd pass(final long checkId) {
        Cmd c = new Cmd(RfqCommandType.RISK_ANSWER);
        c.checkId = checkId;
        c.riskVerdict = RfqCommand.RISK_PASS;
        return c;
    }

    /// A command of a kind only the service makes, as a client could send it.
    /// T-0614 (ADR 066): a gateway's start command: its run's settings with a restart mode, and the venue clock's
    /// mapping (`venueAtAnchorMs` at real `anchorRealMs`, at `rate`; an anchor of 0 sends none).
    ///
    /// @param producer the gateway
    /// @param restartMode [RfqRunSettings#RESTART_END] or [RfqRunSettings#RESTART_REBUILD]
    /// @param venueAtAnchorMs the venue time at the anchor
    /// @param anchorRealMs the anchor's real time, 0 for no mapping
    /// @param rate the clock's rate
    /// @return the command
    static Cmd start(final int producer, final int restartMode, final long venueAtAnchorMs, final long anchorRealMs,
            final double rate) {
        Cmd c = new Cmd(RfqCommandType.VENUE_RESTARTED);
        c.sessionId = producer << 16;
        c.runSettings = new RfqRunSettings(restartMode, 16, 8, 0, 16, 120L, 0L, 120_000L, 0, 0, 2_000L, true, true,
                0, 0, false, 1, 1, RfqRunSettings.SELECTION_BEST_PRICE, 0d, 0d, false, false, 0, -1, Long.MAX_VALUE,
                false, RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE);
        c.bidPrice = venueAtAnchorMs;
        c.askPrice = anchorRealMs;
        c.quantity = Double.doubleToRawLongBits(rate);
        return c;
    }

    static Cmd sessionsCleared(final int producer) {
        Cmd c = new Cmd(RfqCommandType.SESSIONS_CLEARED);
        c.sessionId = producer;
        return c;
    }

    /// An RFQ event of the output, with its record's identity.
    ///
    /// @param record the record's number
    /// @param command the command number of its entry
    /// @param incarnation the log incarnation
    /// @param shard the shard
    /// @param count its place in its entry's records
    /// @param event the event
    record Rec(long record, long command, long incarnation, int shard, int count, RfqEvent event) {

        int type() {
            return event.eventType();
        }
    }

    /// The RFQ events of a service's output records after `after`, which its ring still holds.
    ///
    /// @param service the service
    /// @param after the last record not wanted
    /// @return the events, with their identity
    static List<Rec> events(final ShardService service, final long after) {
        List<Rec> events = new ArrayList<>();
        UnsafeBuffer record = new UnsafeBuffer(new byte[RfqProtocol.MAX_RECORD_LENGTH]);
        for (long number = after + 1; number <= service.eventNumber(); number++) {
            int length = service.outputRecord(number, record);
            Rec rec = rec(record, 0, length);
            if (rec != null) {
                events.add(rec);
            }
        }
        return events;
    }

    /// An RFQ event record, or `null` for another kind.
    ///
    /// @param buffer the record
    /// @param offset where it starts
    /// @param length its length
    /// @return the event
    static @Nullable Rec rec(final DirectBuffer buffer, final int offset, final int length) {
        int kind = ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET));
        if (kind != ClusterProtocol.OUT_EVENT) {
            return null;
        }
        RfqEvent event = new RfqEventReader().read(buffer, offset + ClusterProtocol.OUT_BODY_OFFSET,
                length - ClusterProtocol.OUT_BODY_OFFSET);
        return new Rec(buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET),
                buffer.getLong(offset + ClusterProtocol.OUT_COMMAND_OFFSET),
                buffer.getLong(offset + ClusterProtocol.OUT_INCARNATION_OFFSET),
                buffer.getInt(offset + ClusterProtocol.OUT_SHARD_OFFSET),
                buffer.getInt(offset + ClusterProtocol.OUT_COUNT_OFFSET), event);
    }

    /// A mutable RFQ command: the fields the tests set, the rest at the interface's defaults.
    static final class Cmd implements RfqCommand {
        int commandType;
        int sessionId;
        int side;
        int quoteType = 0xFF;
        long rfqId;
        long quoteId;
        int instrumentId;
        long bidPrice;
        long askPrice;
        long quantity;
        long expireTimeMs;
        int firmId;
        String compId = "";
        boolean firmDeals;
        @Nullable RfqInstrumentTerms terms;
        long checkId;
        int riskVerdict;
        @Nullable RfqRunSettings runSettings;

        Cmd(final RfqCommandType type) {
            this.commandType = type.wireValue();
        }

        @Override
        public @Nullable RfqRunSettings runSettings() {
            return runSettings;
        }

        @Override
        public int commandType() {
            return commandType;
        }

        @Override
        public int sessionId() {
            return sessionId;
        }

        @Override
        public int side() {
            return side;
        }

        @Override
        public int timerType() {
            return 0;
        }

        @Override
        public int quoteType() {
            return quoteType;
        }

        @Override
        public long rfqId() {
            return rfqId;
        }

        @Override
        public long quoteId() {
            return quoteId;
        }

        @Override
        public int instrumentId() {
            return instrumentId;
        }

        @Override
        public long bidPrice() {
            return bidPrice;
        }

        @Override
        public long askPrice() {
            return askPrice;
        }

        @Override
        public long bidQuantity() {
            return 0L;
        }

        @Override
        public long askQuantity() {
            return 0L;
        }

        @Override
        public long quantity() {
            return quantity;
        }

        @Override
        public long expireTimeMs() {
            return expireTimeMs;
        }

        @Override
        public int firmId() {
            return firmId;
        }

        @Override
        public CharSequence compId() {
            return compId;
        }

        @Override
        public boolean firmDeals() {
            return firmDeals;
        }

        @Override
        public @Nullable RfqInstrumentTerms instrumentTerms() {
            return terms;
        }

        @Override
        public long checkId() {
            return checkId;
        }

        @Override
        public int riskVerdict() {
            return riskVerdict;
        }
    }
}
