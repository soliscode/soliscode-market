package com.soliscode.market.rfq;

import java.util.function.IntPredicate;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.RfqEvent;

/// Publishes `RfqEvent` messages to a shared outbound queue drained by the session layer's RFQ
/// response poller, which sends the FIX message each stands for (T-0302, api-contracts "RFQ over
/// FIX 4.4"). Every FIX code the events carry is a FIX 4.4 value (ADR 047).
///
/// In Topology B/C, checks `isHeld()` before each write to prevent
/// stale primary from producing events.
///
/// Thread safety: called from the RFQ consumer thread only (producer side).
/// The poller thread is the single consumer.
public class RfqEventPublisher {

    /// FIX QuoteStatus (297) values the engine reports.
    static final int QS_ACCEPTED = 0;
    static final int QS_CANCELED_FOR_SYMBOL = 1;
    static final int QS_CANCELED_ALL = 4;
    static final int QS_REJECTED = 5;
    static final int QS_REMOVED_FROM_MARKET = 6;
    static final int QS_EXPIRED = 7;
    static final int QS_QUOTE_NOT_FOUND = 9;
    /// T-0363: an invitation the dealer passed on.
    static final int QS_PASS = 11;
    /// FIX QuoteRespType (694) values sent to dealers.
    static final int RESP_COUNTER = 2;
    static final int RESP_EXPIRED = 3;
    static final int RESP_COVER = 4;
    static final int RESP_DONE_AWAY = 5;
    static final int RESP_PASS = 6;
    /// FIX QuoteRequestRejectReason (658) values.
    static final int REJECT_EXCHANGE_CLOSED = 2;
    static final int REJECT_EXCEEDS_LIMIT = 3;
    static final int REJECT_NO_MARKET = 8;
    static final int REJECT_OTHER = 99;

    private static final Logger log = LoggerFactory.getLogger(RfqEventPublisher.class);

    private final MpscArrayQueue<RfqEvent> outboundQueue;
    private final LeaseManager leaseManager;
    /// T-0305: whether a target is a dealer the engine knows is away.
    private IntPredicate awayDealer = target -> false;

    /// Creates a publisher writing to the given outbound queue.
    ///
    /// @param outboundQueueArg MPSC queue drained by the response poller
    /// @param leaseManagerArg lease manager for primary/standby gating
    public RfqEventPublisher(
            final MpscArrayQueue<RfqEvent> outboundQueueArg,
            final LeaseManager leaseManagerArg) {
        this.outboundQueue = outboundQueueArg;
        this.leaseManager = leaseManagerArg;
    }

    /// The requester's QuoteRequest is taken: QuoteStatusReport, QuoteStatus 0, with when quoting
    /// closes.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock)
    public void publishRequestAccepted(final int requester, final long rfqId, final int instrumentId,
            final long expireTimeMs) {
        publish(new Event(RfqEvent.REQUEST_ACCEPTED, requester, QS_ACCEPTED, rfqId, 0, instrumentId, 0, 0, 0,
                0, 0, 0, expireTimeMs, -1, "", 0L));
    }

    /// The requester's QuoteRequest is refused: QuoteRequestReject.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ the request would have opened
    /// @param instrumentId the instrument, or 0
    /// @param reason the QuoteRequestRejectReason (658)
    /// @param text the reason in words
    public void publishRequestRejected(final int requester, final long rfqId, final int instrumentId,
            final int reason, final String text) {
        publish(new Event(RfqEvent.REQUEST_REJECTED, requester, reason, rfqId, 0, instrumentId, 0, 0, 0,
                0, 0, 0, 0, -1, text, 0L));
    }

    /// The invitation to a dealer: QuoteRequest, with the QuoteType the requester asked for
    /// (T-0342).
    ///
    /// @param dealer the dealer
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param side the requester's side (0 buy, 1 sell, 2 two-way)
    /// @param quantity the requested quantity
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock)
    /// @param quoteType what the requester asked for: 1 tradeable quotes, 0 indicative ones as well
    public void publishInvitation(final int dealer, final long rfqId, final int instrumentId, final int side,
            final long quantity, final long expireTimeMs, final int quoteType) {
        publish(new Event(RfqEvent.INVITATION, dealer, 0, rfqId, 0, instrumentId, side, 0, quantity,
                0, 0, 0, expireTimeMs, quoteType, "", 0L));
    }

    /// The status of a quote, or of a message about one: QuoteStatusReport with QuoteID.
    ///
    /// @param targetSessionId the dealer or the requester
    /// @param rfqId the RFQ
    /// @param quoteId the quote, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param text the reason, or `null`
    public void publishQuoteStatusUpdate(final int targetSessionId, final long rfqId,
            final long quoteId, final int quoteStatus, final @Nullable String text) {
        publish(new Event(RfqEvent.QUOTE_STATUS, targetSessionId, quoteStatus, rfqId, quoteId, 0, 0, 0, 0,
                0, 0, 0, 0, -1, text != null ? text : "", 0L));
    }

    /// A refusal of a message about an RFQ: QuoteStatusReport, QuoteStatus 5, with the reason.
    ///
    /// @param targetSessionId the session whose message was refused
    /// @param rfqId the RFQ
    /// @param text the reason
    public void publishQuoteReject(final int targetSessionId, final long rfqId, final String text) {
        publishQuoteStatusUpdate(targetSessionId, rfqId, 0, QS_REJECTED, text);
    }

    /// A dealer's quote shown to the requester: Quote.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteId the venue's quote id
    /// @param instrumentId the instrument
    /// @param bid the bid, or 0
    /// @param offer the offer, or 0
    /// @param size the quoted size, at both sides
    /// @param quoteType the QuoteType (0 indicative, 1 tradeable)
    /// @param validUntilMs the quote's own expiry, or 0
    public void publishQuotePresented(final int requester, final long rfqId, final long quoteId,
            final int instrumentId, final long bid, final long offer, final long size, final int quoteType,
            final long validUntilMs) {
        publish(new Event(RfqEvent.QUOTE_PRESENTED, requester, 0, rfqId, quoteId, instrumentId, 0, bid, size,
                offer, bid > 0 ? size : 0, offer > 0 ? size : 0, validUntilMs, quoteType, "", 0L));
    }

    /// A fill: ExecutionReport.
    ///
    /// @param targetSessionId the requester or the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote traded
    /// @param instrumentId the instrument
    /// @param side the target's side (0 buy, 1 sell)
    /// @param price the price
    /// @param quantity the quantity
    public void publishTradeExecuted(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final long price, final long quantity) {
        publishTradeExecuted(targetSessionId, rfqId, quoteId, instrumentId, side, price, quantity, 0L);
    }

    /// A fill: ExecutionReport. T-0303: `responseRef` names the requester's acceptance it answers.
    ///
    /// @param targetSessionId the requester or the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote traded
    /// @param instrumentId the instrument
    /// @param side the target's side (0 buy, 1 sell)
    /// @param price the price
    /// @param quantity the quantity
    /// @param responseRef the session layer's reference of the acceptance, or 0 (the dealer's fill,
    ///     or AUTO_BEST)
    public void publishTradeExecuted(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final long price, final long quantity, final long responseRef) {
        publish(new Event(RfqEvent.TRADE_EXECUTED, targetSessionId, 0, rfqId, quoteId, instrumentId, side, price,
                quantity, 0, 0, 0, 0, -1, "", responseRef));
    }

    /// The RFQ ended without a trade, told to the requester: QuoteStatusReport without QuoteID.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteStatus 7 (Expired), 4 (Canceled All: the requester passed) or 6 (Removed from
    ///     Market: the venue ended it)
    /// @param text the reason
    public void publishRfqEnded(final int requester, final long rfqId, final int quoteStatus, final String text) {
        publish(new Event(RfqEvent.RFQ_ENDED, requester, quoteStatus, rfqId, 0, 0, 0, 0, 0,
                0, 0, 0, 0, -1, text, 0L));
    }

    /// T-0351: the RFQ ended, told to an invited dealer that has no quote on it: QuoteStatusReport
    /// with the venue's RFQ id as QuoteReqID and as QuoteID. FIX 4.4's QuoteResponse names no RFQ,
    /// only a quote, so it goes only to dealers with a quote.
    ///
    /// @param dealer the dealer
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param quoteStatus 7 (Expired), 4 (Canceled All: the requester passed) or 6 (Removed from
    ///     Market: it traded, or the venue ended it)
    /// @param text the reason
    public void publishDealerRfqEnded(final int dealer, final long rfqId, final int instrumentId,
            final int quoteStatus, final String text) {
        publish(new Event(RfqEvent.RFQ_ENDED, dealer, quoteStatus, rfqId, 0, instrumentId, 0, 0, 0,
                0, 0, 0, 0, -1, text, 0L));
    }

    /// A quote's own validity passed: QuoteStatusReport with QuoteID, QuoteStatus 7.
    ///
    /// @param targetSessionId the dealer or the requester
    /// @param rfqId the RFQ
    /// @param quoteId the quote
    public void publishQuoteExpired(final int targetSessionId, final long rfqId, final long quoteId) {
        publish(new Event(RfqEvent.QUOTE_EXPIRED, targetSessionId, QS_EXPIRED, rfqId, quoteId, 0, 0, 0, 0,
                0, 0, 0, 0, -1, "", 0L));
    }

    /// The outcome, or a counter, told to a dealer: QuoteResponse.
    ///
    /// @param dealer the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the dealer's quote, or 0 when it had none
    /// @param instrumentId the instrument
    /// @param quoteRespType the QuoteRespType (2 counter, 3 expired, 4 cover, 5 done away, 6 pass)
    /// @param bid the counter's bid, or a price the feedback level gives; 0 when none
    /// @param offer the counter's offer; 0 when none
    /// @param text the reason, or empty
    public void publishDealerNotice(final int dealer, final long rfqId, final long quoteId, final int instrumentId,
            final int quoteRespType, final long bid, final long offer, final String text) {
        publish(new Event(RfqEvent.DEALER_NOTICE, dealer, quoteRespType, rfqId, quoteId, instrumentId, 0, bid, 0,
                offer, 0, 0, 0, -1, text, 0L));
    }

    /// T-0303: a live quote reported to a QuoteStatusRequest: QuoteStatusReport echoing the
    /// request's QuoteStatusReqID. With `quoteId` 0 and QuoteStatus 9 it says there is none.
    ///
    /// @param targetSessionId the session that asked (as requester or dealer)
    /// @param rfqId the RFQ, or 0
    /// @param quoteId the quote, or 0
    /// @param instrumentId the instrument, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param size the quote's size, or 0
    /// @param requestRef the session layer's reference of the request
    public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int quoteStatus, final long bid, final long offer, final long size,
            final long requestRef) {
        publishStatusReport(targetSessionId, rfqId, quoteId, instrumentId, quoteStatus, bid, offer, size, 0L, "",
                requestRef);
    }

    /// T-0363: an answer to a QuoteStatusRequest about an open RFQ (`quoteId` 0) or about what a
    /// disconnect ended, with when quoting closes and the reason.
    ///
    /// @param targetSessionId the session that asked (as requester or dealer)
    /// @param rfqId the RFQ, or 0
    /// @param quoteId the quote, or 0 for a report about the whole RFQ
    /// @param instrumentId the instrument, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param size the quote's size, or 0
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock), or 0
    /// @param text the reason, or empty
    /// @param requestRef the session layer's reference of the request
    public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int quoteStatus, final long bid, final long offer, final long size,
            final long expireTimeMs, final String text, final long requestRef) {
        publish(new Event(RfqEvent.STATUS_REPORT, targetSessionId, quoteStatus, rfqId, quoteId, instrumentId, 0,
                bid, size, offer, bid > 0 ? size : 0, offer > 0 ? size : 0, expireTimeMs, -1, text, requestRef));
    }

    /// T-0303: the requester's acceptance of a quote is refused: ExecutionReport, ExecType 8.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteId the quote it named, or 0
    /// @param instrumentId the instrument
    /// @param side the requester's side (0 buy, 1 sell, 2 two-way)
    /// @param text the reason
    /// @param responseRef the session layer's reference of the acceptance refused, or 0
    public void publishResponseRejected(final int requester, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final String text, final long responseRef) {
        publish(new Event(RfqEvent.RESPONSE_REJECTED, requester, 0, rfqId, quoteId, instrumentId, side, 0, 0,
                0, 0, 0, 0, -1, text, responseRef));
    }

    /// T-0303 (Feature 011 Rule DC-3): the quotes of a dealer that disconnected are withdrawn; the
    /// session layer may let it log on again.
    ///
    /// @param dealer the dealer
    public void publishWithdrawalsDone(final int dealer) {
        publish(new Event(RfqEvent.WITHDRAWALS_DONE, dealer, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, "", 0L));
    }

    /// T-0305 (api-contracts "RFQ over FIX 4.4", 10): which targets are dealers that are away. No RFQ
    /// message but an ExecutionReport is published to one, so none can wait for its next session.
    ///
    /// @param awayDealerArg whether a target is a dealer that is away
    public void setAwayDealer(final IntPredicate awayDealerArg) {
        this.awayDealer = awayDealerArg;
    }

    private void publish(final RfqEvent event) {
        if (!leaseManager.isHeld()) {
            return; // standby -- suppress output
        }
        int type = event.eventType();
        if (type != RfqEvent.TRADE_EXECUTED && type != RfqEvent.RESPONSE_REJECTED
                && type != RfqEvent.WITHDRAWALS_DONE && awayDealer.test(event.targetSessionId())) {
            return;
        }
        if (!outboundQueue.offer(event)) {
            // T-0303: a lost report of a dealer's withdrawals keeps its logon gate shut until it
            // times out.
            if (event.eventType() == RfqEvent.WITHDRAWALS_DONE) {
                log.error("RFQ withdrawals report dropped (queue full) for dealer {}", event.targetSessionId());
            } else {
                log.warn("RFQ event dropped (queue full) for sessionId={} rfqId={}",
                         event.targetSessionId(), event.rfqId());
            }
        }
    }

    /// One event, as published.
    ///
    /// @param eventType the event type
    /// @param targetSessionId the target
    /// @param status the FIX code
    /// @param rfqId the RFQ
    /// @param quoteId the quote, or 0
    /// @param instrumentId the instrument, or 0
    /// @param side the side
    /// @param price the bid or single price
    /// @param quantity the quantity
    /// @param offerPrice the offer
    /// @param bidSize the size at the bid
    /// @param offerSize the size at the offer
    /// @param expireTimeMs the expiry
    /// @param quoteType the QuoteType, or -1
    /// @param text the text
    /// @param requestRef the reference of the request answered, or 0
    record Event(
            int eventType,
            int targetSessionId,
            int status,
            long rfqId,
            long quoteId,
            int instrumentId,
            int side,
            long price,
            long quantity,
            long offerPrice,
            long bidSize,
            long offerSize,
            long expireTimeMs,
            int quoteType,
            String text,
            long requestRef) implements RfqEvent {
    }
}
