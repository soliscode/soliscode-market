/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqEvent;

/// T-0301 (ADR 047, api-contracts "RFQ over FIX 4.4", Identifiers), ADR 065 (T-0310, section 4): the two id
/// spaces of RFQ, as the session layer needs them.
///
/// - **The venue's ids**: each RFQ's own id, shown to the dealers as `R` and digits, each dealer quote's,
///   shown to the requester as `Q` and digits, and each list's, `L` and digits. The RFQ engine gives them
///   (ADR 065), from counters a replay of its log rebuilds.
/// - **The clients' own ids**: a requester's QuoteReqID and QuoteRespID, a dealer's QuoteID, a
///   QuoteStatusReqID. The engine checks them and journals, before the first event that echoes one, an
///   `RFQ_CONTEXT` record naming it; and the first time it numbers a CompID, a `PARTICIPANT` record.
///
/// What this store keeps comes from those records and the events, as the RFQ response poller reads them
/// from the journal ([#onJournaled]): the participants' CompIDs, each request's QuoteReqID and requester,
/// each RFQ's instrument, side and list, each quote's dealer and dealer QuoteID, each acceptance's
/// QuoteRespID and each status request's QuoteStatusReqID and the QuoteID it named. A line of a list is the
/// RFQ id after the list's own: the engine gives a list's id and then its lines' from one counter, in one
/// command, so the request an RFQ id belongs to is the latest request at or before it.
///
/// The one thing the journal does not give: on the order-entry library thread, the QuoteIDs and
/// QuoteRespIDs each session has sent ([#sent]), which share one id space with its ClOrdIDs ([#isUsed]);
/// they last the session's logon.
///
/// Threading: the poller's thread writes the journal's part, in concurrent maps the library thread and
/// audit's thread read; the library thread alone writes and reads the sessions' sent ids. Memory is
/// bounded: at most [#capacity] RFQs and their quotes are remembered, the oldest forgotten first (ADR 044).
public final class RfqIds {

    /// The prefix of the venue's RFQ id, the QuoteReqID dealers see.
    public static final String RFQ_PREFIX = "R";
    /// The prefix of the venue's quote id, the QuoteID the requester sees.
    public static final String QUOTE_PREFIX = "Q";
    /// T-0355 (RQ-21): the prefix of the venue's id for an RFQ list. A list's number comes from the
    /// counter of RFQ ids, so no RFQ has it.
    public static final String LIST_PREFIX = "L";
    /// T-0351: the QuoteID (117) of a QuoteStatusReport that names no quote and no known RFQ (FIX 4.4
    /// requires 117 on every QuoteStatusReport). The venue's RFQ ids start at 1, so `R0` is none.
    public static final String NO_RFQ_ID = RFQ_PREFIX + "0";
    /// T-0351: the Symbol (55) of a message about no instrument the venue knows, where FIX 4.4
    /// requires the Instrument component (QuoteStatusReport, QuoteRequestReject).
    public static final String NO_SYMBOL = "[N/A]";
    /// T-0301: how many RFQs (and their quotes and ids) the venue remembers, the oldest forgotten
    /// first (ADR 044). T-0363: the RFQ engine reports what a disconnect ended for as long.
    public static final int REMEMBERED_RFQS = 100_000;
    /// T-0303: how many QuoteStatusRequests are remembered for their answers.
    static final int STATUS_REQUESTS_KEPT = 1024;
    /// T-0303: how many acceptances are remembered for their answers.
    static final int RESPONSES_KEPT = 65_536;
    /// ADR 065: the most lines a list's id is taken to have; an RFQ id further from the latest request
    /// before it belongs to none known.
    static final int MAX_LIST_LINES = 4096;

    /// An RFQ: its requester, the requester's own QuoteReqID, and its list.
    ///
    /// @param rfqId the venue's id for the RFQ
    /// @param quoteReqId the requester's QuoteReqID
    /// @param instrumentId the instrument, 0 when not yet known
    /// @param side the requester's side (0 buy, 1 sell, 2 two-way or not known)
    /// @param requesterCompId the requester's CompID, empty when not known
    /// @param requesterParticipantId the requester's RFQ participant number (ADR 065)
    /// @param listId T-0355: the list the RFQ is a line of; 0 for a single request
    public record Rfq(long rfqId, String quoteReqId, int instrumentId, int side, String requesterCompId,
                      int requesterParticipantId, long listId) {

        /// Whether a participant is this RFQ's requester.
        ///
        /// @param participantId the participant number, or 0
        /// @return `true` for the requester
        public boolean isRequester(final int participantId) {
            return participantId != 0 && requesterParticipantId == participantId;
        }
    }

    /// T-0355 (RQ-21): an RFQ list: the requester's QuoteReqID and the lines read so far, each an RFQ of
    /// its own, in line order. Immutable; a line read later makes a new one.
    public static final class RfqList {
        private final long listId;
        private final String quoteReqId;
        private final String requesterCompId;
        private final int requesterParticipantId;
        private final boolean wholeListInvitation;
        private final long[] lineRfqIds;
        private final int[] lineInstruments;

        /// Creates a list.
        ///
        /// @param listIdArg the list's id
        /// @param quoteReqIdArg the requester's QuoteReqID
        /// @param requesterCompIdArg the requester's CompID, or empty
        /// @param requesterParticipantIdArg the requester's participant number, or 0
        /// @param wholeListInvitationArg whether dealers were invited with one QuoteRequest for the list
        /// @param lineRfqIdsArg the lines' RFQ ids, in line order
        /// @param lineInstrumentsArg the lines' instruments
        public RfqList(final long listIdArg, final String quoteReqIdArg, final String requesterCompIdArg,
                       final int requesterParticipantIdArg, final boolean wholeListInvitationArg,
                       final long[] lineRfqIdsArg, final int[] lineInstrumentsArg) {
            this.listId = listIdArg;
            this.quoteReqId = quoteReqIdArg;
            this.requesterCompId = requesterCompIdArg;
            this.requesterParticipantId = requesterParticipantIdArg;
            this.wholeListInvitation = wholeListInvitationArg;
            this.lineRfqIds = lineRfqIdsArg.clone();
            this.lineInstruments = lineInstrumentsArg.clone();
        }

        /// The list's id.
        ///
        /// @return the list's id
        public long listId() {
            return listId;
        }

        /// The requester's QuoteReqID.
        ///
        /// @return the requester's QuoteReqID
        public String quoteReqId() {
            return quoteReqId;
        }

        /// The requester's CompID, or empty.
        ///
        /// @return the requester's CompID, or empty
        public String requesterCompId() {
            return requesterCompId;
        }

        /// The requester's participant number, or 0.
        ///
        /// @return the requester's participant number, or 0
        public int requesterParticipantId() {
            return requesterParticipantId;
        }

        /// Whether dealers were invited with one QuoteRequest for the list.
        ///
        /// @return whether dealers were invited with one QuoteRequest for the list
        public boolean wholeListInvitation() {
            return wholeListInvitation;
        }

        /// The number of lines read so far.
        ///
        /// @return the number of lines
        public int lineCount() {
            return lineRfqIds.length;
        }

        /// The line's RFQ id.
        ///
        /// @param line the line's index, from 0
        /// @return the line's RFQ id
        public long lineRfqId(final int line) {
            return lineRfqIds[line];
        }

        /// The line's instrument.
        ///
        /// @param line the line's index, from 0
        /// @return the line's instrument
        public int lineInstrument(final int line) {
            return lineInstruments[line];
        }

        /// The line on an instrument.
        ///
        /// @param instrumentId the instrument
        /// @return the line's RFQ id, or 0 when no line is on it
        public long lineOn(final int instrumentId) {
            for (int i = 0; i < lineInstruments.length; i++) {
                if (lineInstruments[i] == instrumentId) {
                    return lineRfqIds[i];
                }
            }
            return 0L;
        }

        /// This list with a line added, in RFQ id order (the lines' order); itself when it has the line.
        RfqList withLine(final long rfqId, final int instrumentId) {
            int at = 0;
            while (at < lineRfqIds.length && lineRfqIds[at] < rfqId) {
                at++;
            }
            if (at < lineRfqIds.length && lineRfqIds[at] == rfqId) {
                return this;
            }
            long[] ids = new long[lineRfqIds.length + 1];
            int[] instruments = new int[ids.length];
            System.arraycopy(lineRfqIds, 0, ids, 0, at);
            System.arraycopy(lineInstruments, 0, instruments, 0, at);
            ids[at] = rfqId;
            instruments[at] = instrumentId;
            System.arraycopy(lineRfqIds, at, ids, at + 1, lineRfqIds.length - at);
            System.arraycopy(lineInstruments, at, instruments, at + 1, lineRfqIds.length - at);
            return new RfqList(listId, quoteReqId, requesterCompId, requesterParticipantId, wholeListInvitation,
                    ids, instruments);
        }
    }

    /// A dealer's quote: whose it is and the dealer's own QuoteID.
    ///
    /// @param quoteId the venue's id for the quote
    /// @param dealer the dealer, by its CompID (T-0353)
    /// @param dealerQuoteId the dealer's QuoteID
    /// @param rfqId the RFQ it quotes on
    public record Quote(long quoteId, String dealer, String dealerQuoteId, long rfqId) { }

    /// A request as its context record named it.
    private record Request(long id, int participant, String quoteReqId) { }

    /// A refused command's client id, for the refusal that follows its context record.
    ///
    /// @param participant the sender's participant number
    /// @param kind which id it is, an [RfqEvent] `CLIENT_ID_` code
    /// @param clientId the id
    private record Refused(int participant, int kind, String clientId) { }

    private final int capacity;
    /// Whether the dealers of a list are invited with one QuoteRequest (`market.rfq.list.invitation`).
    private volatile boolean wholeListInvitation;

    // --- from the journal (the poller's thread writes) ---------------------------------------------
    private final Map<Integer, String> compIds = new ConcurrentHashMap<>();
    private final ConcurrentSkipListMap<Long, Request> requests = new ConcurrentSkipListMap<>();
    private final Map<Long, Rfq> rfqs = new ConcurrentHashMap<>();
    private final Map<Long, RfqList> lists = new ConcurrentHashMap<>();
    /// The requester's own QuoteReqID, by its CompID, to the request's id (a list's or an RFQ's).
    private final Map<String, Long> requesterIds = new ConcurrentHashMap<>();
    private final Map<Long, Quote> quotes = new ConcurrentHashMap<>();
    /// A dealer's own QuoteID, by its CompID, to the venue's quote id (T-0353: across its logons).
    private final Map<String, Map<String, Long>> dealerQuotes = new ConcurrentHashMap<>();
    /// Poller only: each RFQ's quotes, forgotten with it.
    private final Map<Long, long[]> quotesByRfq = new HashMap<>();
    /// Each QuoteResponse's reference to its QuoteRespID; the oldest forgotten by age, since status requests
    /// share the engine's reference counter and a reference [#RESPONSES_KEPT] later may be of either kind.
    private final ConcurrentSkipListMap<Long, String> responses = new ConcurrentSkipListMap<>();
    /// Each status request's reference to its QuoteStatusReqID and its sender's CompID.
    private final ConcurrentSkipListMap<Long, String[]> statusRequests = new ConcurrentSkipListMap<>();
    /// Each status request's reference to the QuoteID it named, as sent (none kept when it named none).
    private final ConcurrentSkipListMap<Long, String> statusNamed = new ConcurrentSkipListMap<>();
    private volatile @Nullable Refused refused;
    private volatile long latestRfqId;
    private long forgottenThrough;

    // --- the library thread's ----------------------------------------------------------------------
    /// The QuoteIDs and QuoteRespIDs each session has sent this logon, oldest first.
    private final Map<Integer, LinkedHashSet<String>> sentBySession = new HashMap<>();

    /// Creates a store remembering at most `capacityArg` RFQs.
    ///
    /// @param capacityArg the number of RFQs remembered
    public RfqIds(final int capacityArg) {
        this.capacity = capacityArg;
    }

    /// The venue's RFQ id as dealers see it.
    ///
    /// @param rfqId the venue's RFQ id
    /// @return `R` followed by the id
    public static String venueRfqId(final long rfqId) {
        return RFQ_PREFIX + rfqId;
    }

    /// The venue's quote id as the requester sees it.
    ///
    /// @param quoteId the venue's quote id
    /// @return `Q` followed by the id
    public static String venueQuoteId(final long quoteId) {
        return QUOTE_PREFIX + quoteId;
    }

    /// T-0355: the venue's id for an RFQ list.
    ///
    /// @param listId the list's id
    /// @return `L` followed by the id
    public static String venueListId(final long listId) {
        return LIST_PREFIX + listId;
    }

    /// The number of a venue id with the prefix (`R12` is 12 for `R`).
    ///
    /// @param prefix the prefix
    /// @param id the id as a client sent it
    /// @return the number, or -1 when the id is not the prefix and digits
    public static long parse(final String prefix, final String id) {
        if (id.length() <= prefix.length() || !id.startsWith(prefix)) {
            return -1L;
        }
        long value = 0L;
        for (int i = prefix.length(); i < id.length(); i++) {
            char c = id.charAt(i);
            if (c < '0' || c > '9' || value > (Long.MAX_VALUE - 9) / 10) {
                return -1L;
            }
            value = value * 10 + (c - '0');
        }
        return value;
    }

    /// ADR 065 (T-0310, section 4): why a client's id cannot go to the RFQ engine: longer than
    /// [com.soliscode.market.api.RfqCommand#MAX_CLIENT_ID_LENGTH] characters, or not ASCII (the command log
    /// could not hold it).
    ///
    /// @param id the id as the client sent it
    /// @param field the field's name and tag, as the refusal names it
    /// @return the refusal's text, or `null` when it may go
    public static @Nullable String clientIdRefusal(final String id, final String field) {
        if (id.length() > com.soliscode.market.api.RfqCommand.MAX_CLIENT_ID_LENGTH) {
            return field + " is longer than " + com.soliscode.market.api.RfqCommand.MAX_CLIENT_ID_LENGTH
                    + " characters";
        }
        for (int i = 0; i < id.length(); i++) {
            if (id.charAt(i) > 0x7F) {
                return field + " must be ASCII";
            }
        }
        return null;
    }

    /// T-0355: whether the dealers of a list are invited with one QuoteRequest
    /// (`market.rfq.list.invitation: WHOLE_LIST`), for the QuoteReqID a dealer knows a line by.
    ///
    /// @param whole `true` for `WHOLE_LIST`
    public void setWholeListInvitation(final boolean whole) {
        this.wholeListInvitation = whole;
    }

    // --- what the poller reads ---------------------------------------------------------------------

    /// ADR 065: takes in what an event of the journal says about the ids: a `PARTICIPANT` record's CompID,
    /// an `RFQ_CONTEXT` record's client id, an event's RFQ (its instrument and side, and the line of which
    /// list it is). Called by the poller for every event it reads, before it builds a message from it.
    ///
    /// @param event the event
    public void onJournaled(final RfqEvent event) {
        switch (event.eventType()) {
            case RfqEvent.PARTICIPANT -> compIds.put(event.participantId(), event.text());
            case RfqEvent.RFQ_CONTEXT -> onContext(event);
            case RfqEvent.ENDED_RECORD, RfqEvent.EOD_CUT, RfqEvent.BEST_EXECUTION, RfqEvent.WITHDRAWALS_DONE,
                 RfqEvent.RISK_CHECK, RfqEvent.RISK_RESOLVED, RfqEvent.VENUE_COMMAND_TAKEN -> { }
            default -> {
                expireRefused(event);
                learnRfq(event);
            }
        }
    }

    /// A refused command's client id serves the refusals that follow its context record (to its sender,
    /// each a refusal); any other event ends it.
    private void expireRefused(final RfqEvent event) {
        Refused r = refused;
        int type = event.eventType();
        boolean refusal = type == RfqEvent.REQUEST_REJECTED || type == RfqEvent.QUOTE_STATUS
                || type == RfqEvent.RESPONSE_REJECTED;
        if (r != null && (!refusal || event.participantId() != r.participant())) {
            refused = null;
        }
    }

    private void onContext(final RfqEvent event) {
        String clientId = event.text();
        long venueId = event.venueId();
        int participant = event.participantId();
        if (venueId == 0L) {
            refused = new Refused(participant, event.clientIdKind(), clientId);
            return;
        }
        refused = null;
        String compId = compIdOrEmpty(participant);
        switch (event.clientIdKind()) {
            case RfqEvent.CLIENT_ID_QUOTE_REQ_ID -> {
                requests.put(venueId, new Request(venueId, participant, clientId));
                requesterIds.put(key(compId, clientId), venueId);
                latestRfqId = Math.max(latestRfqId, venueId);
                forgetOld();
            }
            case RfqEvent.CLIENT_ID_QUOTE_ID -> {
                long rfqId = event.rfqId();
                Quote quote = new Quote(venueId, compId, clientId, rfqId);
                quotes.put(venueId, quote);
                dealerQuotes.computeIfAbsent(compId, c -> new ConcurrentHashMap<>()).put(clientId, venueId);
                long[] onRfq = quotesByRfq.get(rfqId);
                long[] more = onRfq == null ? new long[1] : Arrays.copyOf(onRfq, onRfq.length + 1);
                more[more.length - 1] = venueId;
                quotesByRfq.put(rfqId, more);
            }
            case RfqEvent.CLIENT_ID_QUOTE_RESP_ID -> {
                responses.put(venueId, clientId);
                forgetBefore(responses, venueId - RESPONSES_KEPT);
            }
            case RfqEvent.CLIENT_ID_QUOTE_STATUS_REQ_ID -> {
                statusRequests.put(venueId, new String[] {clientId, compId});
                forgetBefore(statusRequests, venueId - STATUS_REQUESTS_KEPT);
            }
            case RfqEvent.CLIENT_ID_STATUS_QUOTE_ID -> {
                statusNamed.put(venueId, clientId);
                forgetBefore(statusNamed, venueId - STATUS_REQUESTS_KEPT);
            }
            default -> { }
        }
    }

    /// An event naming an RFQ: its record kept, from the request it belongs to, the first time; its
    /// requester's side from an invitation, the one event that states it.
    private void learnRfq(final RfqEvent event) {
        long rfqId = event.rfqId();
        if (rfqId <= 0L || event.instrumentId() <= 0) {
            return;
        }
        Rfq known = rfqs.get(rfqId);
        int side = requesterSide(event);
        boolean invitation = event.eventType() == RfqEvent.INVITATION;
        Rfq rfq;
        if (known == null) {
            Rfq derived = derive(rfqId, event.instrumentId(), side);
            if (derived == null) {
                return;
            }
            rfq = derived;
            rfqs.put(rfqId, rfq);
        } else if (invitation && known.side() != side) {
            rfq = new Rfq(rfqId, known.quoteReqId(), known.instrumentId(), side, known.requesterCompId(),
                    known.requesterParticipantId(), known.listId());
            rfqs.put(rfqId, rfq);
        } else {
            rfq = known;
        }
        if (rfq.listId() != 0L && (known == null || invitation)) {
            learnLine(rfq, invitation, event.groupSize() > 0);
        }
    }

    /// A line of a list: added to the list; T-0355: an invitation says how its dealers were invited (a
    /// group of invitations is one QuoteRequest for the list), whatever the setting is now.
    private void learnLine(final Rfq line, final boolean invitation, final boolean grouped) {
        RfqList list = lists.get(line.listId());
        boolean whole = invitation ? grouped : list != null ? list.wholeListInvitation() : wholeListInvitation;
        if (list == null || list.wholeListInvitation() != whole) {
            RfqList before = list;
            list = new RfqList(line.listId(), line.quoteReqId(), line.requesterCompId(), line.requesterParticipantId(),
                    whole, new long[0], new int[0]);
            for (int i = 0; before != null && i < before.lineCount(); i++) {
                list = list.withLine(before.lineRfqId(i), before.lineInstrument(i));
            }
        }
        lists.put(line.listId(), list.withLine(line.rfqId(), line.instrumentId()));
    }

    /// The requester's side an invitation states; 2 (two-way, or not known) for any other event, whose
    /// side is not the request's.
    private static int requesterSide(final RfqEvent event) {
        return event.eventType() == RfqEvent.INVITATION && event.side() >= 0 && event.side() <= 2 ? event.side() : 2;
    }

    /// An RFQ's record from the request it belongs to: its own (a single request), or the list before it.
    private @Nullable Rfq derive(final long rfqId, final int instrumentId, final int side) {
        Map.Entry<Long, Request> floor = requests.floorEntry(rfqId);
        if (floor == null || rfqId - floor.getKey() > MAX_LIST_LINES) {
            return null;
        }
        Request request = floor.getValue();
        long listId = request.id() == rfqId ? 0L : request.id();
        return new Rfq(rfqId, request.quoteReqId(), instrumentId, side, compIdOrEmpty(request.participant()),
                request.participant(), listId);
    }

    /// Forgets the RFQs (and their lists, quotes and ids) no longer remembered.
    private void forgetOld() {
        long through = latestRfqId - capacity;
        if (through <= forgottenThrough) {
            return;
        }
        for (long id = Math.max(1L, forgottenThrough + 1); id <= through; id++) {
            forget(id);
        }
        forgottenThrough = through;
    }

    private void forget(final long id) {
        Request request = requests.remove(id);
        if (request != null) {
            requesterIds.remove(key(compIdOrEmpty(request.participant()), request.quoteReqId()), id);
        }
        rfqs.remove(id);
        lists.remove(id);
        long[] onRfq = quotesByRfq.remove(id);
        if (onRfq != null) {
            for (final long quoteId : onRfq) {
                Quote quote = quotes.remove(quoteId);
                if (quote != null) {
                    forgetDealerQuote(quote, quoteId);
                }
            }
        }
    }

    /// A forgotten quote's own QuoteID, no longer naming it.
    private void forgetDealerQuote(final Quote quote, final long quoteId) {
        Map<String, Long> ofDealer = dealerQuotes.get(quote.dealer());
        if (ofDealer != null) {
            ofDealer.remove(quote.dealerQuoteId(), quoteId);
        }
    }

    private String compIdOrEmpty(final int participant) {
        String compId = participant != 0 ? compIds.get(participant) : null;
        return compId != null ? compId : "";
    }

    /// Forgets the entries older than a reference: references of two kinds share one counter, so the
    /// oldest go by age, not by one exact key (T-0310 review).
    private static <V> void forgetBefore(final ConcurrentSkipListMap<Long, V> byRef, final long before) {
        Map.Entry<Long, V> oldest;
        while ((oldest = byRef.firstEntry()) != null && oldest.getKey() < before) {
            byRef.remove(oldest.getKey());
        }
    }

    private static String key(final String compId, final String id) {
        return compId + '\u0001' + id;
    }

    /// T-0614 (ADR 066, section 9): forgets the refused command's client id, at the end of the poller's
    /// start-up scan of the whole journal, so that a refusal read again at the catch-up finds only the context
    /// record that precedes it there.
    public void clearRefused() {
        refused = null;
    }

    /// ADR 065: the client id of the refused command whose context record came last, of the kind asked,
    /// for the refusal that follows it (a repeated QuoteReqID or QuoteRespID, a reused QuoteID).
    ///
    /// @param participant the refusal's participant number
    /// @param kind an [RfqEvent] `CLIENT_ID_` code
    /// @return the client id, or `null` when the last refused context is not that participant's of that kind
    public @Nullable String refusedClientId(final int participant, final int kind) {
        Refused r = refused;
        return r != null && r.participant() == participant && r.kind() == kind ? r.clientId() : null;
    }

    /// The CompID of a participant number (ADR 065).
    ///
    /// @param participantId the participant number
    /// @return its CompID, or `null` if not known
    public @Nullable String compIdOf(final int participantId) {
        return participantId != 0 ? compIds.get(participantId) : null;
    }

    /// The RFQ with the venue's id, once an event about it has been read (or, before, from its own request; a
    /// line of a list only from its events).
    ///
    /// @param rfqId the venue's RFQ id
    /// @return the RFQ, or `null` if it is not remembered
    public @Nullable Rfq rfq(final long rfqId) {
        Rfq rfq = rfqs.get(rfqId);
        return rfq != null || !requests.containsKey(rfqId) ? rfq : derive(rfqId, 0, 2);
    }

    /// T-0355: the list with the venue's id, once a line of it has been read.
    ///
    /// @param listId the list's id
    /// @return the list, or `null` if it is not remembered
    public @Nullable RfqList list(final long listId) {
        return listId > 0 ? lists.get(listId) : null;
    }

    /// T-0355: the QuoteReqID a dealer sees for an RFQ: the list's id for a line of a list whose dealers
    /// were invited with one QuoteRequest, else the RFQ's id.
    ///
    /// @param rfqId the RFQ's id
    /// @return the QuoteReqID
    public String dealerQuoteReqId(final long rfqId) {
        if (lists.containsKey(rfqId)) {
            return venueListId(rfqId);
        }
        Rfq rfq = rfq(rfqId);
        RfqList list = rfq != null ? list(rfq.listId()) : null;
        return list != null && list.wholeListInvitation() ? venueListId(list.listId()) : venueRfqId(rfqId);
    }

    /// T-0355: the venue's id of an RFQ or of a list: `L` and digits for a list, else `R` and digits.
    ///
    /// @param id the RFQ's or the list's id
    /// @return the id as clients see it
    public String venueIdOf(final long id) {
        return lists.containsKey(id) ? venueListId(id) : venueRfqId(id);
    }

    /// The quote with the venue's id.
    ///
    /// @param quoteId the venue's quote id
    /// @return the quote, or `null` if it is not remembered
    public @Nullable Quote quote(final long quoteId) {
        return quotes.get(quoteId);
    }

    /// T-0303: the QuoteRespID of an acceptance or a status request's reference given by the engine.
    ///
    /// @param ref the engine's reference
    /// @return the QuoteRespID, or `null` if none or no longer remembered
    public @Nullable String response(final long ref) {
        return ref > 0 ? responses.get(ref) : null;
    }

    /// T-0303: the QuoteStatusReqID of a QuoteStatusRequest.
    ///
    /// @param ref the engine's reference
    /// @return the QuoteStatusReqID, or `null` if no longer remembered
    public @Nullable String statusRequest(final long ref) {
        String[] request = ref > 0 ? statusRequests.get(ref) : null;
        return request != null ? request[0] : null;
    }

    /// T-0363: the QuoteID a QuoteStatusRequest named, for an answer that found nothing.
    ///
    /// @param ref the engine's reference
    /// @return the QuoteID, or `null` if it named none or is no longer remembered
    public @Nullable String statusRequestQuoteId(final long ref) {
        return ref > 0 ? statusNamed.get(ref) : null;
    }

    // --- what the library thread reads -------------------------------------------------------------

    /// The RFQ a dealer names by the venue's QuoteReqID, once its invitation has been read.
    ///
    /// @param venueQuoteReqId `R` and digits
    /// @return the RFQ, or `null` if there is no such RFQ
    public @Nullable Rfq dealerRfq(final String venueQuoteReqId) {
        long rfqId = parse(RFQ_PREFIX, venueQuoteReqId);
        return rfqId > 0 ? rfqs.get(rfqId) : null;
    }

    /// T-0355: the list a dealer names by the list's id.
    ///
    /// @param venueListId `L` and digits
    /// @return the list, or `null` if there is no such list
    public @Nullable RfqList dealerList(final String venueListId) {
        long listId = parse(LIST_PREFIX, venueListId);
        return listId > 0 ? lists.get(listId) : null;
    }

    /// The requester's own RFQ named by its QuoteReqID (the latest it sent with that id).
    ///
    /// @param requesterCompId the requester's CompID
    /// @param quoteReqId its QuoteReqID
    /// @return the RFQ, or `null` if it has no such RFQ (or the QuoteReqID names a list)
    public @Nullable Rfq requesterRfq(final String requesterCompId, final String quoteReqId) {
        Long id = requesterIds.get(key(requesterCompId, quoteReqId));
        return id != null && !lists.containsKey(id) ? rfq(id) : null;
    }

    /// T-0355: the requester's own list named by its QuoteReqID.
    ///
    /// @param requesterCompId the requester's CompID
    /// @param quoteReqId its QuoteReqID
    /// @return the list, or `null` if the QuoteReqID names no list of the requester's
    public @Nullable RfqList requesterList(final String requesterCompId, final String quoteReqId) {
        Long id = requesterIds.get(key(requesterCompId, quoteReqId));
        return id != null ? lists.get(id) : null;
    }

    /// The dealer's own quote named by its QuoteID, sent on this logon or an earlier one (T-0353), once its
    /// context record has been read.
    ///
    /// @param dealer the dealer, by its CompID
    /// @param dealerQuoteId its QuoteID
    /// @return the quote, or `null` if the dealer has no such quote known
    public @Nullable Quote dealerQuote(final String dealer, final String dealerQuoteId) {
        Map<String, Long> ofDealer = dealerQuotes.get(dealer);
        Long quoteId = ofDealer != null ? ofDealer.get(dealerQuoteId) : null;
        return quoteId != null ? quotes.get(quoteId) : null;
    }

    /// T-0303: the quote named by the venue's QuoteID (`Q` and digits).
    ///
    /// @param venueQuoteId the venue's QuoteID
    /// @return the quote, or `null`
    public @Nullable Quote venueQuote(final String venueQuoteId) {
        long quoteId = parse(QUOTE_PREFIX, venueQuoteId);
        return quoteId > 0 ? quotes.get(quoteId) : null;
    }

    /// The quote a requester names on its RFQ, by the venue's QuoteID (`Q` and digits) it was shown on the
    /// Quote (35=S). A dealer's own QuoteID names nothing to the requester (ADR 047).
    ///
    /// @param rfqId the requester's RFQ
    /// @param quoteId the QuoteID the requester sent
    /// @return the quote, or `null` if it names no quote on that RFQ
    public @Nullable Quote requesterQuote(final long rfqId, final String quoteId) {
        Quote byVenueId = venueQuote(quoteId);
        return byVenueId != null && byVenueId.rfqId() == rfqId ? byVenueId : null;
    }

    /// ADR 065 (section 4): a QuoteID or QuoteRespID the session has sent the engine, so that no ClOrdID of
    /// the session's may take it (library thread). As many as the remembered RFQs are kept, the oldest
    /// forgotten first.
    ///
    /// @param sessionId the session
    /// @param id the id it sent
    public void sent(final int sessionId, final String id) {
        if (id.isEmpty()) {
            return;
        }
        LinkedHashSet<String> sent = sentBySession.computeIfAbsent(sessionId, k -> new LinkedHashSet<>());
        sent.add(id);
        if (sent.size() > capacity) {
            sent.remove(sent.iterator().next());
        }
    }

    /// ADR 065: the session's logon has ended: its sent ids are forgotten (library thread).
    ///
    /// @param sessionId the session
    public void forgetSession(final int sessionId) {
        sentBySession.remove(sessionId);
    }

    /// Whether the session has sent this id as a QuoteRespID or QuoteID this logon, or its participant as a
    /// QuoteID on any logon the venue still remembers a quote of, so that it may not be used as a ClOrdID
    /// (one id space per session).
    ///
    /// @param sessionId the session
    /// @param participant the session's participant, by its CompID
    /// @param id the id
    /// @return `true` if it is used in RFQ
    public boolean isUsed(final int sessionId, final String participant, final String id) {
        Set<String> sent = sentBySession.get(sessionId);
        if (sent != null && sent.contains(id)) {
            return true;
        }
        Map<String, Long> ofDealer = dealerQuotes.get(participant);
        return ofDealer != null && ofDealer.containsKey(id);
    }

    /// The highest RFQ id a request's context has named; for tests.
    ///
    /// @return the id
    long latestRfqId() {
        return latestRfqId;
    }
}
