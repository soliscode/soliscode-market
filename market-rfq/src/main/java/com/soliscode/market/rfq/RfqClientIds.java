/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

/// ADR 065 (T-0310, section 4): the clients' own ids the engine has seen, with today's scopes: a
/// `QuoteReqID` and a `QuoteRespID` for each session (a new logon starts afresh, ADR 048 section 4), a
/// dealer's `QuoteID` for each participant (T-0353), the QuoteIDs and QuoteRespIDs one id space; each kept
/// with its RFQ, and forgotten once the RFQ is no longer among the remembered RFQs. The ids are also indexed by
/// their RFQ, since a dealer may quote (and a requester respond on) a newer RFQ before an older one.
///
/// Thread safety: the RFQ consumer thread only.
final class RfqClientIds {

    /// A dealer's quote, by its own QuoteID.
    ///
    /// @param rfqId the RFQ quoted on
    /// @param quoteId the venue's id for the quote
    record DealerQuote(long rfqId, long quoteId) { }

    private final Map<Integer, LinkedHashMap<String, Long>> quoteReqIds = new HashMap<>();
    private final Map<Integer, LinkedHashMap<String, Long>> quoteRespIds = new HashMap<>();
    private final Map<Integer, LinkedHashMap<String, DealerQuote>> quoteIds = new HashMap<>();
    /// Every id kept, by the RFQ it is kept with, in RFQ id order, so that forgetting walks only what goes.
    private final TreeMap<Long, List<Claim>> byRfq = new TreeMap<>();

    /// An id kept: its scope (0 QuoteReqID, 1 QuoteRespID, 2 QuoteID), its session or participant, the id.
    private record Claim(int scope, int owner, String id) { }

    /// Whether the session has sent this QuoteReqID.
    ///
    /// @param session the session
    /// @param id the QuoteReqID
    /// @return `true` when used
    boolean quoteReqIdUsed(final int session, final String id) {
        Map<String, Long> ids = quoteReqIds.get(session);
        return ids != null && ids.containsKey(id);
    }

    /// Keeps the session's QuoteReqID with the RFQ (or list) it opened.
    ///
    /// @param session the session
    /// @param id the QuoteReqID
    /// @param rfqId the RFQ or list id
    void claimQuoteReqId(final int session, final String id, final long rfqId) {
        quoteReqIds.computeIfAbsent(session, k -> new LinkedHashMap<>()).put(id, rfqId);
        index(rfqId, new Claim(0, session, id));
    }

    /// Whether the session has sent this id as a QuoteRespID, or its participant as a QuoteID.
    ///
    /// @param session the session
    /// @param participant its participant
    /// @param id the QuoteRespID
    /// @return `true` when used
    boolean quoteRespIdUsed(final int session, final int participant, final String id) {
        Map<String, Long> ids = quoteRespIds.get(session);
        Map<String, DealerQuote> quotes = quoteIds.get(participant);
        return (ids != null && ids.containsKey(id)) || (quotes != null && quotes.containsKey(id));
    }

    /// Keeps the session's QuoteRespID with the RFQ it responded on.
    ///
    /// @param session the session
    /// @param id the QuoteRespID
    /// @param rfqId the RFQ
    void claimQuoteRespId(final int session, final String id, final long rfqId) {
        quoteRespIds.computeIfAbsent(session, k -> new LinkedHashMap<>()).put(id, rfqId);
        index(rfqId, new Claim(1, session, id));
    }

    /// Whether the participant has sent this QuoteID, or the session this id as a QuoteRespID.
    ///
    /// @param participant the dealer
    /// @param session its session
    /// @param id the QuoteID
    /// @return `true` when used
    boolean quoteIdUsed(final int participant, final int session, final String id) {
        Map<String, DealerQuote> quotes = quoteIds.get(participant);
        Map<String, Long> ids = quoteRespIds.get(session);
        return (quotes != null && quotes.containsKey(id)) || (ids != null && ids.containsKey(id));
    }

    /// Keeps the dealer's QuoteID with its quote.
    ///
    /// @param participant the dealer
    /// @param id its QuoteID
    /// @param rfqId the RFQ quoted on
    /// @param quoteId the venue's id for the quote
    void claimQuoteId(final int participant, final String id, final long rfqId, final long quoteId) {
        quoteIds.computeIfAbsent(participant, k -> new LinkedHashMap<>()).put(id, new DealerQuote(rfqId, quoteId));
        index(rfqId, new Claim(2, participant, id));
    }

    private void index(final long rfqId, final Claim claim) {
        byRfq.computeIfAbsent(rfqId, k -> new ArrayList<>(2)).add(claim);
    }

    /// The dealer's quote its own QuoteID names, on this logon or an earlier one.
    ///
    /// @param participant the dealer
    /// @param id its QuoteID
    /// @return the quote, or `null`
    @Nullable DealerQuote quote(final int participant, final String id) {
        Map<String, DealerQuote> quotes = quoteIds.get(participant);
        return quotes != null ? quotes.get(id) : null;
    }

    /// The session logged off: its QuoteReqIDs and QuoteRespIDs are forgotten (a new logon starts afresh).
    ///
    /// @param session the session
    void forgetSession(final int session) {
        quoteReqIds.remove(session);
        quoteRespIds.remove(session);
    }

    /// ADR 065 (section 5): the start command clears the run before's sessions.
    void clearSessions() {
        quoteReqIds.clear();
        quoteRespIds.clear();
    }

    /// Forgets every id kept with an RFQ at or below `floor` (no longer remembered), whatever the order the ids
    /// were sent in. An id claimed again since (a new logon's) with a later RFQ is kept.
    ///
    /// @param floor the highest RFQ id forgotten
    void forgetUpTo(final long floor) {
        for (Map.Entry<Long, List<Claim>> e = byRfq.firstEntry(); e != null && e.getKey() <= floor;
                e = byRfq.firstEntry()) {
            byRfq.pollFirstEntry();
            long rfqId = e.getKey();
            for (final Claim c : e.getValue()) {
                if (c.scope() == 2) {
                    Map<String, DealerQuote> quotes = quoteIds.get(c.owner());
                    if (quotes != null) {
                        quotes.computeIfPresent(c.id(), (k, q) -> q.rfqId() == rfqId ? null : q);
                    }
                } else {
                    Map<String, Long> ids = (c.scope() == 0 ? quoteReqIds : quoteRespIds).get(c.owner());
                    if (ids != null) {
                        ids.remove(c.id(), rfqId);
                    }
                }
            }
        }
    }

    /// How many ids are kept, for a digest of the state; for tests.
    ///
    /// @return the count
    int size() {
        int n = 0;
        for (final Map<String, Long> ids : quoteReqIds.values()) {
            n += ids.size();
        }
        for (final Map<String, Long> ids : quoteRespIds.values()) {
            n += ids.size();
        }
        for (final Map<String, DealerQuote> quotes : quoteIds.values()) {
            n += quotes.size();
        }
        return n;
    }

    /// ADR 065 (T-0310): every client id kept, by scope; the tests' replay check compares it.
    @Override
    public String toString() {
        return "quoteReqIds=" + new TreeMap<>(quoteReqIds) + " quoteRespIds=" + new TreeMap<>(quoteRespIds)
            + " quoteIds=" + new TreeMap<>(quoteIds) + " byRfq=" + byRfq;
    }

    /// ADR 066 (T-0614, section 4): writes every id kept, by scope and owner in key order, each owner's ids in
    /// the order they were sent, then the index by RFQ.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        writeIds(out, 0);
        writeIds(out, 1);
        out.putInt(quoteIds.size());
        new TreeMap<>(quoteIds).forEach((owner, quotes) -> {
            out.putInt(owner);
            out.putInt(quotes.size());
            quotes.forEach((id, q) -> {
                out.putString(id);
                out.putLong(q.rfqId());
                out.putLong(q.quoteId());
            });
        });
        out.putInt(byRfq.size());
        byRfq.forEach((rfqId, claims) -> {
            out.putLong(rfqId);
            out.putInt(claims.size());
            for (final Claim c : claims) {
                out.putInt(c.scope());
                out.putInt(c.owner());
                out.putString(c.id());
            }
        });
    }

    /// Writes the QuoteReqIDs (`scope` 0) or QuoteRespIDs (1).
    private void writeIds(final SnapshotOut out, final int scope) {
        Map<Integer, LinkedHashMap<String, Long>> ids = scope == 0 ? quoteReqIds : quoteRespIds;
        out.putInt(ids.size());
        new TreeMap<>(ids).forEach((owner, map) -> {
            out.putInt(owner);
            out.putInt(map.size());
            map.forEach((id, rfqId) -> {
                out.putString(id);
                out.putLong(rfqId);
            });
        });
    }

    /// ADR 066: reads what [#write] wrote.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        readIds(in, 0);
        readIds(in, 1);
        quoteIds.clear();
        int owners = in.getInt();
        for (int i = 0; i < owners; i++) {
            LinkedHashMap<String, DealerQuote> quotes = new LinkedHashMap<>();
            quoteIds.put(in.getInt(), quotes);
            int n = in.getInt();
            for (int k = 0; k < n; k++) {
                String id = in.getString();
                quotes.put(id, new DealerQuote(in.getLong(), in.getLong()));
            }
        }
        byRfq.clear();
        int rfqs = in.getInt();
        for (int i = 0; i < rfqs; i++) {
            long rfqId = in.getLong();
            int n = in.getInt();
            List<Claim> claims = new ArrayList<>(Math.max(2, n));
            for (int k = 0; k < n; k++) {
                claims.add(new Claim(in.getInt(), in.getInt(), in.getString()));
            }
            byRfq.put(rfqId, claims);
        }
    }

    /// Reads the QuoteReqIDs (`scope` 0) or QuoteRespIDs (1).
    private void readIds(final SnapshotIn in, final int scope) {
        Map<Integer, LinkedHashMap<String, Long>> ids = scope == 0 ? quoteReqIds : quoteRespIds;
        ids.clear();
        int owners = in.getInt();
        for (int i = 0; i < owners; i++) {
            LinkedHashMap<String, Long> map = new LinkedHashMap<>();
            ids.put(in.getInt(), map);
            int n = in.getInt();
            for (int k = 0; k < n; k++) {
                String id = in.getString();
                map.put(id, in.getLong());
            }
        }
    }
}
