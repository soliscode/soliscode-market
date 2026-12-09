/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// An event from the RFQ engine to the session layer, which sends the FIX message it stands for to
/// [#targetSessionId] (T-0302, api-contracts "RFQ over FIX 4.4", ADR 047).
///
/// [#eventType] is one of the constants below. [#price] is the quote's bid, or the single price of
/// the event (the trade's price, a counter's bid); [#offerPrice] the quote's offer or a counter's
/// offer.
public interface RfqEvent {

    /// The invitation to a dealer: QuoteRequest (35=R).
    int INVITATION = 1;
    /// The status of a quote or of a message about one: QuoteStatusReport (35=AI) with QuoteID.
    int QUOTE_STATUS = 2;
    /// A dealer's quote shown to the requester: Quote (35=S).
    int QUOTE_PRESENTED = 3;
    /// A fill: ExecutionReport (35=8).
    int TRADE_EXECUTED = 4;
    /// The RFQ ended, told to the requester: QuoteStatusReport without QuoteID.
    int RFQ_ENDED = 5;
    /// A quote's validity passed: QuoteStatusReport with QuoteID, QuoteStatus 7.
    int QUOTE_EXPIRED = 6;
    /// The outcome, or a counter, told to a dealer: QuoteResponse (35=AJ), QuoteRespType in
    /// [#status].
    int DEALER_NOTICE = 7;
    /// The requester's QuoteRequest refused: QuoteRequestReject (35=AG), the reason in [#status].
    int REQUEST_REJECTED = 8;
    /// The requester's QuoteRequest taken: QuoteStatusReport without QuoteID, QuoteStatus 0.
    int REQUEST_ACCEPTED = 9;
    /// T-0303: the answer to a QuoteStatusRequest: QuoteStatusReport echoing its QuoteStatusReqID
    /// ([#requestRef] names it), one per live quote, or QuoteStatus 9 when there is none.
    int STATUS_REPORT = 10;
    /// T-0303: a dealer's quotes are withdrawn after its disconnect; no FIX message, it opens the
    /// dealer's logon gate (Feature 011 Rule DC-3).
    int WITHDRAWALS_DONE = 11;
    /// T-0303: the requester's acceptance refused (the quote is not live, not tradeable, not yet
    /// shown, or the venue executes itself): ExecutionReport (35=8) 150=8, OrdType D, the reason in
    /// [#text] (api-contracts "RFQ over FIX 4.4", Refusals).
    int RESPONSE_REJECTED = 12;
    /// ADR 048 (T-0306): no FIX message, never sent: a record, in the RFQ event journal only, of an RFQ
    /// or a quote a participant's disconnect or the venue's restart ended (T-0363), so that the
    /// engine still reports it to a QuoteStatusRequest after a restart. [#participantId] is the
    /// participant's, [#side] 1 when it was the RFQ's dealer, [#quoteId] the quote withdrawn or 0,
    /// [#price], [#offerPrice] and [#quantity] the quote's, [#text] the reason.
    int ENDED_RECORD = 13;

    /// T-0307 (ADR 049): no FIX message, never sent: the end of a business date in the RFQ event
    /// journal, written for the end-of-day run's [RfqCommandType#EOD_CUT]. [#price] is the date as
    /// `yyyymmdd`. Settlement dates an RFQ trade by the first of these after it. ADR 067 (T-0617, section 6):
    /// [#tradeId] is the cut's venue command id ([VenueCommandIds], [RfqCommand#rfqId] of the cut), 0 for none,
    /// whether the marker is written at once or once a held cut is released.
    int EOD_CUT = 14;

    /// T-0309 (RQ-9): no FIX message, never sent: an RFQ's best-execution record, journaled once when the
    /// RFQ ends ([#bestExecution]). [#rfqId], [#instrumentId] and [#transactTimeMs] (the end) are the
    /// record's; the target and the participant id are 0, so that no poller routes it.
    int BEST_EXECUTION = 15;

    /// ADR 065 (T-0310): no FIX message, never sent: the first time the engine numbers a CompID (the
    /// RFQ participant number). [#participantId] is the number, [#text] the CompID.
    int PARTICIPANT = 16;

    /// ADR 065: no FIX message, never sent: the client's id behind a command, journaled before the
    /// first event that echoes it (a refused command has one too). [#commandSeqNo] is the command's
    /// number, [#venueId] the venue id it gave (an RFQ id, a quote id, a response reference) or 0,
    /// [#clientIdKind] which id the client sent, [#text] the client's id, [#participantId] the sender's
    /// participant number, [#rfqId] the RFQ when known.
    int RFQ_CONTEXT = 17;

    /// ADR 065: no FIX message, never sent to a client: the engine asks the requester's gateway to check
    /// a trade it holds. [#checkId] is the check, [#rfqId] and [#quoteId] the RFQ and the quote,
    /// [#instrumentId] the instrument; the requester's leg is [#price], [#side], [#quantity],
    /// [#participantId], [#firmId] and [#accountId]; the dealer's leg is [#counterpartyPrice],
    /// [#counterpartySide], [#counterpartyQuantity], [#counterpartyId], [#counterpartyFirmId] and
    /// [#counterpartyAccountId].
    int RISK_CHECK = 18;

    /// ADR 065: no FIX message, never sent: a pending risk check ended, by its answer, its timeout, its
    /// RFQ's end or a start. [#checkId] is the check, [#rfqId] its RFQ, [#status] the outcome
    /// ([#RISK_TRADED], [#RISK_REFUSED] or [#RISK_ENDED]). After a trade it follows both legs.
    int RISK_RESOLVED = 19;

    /// ADR 067 (T-0617, section 6): no FIX message, never sent to a client: RFQ's cluster admitted a venue command
    /// (an [RfqCommandType#EOD_CUT] with a venue command id), written under the command's number before the
    /// command is applied. [#tradeId] is the command's venue id ([VenueCommandIds]). A repeat (an id at or below
    /// its producer's mark) is passed over and writes nothing, this record included.
    int VENUE_COMMAND_TAKEN = 20;

    /// ADR 065: an [#RFQ_CONTEXT]'s [#clientIdKind]: a requester's QuoteReqID (131).
    int CLIENT_ID_QUOTE_REQ_ID = 1;
    /// ADR 065: a dealer's own QuoteID (117).
    int CLIENT_ID_QUOTE_ID = 2;
    /// ADR 065: a QuoteRespID (693).
    int CLIENT_ID_QUOTE_RESP_ID = 3;
    /// ADR 065: a QuoteStatusReqID (649).
    int CLIENT_ID_QUOTE_STATUS_REQ_ID = 4;
    /// ADR 065: the QuoteID (117) a QuoteStatusRequest named, as sent (the dealer's own or a venue id),
    /// under the request's reference: an answer that finds nothing echoes it.
    int CLIENT_ID_STATUS_QUOTE_ID = 5;

    /// ADR 065: a [#RISK_RESOLVED]'s [#status]: the check passed and the trade was journaled.
    int RISK_TRADED = 1;
    /// ADR 065: the check was refused, by the answer or its timeout.
    int RISK_REFUSED = 2;
    /// ADR 065: the check ended unanswered: its RFQ ended, or the venue started again.
    int RISK_ENDED = 3;

    /// T-0312 (RQ-12): an [#INVITATION]'s [#status] when its RFQ hides the size from dealers: the event keeps
    /// the true quantity, and the session layer leaves OrderQty (38) out. 0, the value before T-0312, is
    /// shown.
    int INVITATION_SIZE_HIDDEN = 1;

    /// Returns the event type: one of the constants of this interface.
    ///
    /// @return the event type
    int eventType();

    /// Returns the session (or dealer id) the event is for.
    ///
    /// @return the target
    int targetSessionId();

    /// Returns the FIX code the event carries: a QuoteStatus, a QuoteRespType or a
    /// QuoteRequestRejectReason, by [#eventType].
    ///
    /// @return the code
    int status();

    /// Returns the venue's RFQ id.
    ///
    /// @return the RFQ id
    long rfqId();

    /// Returns the venue's quote id, or 0.
    ///
    /// @return the quote id
    long quoteId();

    /// Returns the instrument.
    ///
    /// @return the instrument id
    int instrumentId();

    /// Returns the side: the requester's (0 buy, 1 sell, 2 two-way), or a fill's own.
    ///
    /// @return the side
    int side();

    /// Returns the bid, or the event's single price (fixed-point, `PriceScale`); 0 when none.
    ///
    /// @return the price
    long price();

    /// Returns the quantity: requested, quoted or traded.
    ///
    /// @return the quantity
    long quantity();

    /// T-0302: the offer, for a quote or a counter (fixed-point); 0 when none.
    ///
    /// @return the offer price
    default long offerPrice() {
        return 0L;
    }

    /// T-0302: the size at the bid; 0 when none.
    ///
    /// @return the bid size
    default long bidSize() {
        return 0L;
    }

    /// T-0302: the size at the offer; 0 when none.
    ///
    /// @return the offer size
    default long offerSize() {
        return 0L;
    }

    /// T-0302: when quoting closes (an invitation, the request's acknowledgement) or the quote
    /// expires (a presented quote), in epoch milliseconds of the venue clock; 0 when none.
    ///
    /// @return the time
    default long expireTimeMs() {
        return 0L;
    }

    /// T-0302: the QuoteType (537) of a presented quote; -1 when none.
    ///
    /// @return the quote type
    default int quoteType() {
        return -1;
    }

    /// T-0302: the reason or explanation sent in Text (58); empty when none.
    ///
    /// @return the text
    default String text() {
        return "";
    }

    /// T-0303: the session layer's reference of the request this event answers
    /// ([RfqCommand#requestRef]); 0 when none.
    ///
    /// @return the reference, or 0
    default long requestRef() {
        return 0L;
    }

    /// ADR 048 (T-0306): the target's participant id, the same for its CompID in every run
    /// ([RfqCommand#participantId]), so that a journaled event reaches its participant after the
    /// session it was made for is gone; 0 when not known.
    ///
    /// @return the target's participant id, or 0
    default int participantId() {
        return 0;
    }

    /// ADR 048 (T-0306): the trade's id on a fill ([#TRADE_EXECUTED]), the same on both legs, from
    /// the number of the RFQ command that executed (SecondaryExecID, 527, on the ExecutionReports); 0 on
    /// any other event.
    ///
    /// @return the trade id, or 0
    default long tradeId() {
        return 0L;
    }

    /// T-0307 (ADR 049): on a fill ([#TRADE_EXECUTED]), the leg's own account ([RfqCommand#accountId]
    /// of the QuoteRequest for the requester's leg, of the Quote for the dealer's); 0 when none.
    ///
    /// @return the account id, or 0
    default int accountId() {
        return 0;
    }

    /// T-0307 (ADR 049): on a fill ([#TRADE_EXECUTED]), the venue time, epoch milliseconds, logged with
    /// the command that executed; 0 when not known (an entry written before T-0307).
    ///
    /// @return the time, or 0
    default long transactTimeMs() {
        return 0L;
    }

    /// T-0309 (RQ-9): on [#BEST_EXECUTION], the record; `null` on any other event.
    ///
    /// @return the record, or `null`
    default @Nullable RfqBestExecutionView bestExecution() {
        return null;
    }

    /// T-0309: the schema version the journal entry was written under, as read back from a durable
    /// journal; 0 for an event that was never encoded (the engine's own, Topology A's ring).
    ///
    /// @return the version, or 0
    default int schemaVersion() {
        return 0;
    }

    /// T-0355 (RQ-21): the event's place in its group, from 0; 0 when not grouped. A group is events
    /// the session layer sends as one FIX message, consecutive in the journal: a dealer's invitations
    /// to the lines of a list under `market.rfq.list.invitation: WHOLE_LIST`, or the refusals of every
    /// line of a list refused as a whole.
    ///
    /// @return the index in the group
    default int groupIndex() {
        return 0;
    }

    /// T-0355: the number of events in the event's group; 0 when not grouped.
    ///
    /// @return the group's size, or 0
    default int groupSize() {
        return 0;
    }

    /// T-0313 (RQ-13, Feature 011 design "Disclosure models"): the counterparty the message names, the
    /// other side's participant id ([RfqCommand#participantId]), when the RFQ's disclosure model names
    /// it on this message; 0 when it names no one.
    ///
    /// @return the counterparty's participant id, or 0
    default int counterpartyId() {
        return 0;
    }

    /// T-0357 (RQ-18, Feature 011 design "Counters"): on a dealer's status answer about its countered
    /// quote ([#STATUS_REPORT]), the counter's price, sent as Price (44), since [#price] and
    /// [#offerPrice] are the quote's own there; 0 on every other event.
    ///
    /// @return the counter's price (fixed-point, `PriceScale`), or 0
    default long counterPrice() {
        return 0L;
    }

    /// ADR 065 (T-0310): the risk check's id, `(command number << 16) | n`: on [#RISK_CHECK],
    /// [#RISK_RESOLVED] and each leg of a [#TRADE_EXECUTED] the check passed; 0 on every other event.
    ///
    /// @return the check id, or 0
    default long checkId() {
        return 0L;
    }

    /// ADR 065: on [#RFQ_CONTEXT], the number of the RFQ command whose client id it records; 0 on
    /// every other event.
    ///
    /// @return the command's number, or 0
    default long commandSeqNo() {
        return 0L;
    }

    /// ADR 065: on [#RFQ_CONTEXT], the venue id the command was given (an RFQ id, a quote id or a
    /// response reference); 0 when none.
    ///
    /// @return the venue id, or 0
    default long venueId() {
        return 0L;
    }

    /// ADR 065: on [#RFQ_CONTEXT], which id the client sent: [#CLIENT_ID_QUOTE_REQ_ID] and the other
    /// `CLIENT_ID_` codes; 0 on every other event.
    ///
    /// @return the kind, or 0
    default int clientIdKind() {
        return 0;
    }

    /// ADR 065: on [#RISK_CHECK], the requester's firm; 0 when none, and on every other event.
    ///
    /// @return the firm id, or 0
    default int firmId() {
        return 0;
    }

    /// ADR 065: on [#RISK_CHECK], the side the dealer takes (0 buy, 1 sell); 0 on every other event.
    ///
    /// @return the dealer's side
    default int counterpartySide() {
        return 0;
    }

    /// ADR 065: on [#RISK_CHECK], the dealer leg's price (fixed-point, `PriceScale`); 0 on every other
    /// event.
    ///
    /// @return the price, or 0
    default long counterpartyPrice() {
        return 0L;
    }

    /// ADR 065: on [#RISK_CHECK], the dealer leg's quantity; 0 on every other event.
    ///
    /// @return the quantity, or 0
    default long counterpartyQuantity() {
        return 0L;
    }

    /// ADR 065: on [#RISK_CHECK], the dealer's firm; 0 when none, and on every other event.
    ///
    /// @return the firm id, or 0
    default int counterpartyFirmId() {
        return 0;
    }

    /// ADR 065: on [#RISK_CHECK], the account the dealer's quote named; 0 when none, and on every other
    /// event.
    ///
    /// @return the account id, or 0
    default int counterpartyAccountId() {
        return 0;
    }

    /// ADR 066 (T-0614): on a cluster, the number of the output record this event was copied from (the record
    /// identity of #511), set by the gateway's copier; 0 outside a cluster. The engine never sets it.
    ///
    /// @return the record number, or 0
    default long recordNumber() {
        return 0L;
    }

    /// ADR 066 (T-0614): on a cluster, the log incarnation of the output record this event was copied from,
    /// set by the gateway's copier; 0 outside a cluster. The engine never sets it.
    ///
    /// @return the log incarnation, or 0
    default long logIncarnation() {
        return 0L;
    }

    /// ADR 067 (T-0617, section 10): on a fill ([#TRADE_EXECUTED]), the price basis of the RFQ's instrument at the
    /// gateway that sent the request, kept by the engine with the RFQ; [PriceBasis#PER_UNIT] (the default basis's)
    /// on every other event.
    ///
    /// @return the price basis
    default PriceBasis priceBasis() {
        return NotionalBasis.DEFAULT.priceBasis();
    }

    /// ADR 067 (T-0617, section 10): on a fill ([#TRADE_EXECUTED]), the contract multiplier of the RFQ's
    /// instrument at the gateway that sent the request; 1 (the default basis's) on every other event.
    ///
    /// @return the multiplier, 1 or more
    default long multiplier() {
        return NotionalBasis.DEFAULT.multiplier();
    }

    /// ADR 067 (T-0617, section 10): [#priceBasis] and [#multiplier] as one basis, for a fill's notional.
    ///
    /// @return the notional basis; [NotionalBasis#DEFAULT] when both are the default's
    default NotionalBasis notionalBasis() {
        PriceBasis basis = priceBasis();
        long multiplier = multiplier();
        return basis == NotionalBasis.DEFAULT.priceBasis() && multiplier == NotionalBasis.DEFAULT.multiplier()
                ? NotionalBasis.DEFAULT : new NotionalBasis(basis, multiplier);
    }
}
