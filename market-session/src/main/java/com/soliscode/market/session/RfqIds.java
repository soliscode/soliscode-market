/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;

import org.jspecify.annotations.Nullable;

/// T-0301 (ADR 047, api-contracts "RFQ over FIX 4.4", Identifiers): the two id spaces of RFQ.
///
/// - **The clients' own ids**: a requester's QuoteReqID and QuoteRespID, unique within its session,
///   and a dealer's QuoteID, unique for the dealer (T-0353: across its logons, so a quote that
///   survives a reconnect keeps its QuoteID, and no new quote can take it). A session's QuoteRespIDs
///   and its participant's QuoteIDs also share one space with its ClOrdIDs, so an ExecutionReport's
///   ClOrdID names exactly one thing it sent.
/// - **The venue's ids**: each RFQ's own id, shown to the dealers as `R` and digits, and each
///   dealer quote's own id, shown to the requester as `Q` and digits. The engine works in these.
///
/// Threading: the ids a client sends are claimed and resolved on the order-entry library
/// thread (the translator), which alone writes. The RFQ and quote records are also read by the
/// RFQ response poller's thread, to put each client's own ids on the messages it is sent, so
/// they are kept in concurrent maps. Memory is bounded: at most [#capacity] RFQs and their quotes
/// are remembered, the oldest forgotten first, as the RFQ mappings were (ADR 044).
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

    /// An RFQ: its requester and the requester's own QuoteReqID.
    ///
    /// @param rfqId the venue's id for the RFQ
    /// @param requesterSessionId the requester's session
    /// @param quoteReqId the requester's QuoteReqID
    /// @param instrumentId the instrument
    /// @param side the requester's side (0 buy, 1 sell, 2 two-way) (T-0303)
    /// @param requesterCompId the requester's CompID, to reach it while it is away (T-0303); empty when
    ///     not known
    /// @param requesterParticipantId the requester's participant id (ADR 048), the same in every run; 0
    ///     when not known
    /// @param listId T-0355: the list the RFQ is a line of; 0 for a single request
    public record Rfq(long rfqId, int requesterSessionId, String quoteReqId, int instrumentId, int side,
                      String requesterCompId, int requesterParticipantId, long listId) {

        /// An RFQ of a single request.
        ///
        /// @param rfqIdArg the venue's id for the RFQ
        /// @param requesterSessionIdArg the requester's session
        /// @param quoteReqIdArg the requester's QuoteReqID
        /// @param instrumentIdArg the instrument
        /// @param sideArg the requester's side
        /// @param requesterCompIdArg the requester's CompID, or empty
        /// @param requesterParticipantIdArg the requester's participant id, or 0
        public Rfq(final long rfqIdArg, final int requesterSessionIdArg, final String quoteReqIdArg,
                   final int instrumentIdArg, final int sideArg, final String requesterCompIdArg,
                   final int requesterParticipantIdArg) {
            this(rfqIdArg, requesterSessionIdArg, quoteReqIdArg, instrumentIdArg, sideArg, requesterCompIdArg,
                    requesterParticipantIdArg, 0L);
        }

        /// Whether a target is this RFQ's requester: its session in this run, or its participant in
        /// any (ADR 048: an RFQ restored after a restart has no requester session).
        ///
        /// @param targetSessionId the target's session id, or 0
        /// @param participantId the target's participant id, or 0
        /// @return `true` for the requester
        public boolean isRequester(final int targetSessionId, final int participantId) {
            return (requesterSessionId != 0 && requesterSessionId == targetSessionId)
                    || (participantId != 0 && requesterParticipantId == participantId);
        }
    }

    /// ADR 048: where the records the session layer must echo to clients are kept, written before
    /// the command each belongs to is sent (the RFQ context log); the library thread is the only
    /// writer.
    public interface ContextLog {
        /// An RFQ opened.
        ///
        /// @param rfq the RFQ
        void rfq(Rfq rfq);

        /// A dealer's quote.
        ///
        /// @param quote the quote
        void quote(Quote quote);

        /// A requester's acceptance.
        ///
        /// @param ref its reference
        /// @param quoteRespId its QuoteRespID
        void response(long ref, String quoteRespId);

        /// T-0355: an RFQ list opened, with its lines; written in place of a record a line.
        ///
        /// @param list the list
        default void list(final RfqList list) {
            // a log that keeps no lists
        }
    }

    /// T-0355 (RQ-21): an RFQ list: the requester's QuoteReqID, the invitation mode it was opened
    /// under, and its lines, each an RFQ of its own, in line order. Immutable.
    public static final class RfqList {
        private final long listId;
        private final int requesterSessionId;
        private final String quoteReqId;
        private final String requesterCompId;
        private final int requesterParticipantId;
        private final boolean wholeListInvitation;
        private final long[] lineRfqIds;
        private final int[] lineInstruments;
        private final int[] lineSides;

        /// Creates a list.
        ///
        /// @param listIdArg the list's id
        /// @param requesterSessionIdArg the requester's session, or 0 when restored
        /// @param quoteReqIdArg the requester's QuoteReqID
        /// @param requesterCompIdArg the requester's CompID, or empty
        /// @param requesterParticipantIdArg the requester's participant id, or 0
        /// @param wholeListInvitationArg whether dealers were invited with one QuoteRequest for the list
        /// @param lineRfqIdsArg the lines' RFQ ids, in line order
        /// @param lineInstrumentsArg the lines' instruments
        /// @param lineSidesArg the lines' sides
        public RfqList(final long listIdArg, final int requesterSessionIdArg, final String quoteReqIdArg,
                       final String requesterCompIdArg, final int requesterParticipantIdArg,
                       final boolean wholeListInvitationArg, final long[] lineRfqIdsArg,
                       final int[] lineInstrumentsArg, final int[] lineSidesArg) {
            this.listId = listIdArg;
            this.requesterSessionId = requesterSessionIdArg;
            this.quoteReqId = quoteReqIdArg;
            this.requesterCompId = requesterCompIdArg;
            this.requesterParticipantId = requesterParticipantIdArg;
            this.wholeListInvitation = wholeListInvitationArg;
            this.lineRfqIds = lineRfqIdsArg.clone();
            this.lineInstruments = lineInstrumentsArg.clone();
            this.lineSides = lineSidesArg.clone();
        }

        /// The list's id.
        ///
        /// @return the list's id
        public long listId() {
            return listId;
        }

        /// The requester's session, or 0 when restored.
        ///
        /// @return the requester's session, or 0 when restored
        public int requesterSessionId() {
            return requesterSessionId;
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

        /// The requester's participant id, or 0.
        ///
        /// @return the requester's participant id, or 0
        public int requesterParticipantId() {
            return requesterParticipantId;
        }

        /// Whether dealers were invited with one QuoteRequest for the list.
        ///
        /// @return whether dealers were invited with one QuoteRequest for the list
        public boolean wholeListInvitation() {
            return wholeListInvitation;
        }

        /// The number of lines.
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

        /// The line's side.
        ///
        /// @param line the line's index, from 0
        /// @return the line's side
        public int lineSide(final int line) {
            return lineSides[line];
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
    }

    /// A dealer's quote: whose it is and the dealer's own QuoteID.
    ///
    /// @param quoteId the venue's id for the quote
    /// @param dealer the dealer, by its CompID ([ArtioFixTranslator#participant]; T-0353)
    /// @param dealerQuoteId the dealer's QuoteID
    /// @param rfqId the RFQ it quotes on
    public record Quote(long quoteId, String dealer, String dealerQuoteId, long rfqId) { }

    /// T-0363: a QuoteStatusRequest remembered for its answers.
    ///
    /// @param statusReqId its QuoteStatusReqID (649)
    /// @param quoteId the QuoteID (117) it named, or empty
    private record StatusRequest(String statusReqId, String quoteId) { }

    private final int capacity;
    private final Map<Long, Rfq> rfqs = new ConcurrentHashMap<>();
    private final Map<Long, Quote> quotes = new ConcurrentHashMap<>();
    /// T-0355: the lists, by id (read by the poller too).
    private final Map<Long, RfqList> lists = new ConcurrentHashMap<>();
    /// Library thread only: (session, the requester's QuoteReqID) to the venue's RFQ id.
    private final Map<Integer, Map<String, Long>> requesterRfqs = new HashMap<>();
    /// Library thread only (T-0353): (dealer, its QuoteID) to the venue's quote id. Keyed by the
    /// dealer, not its session, so a QuoteID stays the dealer's across a reconnect.
    private final Map<String, Map<String, Long>> dealerQuotes = new HashMap<>();
    /// Library thread only: the QuoteRespIDs each session has used.
    private final Map<Integer, Set<String>> usedRespIds = new HashMap<>();
    /// T-0302: the QuoteRespID of each RFQ's hit, echoed on the requester's fill (read by the poller).
    /// T-0303: the QuoteRespIDs of the requester's latest acceptances, by the reference the engine
    /// echoes on the fill or the refusal that answers each; the request thread writes, the response
    /// poller reads.
    private final Map<Long, String> responses = new ConcurrentHashMap<>();
    private final AtomicLong nextResponse = new AtomicLong();
    /// Library thread only: each RFQ's quotes and the QuoteRespIDs sent on it, forgotten with it.
    private final Map<Long, List<Long>> quotesByRfq = new HashMap<>();
    private final Map<Long, List<String>> responsesByRfq = new HashMap<>();
    private final ArrayDeque<Long> rfqOrder = new ArrayDeque<>();
    /// T-0303: the QuoteStatusReqIDs of the latest QuoteStatusRequests, by the reference the engine
    /// echoes; the request thread writes, the response poller reads.
    private final Map<Long, StatusRequest> statusRequests = new ConcurrentHashMap<>();
    /// T-0363: each participant's id for the RFQ engine, by CompID (library thread).
    private final Map<String, Integer> participantIds = new ConcurrentHashMap<>();
    private final AtomicLong nextStatusRequest = new AtomicLong();
    private long nextRfqId;
    private long nextQuoteId;
    /// ADR 048: the context log (none without persistence), and the venue's participant ids.
    private @Nullable ContextLog contextLog;
    private @Nullable ToIntFunction<String> participantAllocator;
    private IntFunction<@Nullable String> participantCompIds = id -> null;
    /// Without the venue's allocator: each CompID's id, by id.
    private final Map<Integer, String> compIdsByParticipant = new ConcurrentHashMap<>();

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

    /// T-0355: whether the session has used the QuoteReqID already, for a single request or a list;
    /// reserves nothing.
    ///
    /// @param sessionId the requester's session
    /// @param quoteReqId its QuoteReqID
    /// @return `true` if it is used
    public boolean isQuoteReqIdUsed(final int sessionId, final String quoteReqId) {
        Map<String, Long> own = requesterRfqs.get(sessionId);
        return own != null && own.containsKey(quoteReqId);
    }

    /// T-0355 (RQ-21): opens an RFQ list for the requester's QuoteReqID: the list's id and one RFQ id a
    /// line, from the counter of RFQ ids, the list logged before its lines' RFQs are remembered.
    ///
    /// @param sessionId the requester's session
    /// @param quoteReqId its QuoteReqID
    /// @param requesterCompId the requester's CompID
    /// @param wholeListInvitation whether dealers are invited with one QuoteRequest for the list
    /// @param instruments the lines' instruments, in line order
    /// @param sides the lines' sides
    /// @return the list, or `null` if the session has used this QuoteReqID already
    public @Nullable RfqList openList(final int sessionId, final String quoteReqId, final String requesterCompId,
                                      final boolean wholeListInvitation, final int[] instruments,
                                      final int[] sides) {
        Map<String, Long> own = requesterRfqs.computeIfAbsent(sessionId, k -> new HashMap<>());
        if (own.containsKey(quoteReqId)) {
            return null;
        }
        long listId = ++nextRfqId;
        long[] lineIds = new long[instruments.length];
        for (int i = 0; i < lineIds.length; i++) {
            lineIds[i] = ++nextRfqId;
        }
        own.put(quoteReqId, listId);
        RfqList list = new RfqList(listId, sessionId, quoteReqId, requesterCompId,
                requesterCompId.isEmpty() ? 0 : participantId(requesterCompId), wholeListInvitation, lineIds,
                instruments, sides);
        ContextLog log = contextLog;
        if (log != null) {
            log.list(list);
        }
        remember(list);
        return list;
    }

    /// T-0355: the session's own list named by its QuoteReqID.
    ///
    /// @param sessionId the requester's session
    /// @param quoteReqId its QuoteReqID
    /// @return the list, or `null` if the QuoteReqID names no list of the session's
    public @Nullable RfqList requesterList(final int sessionId, final String quoteReqId) {
        Map<String, Long> own = requesterRfqs.get(sessionId);
        Long id = own != null ? own.get(quoteReqId) : null;
        return id != null ? lists.get(id) : null;
    }

    /// T-0355: the list a dealer names by the list's id.
    ///
    /// @param venueListId `L` and digits
    /// @return the list, or `null` if there is no such list
    public @Nullable RfqList dealerList(final String venueListId) {
        long listId = parse(LIST_PREFIX, venueListId);
        return listId > 0 ? lists.get(listId) : null;
    }

    /// T-0355: the list with the venue's id.
    ///
    /// @param listId the list's id
    /// @return the list, or `null` if it is not remembered
    public @Nullable RfqList list(final long listId) {
        return listId > 0 ? lists.get(listId) : null;
    }

    /// T-0355: the QuoteReqID a dealer sees for an RFQ: the list's id for a line of a list whose
    /// dealers were invited with one QuoteRequest, else the RFQ's id.
    ///
    /// @param rfqId the RFQ's id
    /// @return the QuoteReqID
    public String dealerQuoteReqId(final long rfqId) {
        if (lists.containsKey(rfqId)) {
            return venueListId(rfqId);
        }
        Rfq rfq = rfqs.get(rfqId);
        RfqList list = rfq != null ? list(rfq.listId()) : null;
        return list != null && list.wholeListInvitation() ? venueListId(list.listId()) : venueRfqId(rfqId);
    }

    /// T-0355: the venue's id of an RFQ or of a list: `L` and digits for a list (an answer to a message
    /// that named one), else `R` and digits.
    ///
    /// @param id the RFQ's or the list's id
    /// @return the id as clients see it
    public String venueIdOf(final long id) {
        return lists.containsKey(id) ? venueListId(id) : venueRfqId(id);
    }

    /// Opens an RFQ for the requester's QuoteReqID.
    ///
    /// @param sessionId the requester's session
    /// @param quoteReqId its QuoteReqID
    /// @param instrumentId the instrument
    /// @return the venue's RFQ id, or `-1` if the session has used this QuoteReqID already
    public long openRfq(final int sessionId, final String quoteReqId, final int instrumentId) {
        return openRfq(sessionId, quoteReqId, instrumentId, 0, "");
    }

    /// Opens an RFQ for the requester's QuoteReqID, remembering its side and CompID (T-0303).
    ///
    /// @param sessionId the requester's session
    /// @param quoteReqId its QuoteReqID
    /// @param instrumentId the instrument
    /// @param side the requester's side (0 buy, 1 sell, 2 two-way)
    /// @param requesterCompId the requester's CompID
    /// @return the venue's RFQ id, or `-1` if the session has used this QuoteReqID already
    public long openRfq(final int sessionId, final String quoteReqId, final int instrumentId, final int side,
                        final String requesterCompId) {
        Map<String, Long> own = requesterRfqs.computeIfAbsent(sessionId, k -> new HashMap<>());
        if (own.containsKey(quoteReqId)) {
            return -1L;
        }
        long rfqId = ++nextRfqId;
        own.put(quoteReqId, rfqId);
        Rfq rfq = new Rfq(rfqId, sessionId, quoteReqId, instrumentId, side, requesterCompId,
                requesterCompId.isEmpty() ? 0 : participantId(requesterCompId));
        ContextLog log = contextLog;
        if (log != null) {
            log.rfq(rfq);
        }
        remember(rfq);
        return rfqId;
    }

    /// The session's own RFQ named by its QuoteReqID.
    ///
    /// @param sessionId the requester's session
    /// @param quoteReqId its QuoteReqID
    /// @return the RFQ, or `null` if the session has no such RFQ
    public @Nullable Rfq requesterRfq(final int sessionId, final String quoteReqId) {
        Map<String, Long> own = requesterRfqs.get(sessionId);
        Long rfqId = own != null ? own.get(quoteReqId) : null;
        return rfqId != null ? rfqs.get(rfqId) : null;
    }

    /// The RFQ a dealer names by the venue's QuoteReqID.
    ///
    /// @param venueQuoteReqId `R` and digits
    /// @return the RFQ, or `null` if there is no such RFQ
    public @Nullable Rfq dealerRfq(final String venueQuoteReqId) {
        long rfqId = parse(RFQ_PREFIX, venueQuoteReqId);
        return rfqId > 0 ? rfqs.get(rfqId) : null;
    }

    /// The RFQ with the venue's id.
    ///
    /// @param rfqId the venue's RFQ id
    /// @return the RFQ, or `null` if it is not remembered
    public @Nullable Rfq rfq(final long rfqId) {
        return rfqs.get(rfqId);
    }

    /// Records a dealer's quote on an RFQ, under the dealer's own QuoteID.
    ///
    /// T-0353: the QuoteID is the dealer's for as long as the venue remembers the RFQ, whichever of
    /// its logons sent it.
    ///
    /// @param dealer the dealer, by its CompID
    /// @param sessionId the session the quote arrived on
    /// @param dealerQuoteId its QuoteID
    /// @param rfqId the RFQ quoted on
    /// @return the venue's id for the quote, or `-1` if the dealer has used this QuoteID already, or
    ///     the session has used it as a QuoteRespID
    public long newQuote(final String dealer, final int sessionId, final String dealerQuoteId, final long rfqId) {
        if (dealerQuoteIdUsed(dealer, dealerQuoteId) || respIdUsed(sessionId, dealerQuoteId)) {
            return -1L;
        }
        long quoteId = ++nextQuoteId;
        Quote quote = new Quote(quoteId, dealer, dealerQuoteId, rfqId);
        ContextLog log = contextLog;
        if (log != null) {
            log.quote(quote);
        }
        remember(quote);
        return quoteId;
    }

    /// The dealer's own quote named by its QuoteID, sent on this logon or an earlier one (T-0353).
    ///
    /// @param dealer the dealer, by its CompID
    /// @param dealerQuoteId its QuoteID
    /// @return the quote, or `null` if the dealer has no such quote
    public @Nullable Quote dealerQuote(final String dealer, final String dealerQuoteId) {
        Map<String, Long> own = dealerQuotes.get(dealer);
        Long quoteId = own != null ? own.get(dealerQuoteId) : null;
        return quoteId != null ? quotes.get(quoteId) : null;
    }

    /// T-0303: remembers a QuoteStatusRequest's QuoteStatusReqID for its answers.
    ///
    /// @param quoteStatusReqId the QuoteStatusReqID (649)
    /// @return the reference the engine echoes on the answers
    public long registerStatusRequest(final String quoteStatusReqId) {
        return registerStatusRequest(quoteStatusReqId, "");
    }

    /// T-0363: remembers a QuoteStatusRequest's QuoteStatusReqID and the QuoteID it named, for its
    /// answers: a QuoteStatus 9 answer echoes the QuoteID named.
    ///
    /// @param quoteStatusReqId the QuoteStatusReqID (649)
    /// @param namedQuoteId the QuoteID (117) the request named, or empty
    /// @return the reference the engine echoes on the answers
    public long registerStatusRequest(final String quoteStatusReqId, final String namedQuoteId) {
        long ref = nextStatusRequest.incrementAndGet();
        statusRequests.put(ref, new StatusRequest(quoteStatusReqId, namedQuoteId));
        statusRequests.remove(ref - STATUS_REQUESTS_KEPT);
        return ref;
    }

    /// T-0303: the QuoteStatusReqID of a QuoteStatusRequest.
    ///
    /// @param ref the reference from [#registerStatusRequest]
    /// @return the QuoteStatusReqID, or `null` if no longer remembered
    public @Nullable String statusRequest(final long ref) {
        StatusRequest request = statusRequests.get(ref);
        return request != null ? request.statusReqId() : null;
    }

    /// T-0363: the QuoteID a QuoteStatusRequest named.
    ///
    /// @param ref the reference from [#registerStatusRequest]
    /// @return the QuoteID, or `null` if it named none or is no longer remembered
    public @Nullable String statusRequestQuoteId(final long ref) {
        StatusRequest request = statusRequests.get(ref);
        return request != null && !request.quoteId().isEmpty() ? request.quoteId() : null;
    }

    /// T-0363: the id the RFQ engine keeps a participant's records under, the same on every logon of
    /// its CompID ([com.soliscode.market.api.RfqCommand#participantId]); never 0.
    ///
    /// @param compId the participant's CompID
    /// @return its id
    public int participantId(final String compId) {
        ToIntFunction<String> allocator = participantAllocator;
        if (allocator != null) {
            return participantIds.computeIfAbsent(compId, allocator::applyAsInt);
        }
        return participantIds.computeIfAbsent(compId, k -> {
            int id = participantIds.size() + 1;
            compIdsByParticipant.put(id, k);
            return id;
        });
    }

    /// T-0303: the quote named by the venue's QuoteID (`Q` and digits).
    ///
    /// @param venueQuoteId the venue's QuoteID
    /// @return the quote, or `null`
    public @Nullable Quote venueQuote(final String venueQuoteId) {
        long quoteId = parse(QUOTE_PREFIX, venueQuoteId);
        return quoteId > 0 ? quotes.get(quoteId) : null;
    }

    /// The quote with the venue's id.
    ///
    /// @param quoteId the venue's quote id
    /// @return the quote, or `null` if it is not remembered
    public @Nullable Quote quote(final long quoteId) {
        return quotes.get(quoteId);
    }

    /// The quote a requester names on its RFQ, by the venue's QuoteID (`Q` and digits) it was shown
    /// on the Quote (35=S). A dealer's own QuoteID names nothing to the requester (ADR 047).
    ///
    /// @param rfqId the requester's RFQ
    /// @param quoteId the QuoteID the requester sent
    /// @return the quote, or `null` if it names no quote on that RFQ
    public @Nullable Quote requesterQuote(final long rfqId, final String quoteId) {
        long venueId = parse(QUOTE_PREFIX, quoteId);
        Quote byVenueId = venueId > 0 ? quotes.get(venueId) : null;
        return byVenueId != null && byVenueId.rfqId() == rfqId ? byVenueId : null;
    }

    /// Claims a QuoteRespID for the session.
    ///
    /// @param sessionId the requester's session
    /// @param participant the session's participant, by its CompID, whose QuoteIDs share the id space
    /// @param quoteRespId its QuoteRespID
    /// @param rfqId the RFQ it responds on, with which it is forgotten
    /// @return `false` if the session has used it already as a QuoteRespID, or its participant as a
    ///     QuoteID
    public boolean claimQuoteRespId(final int sessionId, final String participant, final String quoteRespId,
                                    final long rfqId) {
        if (dealerQuoteIdUsed(participant, quoteRespId)
                || !usedRespIds.computeIfAbsent(sessionId, k -> new HashSet<>()).add(quoteRespId)) {
            return false;
        }
        responsesByRfq.computeIfAbsent(rfqId, k -> new ArrayList<>()).add(quoteRespId);
        return true;
    }

    /// T-0303: remembers the QuoteRespID of a requester's acceptance, for the fill or the refusal
    /// that answers it (each answers its own, however many are in flight).
    ///
    /// @param quoteRespId the acceptance's QuoteRespID
    /// @return the reference the engine echoes on the answer
    public long registerResponse(final String quoteRespId) {
        long ref = nextResponse.incrementAndGet();
        ContextLog log = contextLog;
        if (log != null) {
            log.response(ref, quoteRespId);
        }
        responses.put(ref, quoteRespId);
        responses.remove(ref - RESPONSES_KEPT);
        return ref;
    }

    /// ADR 048: sets the RFQ context log the records are written to.
    ///
    /// @param log the log
    public void setContextLog(final ContextLog log) {
        this.contextLog = log;
    }

    /// ADR 048: uses the venue's participant ids (`ParticipantIdAllocator`, ADR 023), the same for a
    /// CompID in every run, instead of numbering CompIDs in memory.
    ///
    /// @param allocator a CompID's participant id, allocated at first sight
    /// @param compIds a participant id's CompID, or `null`
    public void setParticipantIds(final ToIntFunction<String> allocator, final IntFunction<@Nullable String> compIds) {
        this.participantAllocator = allocator;
        this.participantCompIds = compIds;
    }

    /// ADR 048: the CompID of a participant id.
    ///
    /// @param participantId the participant id
    /// @return its CompID, or `null` if not known
    public @Nullable String compIdOf(final int participantId) {
        if (participantId == 0) {
            return null;
        }
        String compId = compIdsByParticipant.get(participantId);
        return compId != null ? compId : participantCompIds.apply(participantId);
    }

    /// ADR 048: an RFQ read back from the context log at start-up. It has no requester session (session
    /// ids are numbered again in each run); its requester is known by participant id.
    ///
    /// @param rfq the RFQ as logged
    public void restoreRfq(final Rfq rfq) {
        nextRfqId = Math.max(nextRfqId, rfq.rfqId());
        remember(new Rfq(rfq.rfqId(), 0, rfq.quoteReqId(), rfq.instrumentId(), rfq.side(), rfq.requesterCompId(),
                rfq.requesterParticipantId()));
    }

    /// T-0355: a list read back from the context log at start-up, with its lines' RFQs; like
    /// [#restoreRfq], it has no requester session.
    ///
    /// @param list the list as logged
    public void restoreList(final RfqList list) {
        RfqList restored = new RfqList(list.listId(), 0, list.quoteReqId(), list.requesterCompId(),
                list.requesterParticipantId(), list.wholeListInvitation(), lineIds(list), lineInstruments(list),
                lineSides(list));
        for (int i = 0; i < list.lineCount(); i++) {
            nextRfqId = Math.max(nextRfqId, list.lineRfqId(i));
        }
        nextRfqId = Math.max(nextRfqId, list.listId());
        remember(restored);
    }

    private static long[] lineIds(final RfqList list) {
        long[] ids = new long[list.lineCount()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = list.lineRfqId(i);
        }
        return ids;
    }

    private static int[] lineInstruments(final RfqList list) {
        int[] ids = new int[list.lineCount()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = list.lineInstrument(i);
        }
        return ids;
    }

    private static int[] lineSides(final RfqList list) {
        int[] sides = new int[list.lineCount()];
        for (int i = 0; i < sides.length; i++) {
            sides[i] = list.lineSide(i);
        }
        return sides;
    }

    /// ADR 048: a quote read back from the context log at start-up; the dealer's QuoteID stays its own.
    ///
    /// @param quote the quote as logged
    public void restoreQuote(final Quote quote) {
        nextQuoteId = Math.max(nextQuoteId, quote.quoteId());
        if (rfqs.containsKey(quote.rfqId())) {
            remember(quote);
        }
    }

    /// ADR 048: an acceptance read back from the context log at start-up.
    ///
    /// @param ref its reference
    /// @param quoteRespId its QuoteRespID
    public void restoreResponse(final long ref, final String quoteRespId) {
        if (ref > nextResponse.get()) {
            nextResponse.set(ref);
        }
        responses.put(ref, quoteRespId);
        responses.remove(ref - RESPONSES_KEPT);
    }

    /// The highest RFQ id given out; for tests.
    ///
    /// @return the id
    long lastRfqId() {
        return nextRfqId;
    }

    private void remember(final Rfq rfq) {
        rfqs.put(rfq.rfqId(), rfq);
        rfqOrder.addLast(rfq.rfqId());
        while (rfqOrder.size() > capacity) {
            forget(rfqOrder.pollFirst());
        }
    }

    /// T-0355: a list and its lines' RFQs, each line counted against the capacity; the list is
    /// forgotten whole when its oldest line would be.
    private void remember(final RfqList list) {
        lists.put(list.listId(), list);
        for (int i = 0; i < list.lineCount(); i++) {
            Rfq line = new Rfq(list.lineRfqId(i), list.requesterSessionId(), list.quoteReqId(),
                    list.lineInstrument(i), list.lineSide(i), list.requesterCompId(),
                    list.requesterParticipantId(), list.listId());
            rfqs.put(line.rfqId(), line);
            rfqOrder.addLast(line.rfqId());
        }
        while (rfqOrder.size() > capacity) {
            forget(rfqOrder.pollFirst());
        }
    }

    private void remember(final Quote quote) {
        dealerQuotes.computeIfAbsent(quote.dealer(), k -> new HashMap<>()).put(quote.dealerQuoteId(), quote.quoteId());
        quotes.put(quote.quoteId(), quote);
        quotesByRfq.computeIfAbsent(quote.rfqId(), k -> new ArrayList<>()).add(quote.quoteId());
    }

    /// T-0303: the QuoteRespID of an acceptance.
    ///
    /// @param ref the reference from [#registerResponse]
    /// @return the QuoteRespID, or `null` if none or no longer remembered
    public @Nullable String response(final long ref) {
        return ref > 0 ? responses.get(ref) : null;
    }

    /// Whether the session has sent this id as a QuoteRespID, or its participant as a QuoteID (on
    /// any logon the venue still remembers a quote of), so that it may not be used as a ClOrdID (one
    /// id space per session).
    ///
    /// @param sessionId the session
    /// @param participant the session's participant, by its CompID
    /// @param id the id
    /// @return `true` if it is used in RFQ
    public boolean isUsed(final int sessionId, final String participant, final String id) {
        return respIdUsed(sessionId, id) || dealerQuoteIdUsed(participant, id);
    }

    private boolean respIdUsed(final int sessionId, final String id) {
        Set<String> used = usedRespIds.get(sessionId);
        return used != null && used.contains(id);
    }

    private boolean dealerQuoteIdUsed(final String dealer, final String id) {
        Map<String, Long> own = dealerQuotes.get(dealer);
        return own != null && own.containsKey(id);
    }

    private void forget(final @Nullable Long rfqId) {
        if (rfqId == null) {
            return;
        }
        Rfq rfq = rfqs.get(rfqId);
        if (rfq != null && rfq.listId() != 0L) {
            RfqList list = lists.remove(rfq.listId());
            if (list != null) {
                for (int i = 0; i < list.lineCount(); i++) {
                    forgetOne(list.lineRfqId(i));
                }
                Map<String, Long> own = requesterRfqs.get(list.requesterSessionId());
                if (own != null) {
                    own.remove(list.quoteReqId());
                }
                return;
            }
        }
        forgetOne(rfqId);
    }

    private void forgetOne(final long rfqId) {
        Rfq rfq = rfqs.remove(rfqId);
        List<String> respIds = responsesByRfq.remove(rfqId);
        if (rfq != null) {
            Map<String, Long> own = requesterRfqs.get(rfq.requesterSessionId());
            if (own != null && rfq.listId() == 0L) {
                own.remove(rfq.quoteReqId());
            }
            Set<String> used = usedRespIds.get(rfq.requesterSessionId());
            if (used != null && respIds != null) {
                respIds.forEach(used::remove);
            }
        }
        for (final Long quoteId : quotesByRfq.getOrDefault(rfqId, List.of())) {
            Quote q = quotes.remove(quoteId);
            if (q == null) {
                continue;
            }
            Map<String, Long> own = dealerQuotes.get(q.dealer());
            if (own != null) {
                own.remove(q.dealerQuoteId());
                if (own.isEmpty()) {
                    dealerQuotes.remove(q.dealer());
                }
            }
        }
        quotesByRfq.remove(rfqId);
    }

    private static long parse(final String prefix, final String id) {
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
}
