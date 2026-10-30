package com.soliscode.market.session;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

/// T-0301 (ADR 047, api-contracts "RFQ over FIX 4.4", Identifiers): the two id spaces of RFQ.
///
/// - **The clients' own ids**, unique within their session: a requester's QuoteReqID, a dealer's
///   QuoteID, a requester's QuoteRespID. A session's QuoteIDs and QuoteRespIDs also share one
///   space with its ClOrdIDs, so an ExecutionReport's ClOrdID names exactly one thing it sent.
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

    /// An RFQ: its requester and the requester's own QuoteReqID.
    ///
    /// @param rfqId the venue's id for the RFQ
    /// @param requesterSessionId the requester's session
    /// @param quoteReqId the requester's QuoteReqID
    /// @param instrumentId the instrument
    public record Rfq(long rfqId, int requesterSessionId, String quoteReqId, int instrumentId) { }

    /// A dealer's quote: whose it is and the dealer's own QuoteID.
    ///
    /// @param quoteId the venue's id for the quote
    /// @param dealerSessionId the dealer's session
    /// @param dealerQuoteId the dealer's QuoteID
    /// @param rfqId the RFQ it quotes on
    public record Quote(long quoteId, int dealerSessionId, String dealerQuoteId, long rfqId) { }

    private final int capacity;
    private final Map<Long, Rfq> rfqs = new ConcurrentHashMap<>();
    private final Map<Long, Quote> quotes = new ConcurrentHashMap<>();
    /// Library thread only: (session, the client's own id) to the venue's id.
    private final Map<Integer, Map<String, Long>> requesterRfqs = new HashMap<>();
    private final Map<Integer, Map<String, Long>> dealerQuotes = new HashMap<>();
    /// Library thread only: the QuoteIDs and QuoteRespIDs each session has used.
    private final Map<Integer, Set<String>> usedIds = new HashMap<>();
    /// T-0302: the QuoteRespID of each RFQ's hit, echoed on the requester's fill (read by the poller).
    private final Map<Long, String> hits = new ConcurrentHashMap<>();
    /// Library thread only: each RFQ's quotes and the QuoteRespIDs sent on it, forgotten with it.
    private final Map<Long, List<Long>> quotesByRfq = new HashMap<>();
    private final Map<Long, List<String>> responsesByRfq = new HashMap<>();
    private final ArrayDeque<Long> rfqOrder = new ArrayDeque<>();
    private long nextRfqId;
    private long nextQuoteId;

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

    /// Opens an RFQ for the requester's QuoteReqID.
    ///
    /// @param sessionId the requester's session
    /// @param quoteReqId its QuoteReqID
    /// @param instrumentId the instrument
    /// @return the venue's RFQ id, or `-1` if the session has used this QuoteReqID already
    public long openRfq(final int sessionId, final String quoteReqId, final int instrumentId) {
        Map<String, Long> own = requesterRfqs.computeIfAbsent(sessionId, k -> new HashMap<>());
        if (own.containsKey(quoteReqId)) {
            return -1L;
        }
        long rfqId = ++nextRfqId;
        own.put(quoteReqId, rfqId);
        rfqs.put(rfqId, new Rfq(rfqId, sessionId, quoteReqId, instrumentId));
        rfqOrder.addLast(rfqId);
        while (rfqOrder.size() > capacity) {
            forget(rfqOrder.pollFirst());
        }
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
    /// @param sessionId the dealer's session
    /// @param dealerQuoteId its QuoteID
    /// @param rfqId the RFQ quoted on
    /// @return the venue's id for the quote, or `-1` if the session has used this id already
    ///     (as a QuoteID or a QuoteRespID)
    public long newQuote(final int sessionId, final String dealerQuoteId, final long rfqId) {
        if (!claim(sessionId, dealerQuoteId)) {
            return -1L;
        }
        long quoteId = ++nextQuoteId;
        dealerQuotes.computeIfAbsent(sessionId, k -> new HashMap<>()).put(dealerQuoteId, quoteId);
        quotes.put(quoteId, new Quote(quoteId, sessionId, dealerQuoteId, rfqId));
        quotesByRfq.computeIfAbsent(rfqId, k -> new ArrayList<>()).add(quoteId);
        return quoteId;
    }

    /// The session's own quote named by its QuoteID.
    ///
    /// @param sessionId the dealer's session
    /// @param dealerQuoteId its QuoteID
    /// @return the quote, or `null` if the session has no such quote
    public @Nullable Quote dealerQuote(final int sessionId, final String dealerQuoteId) {
        Map<String, Long> own = dealerQuotes.get(sessionId);
        Long quoteId = own != null ? own.get(dealerQuoteId) : null;
        return quoteId != null ? quotes.get(quoteId) : null;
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
    /// @param quoteRespId its QuoteRespID
    /// @param rfqId the RFQ it responds on, with which it is forgotten
    /// @return `false` if the session has used it already (as a QuoteRespID or a QuoteID)
    public boolean claimQuoteRespId(final int sessionId, final String quoteRespId, final long rfqId) {
        if (!claim(sessionId, quoteRespId)) {
            return false;
        }
        responsesByRfq.computeIfAbsent(rfqId, k -> new ArrayList<>()).add(quoteRespId);
        return true;
    }

    /// T-0302: records the QuoteRespID of the requester's hit on an RFQ.
    ///
    /// @param rfqId the RFQ
    /// @param quoteRespId the hit's QuoteRespID
    public void recordHit(final long rfqId, final String quoteRespId) {
        if (rfqs.containsKey(rfqId)) {
            hits.put(rfqId, quoteRespId);
        }
    }

    /// T-0302: the QuoteRespID of the requester's last hit on an RFQ.
    ///
    /// @param rfqId the RFQ
    /// @return the QuoteRespID, or `null`
    public @Nullable String hit(final long rfqId) {
        return hits.get(rfqId);
    }

    /// Whether the session has sent this id as a QuoteID or a QuoteRespID, so that it may not
    /// be used as a ClOrdID (one id space per session).
    ///
    /// @param sessionId the session
    /// @param id the id
    /// @return `true` if the session has used it in RFQ
    public boolean isUsed(final int sessionId, final String id) {
        Set<String> used = usedIds.get(sessionId);
        return used != null && used.contains(id);
    }

    private boolean claim(final int sessionId, final String id) {
        return usedIds.computeIfAbsent(sessionId, k -> new HashSet<>()).add(id);
    }

    private void forget(final @Nullable Long rfqId) {
        if (rfqId == null) {
            return;
        }
        Rfq rfq = rfqs.remove(rfqId);
        hits.remove(rfqId);
        List<String> responses = responsesByRfq.remove(rfqId);
        if (rfq != null) {
            Map<String, Long> own = requesterRfqs.get(rfq.requesterSessionId());
            if (own != null) {
                own.remove(rfq.quoteReqId());
            }
            Set<String> used = usedIds.get(rfq.requesterSessionId());
            if (used != null && responses != null) {
                responses.forEach(used::remove);
            }
        }
        for (Long quoteId : quotesByRfq.getOrDefault(rfqId, List.of())) {
            Quote q = quotes.remove(quoteId);
            if (q == null) {
                continue;
            }
            Map<String, Long> own = dealerQuotes.get(q.dealerSessionId());
            if (own != null) {
                own.remove(q.dealerQuoteId());
            }
            Set<String> used = usedIds.get(q.dealerSessionId());
            if (used != null) {
                used.remove(q.dealerQuoteId());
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
