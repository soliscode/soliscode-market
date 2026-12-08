/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/// ADR 065 (T-0310, section 4): the RFQ engine's participants. A participant is its CompID, numbered the
/// first time a logon names it, in log order, from 1 (the RFQ participant number), which keys its RFQs,
/// quotes, ended records and every event's target. The session number stays the run's handle for a live
/// session, mapped to its participant from the session's logon; the facts the logon carried (firm, whether
/// it deals, account) are kept per participant.
///
/// Thread safety: the RFQ consumer thread only.
final class RfqParticipants {

    /// The facts a participant's latest logon carried.
    ///
    /// @param firmId its firm, 0 for none
    /// @param deals whether it may be invited as a dealer (its firm deals)
    /// @param accountId its account, 0 for none
    record Facts(int firmId, boolean deals, int accountId) {
        static final Facts NONE = new Facts(0, false, 0);
    }

    private final Map<String, Integer> byCompId = new HashMap<>();
    private final List<String> compIds = new ArrayList<>();
    private final List<Facts> facts = new ArrayList<>();
    private final Map<Integer, Integer> participantBySession = new HashMap<>();
    private final Map<Integer, Integer> sessionByParticipant = new HashMap<>();

    /// The participant number of `compId`, numbering it now when no logon named it before.
    ///
    /// @param compId the CompID
    /// @return its number, from 1
    int number(final String compId) {
        Integer known = byCompId.get(compId);
        if (known != null) {
            return known;
        }
        compIds.add(compId);
        facts.add(Facts.NONE);
        int number = compIds.size();
        byCompId.put(compId, number);
        return number;
    }

    /// The number of `compId`, or 0 when no logon has named it.
    ///
    /// @param compId the CompID
    /// @return its number, or 0
    int numberOf(final String compId) {
        Integer known = byCompId.get(compId);
        return known != null ? known : 0;
    }

    /// How many participants are numbered.
    ///
    /// @return the count
    int count() {
        return compIds.size();
    }

    /// The CompID of a participant.
    ///
    /// @param participant its number
    /// @return the CompID, or empty for an unknown number
    String compIdOf(final int participant) {
        return participant >= 1 && participant <= compIds.size() ? compIds.get(participant - 1) : "";
    }

    /// A session logged on as `participant`, with the facts its logon carried.
    ///
    /// @param session the session number
    /// @param participant the participant
    /// @param participantFacts its facts
    void logon(final int session, final int participant, final Facts participantFacts) {
        Integer previous = participantBySession.put(session, participant);
        if (previous != null && previous != participant) {
            sessionByParticipant.remove(previous, session);
        }
        sessionByParticipant.put(participant, session);
        facts.set(participant - 1, participantFacts);
    }

    /// A session logged off.
    ///
    /// @param session the session number
    /// @return its participant, or 0 when the session was not logged on
    int logoff(final int session) {
        Integer participant = participantBySession.remove(session);
        if (participant == null) {
            return 0;
        }
        sessionByParticipant.remove(participant, session);
        return participant;
    }

    /// The participant a live session is, or 0.
    ///
    /// @param session the session number
    /// @return its participant, or 0
    int participantOf(final int session) {
        Integer participant = participantBySession.get(session);
        return participant != null ? participant : 0;
    }

    /// The live session of a participant, or 0 when it has none.
    ///
    /// @param participant its number
    /// @return the session, or 0
    int sessionOf(final int participant) {
        Integer session = sessionByParticipant.get(participant);
        return session != null ? session : 0;
    }

    /// The facts a participant's latest logon carried.
    ///
    /// @param participant its number
    /// @return its facts, [Facts#NONE] for an unknown number
    Facts factsOf(final int participant) {
        return participant >= 1 && participant <= facts.size() ? facts.get(participant - 1) : Facts.NONE;
    }

    /// ADR 065 (section 5): the start command clears what belongs to the run before: its sessions.
    void clearSessions() {
        participantBySession.clear();
        sessionByParticipant.clear();
    }

    /// The live sessions, for a digest of the state; for tests.
    ///
    /// @return session number to participant
    Map<Integer, Integer> sessions() {
        return Map.copyOf(participantBySession);
    }

    /// ADR 065 (T-0310): the participants in number order with their facts, and the live sessions; the tests'
    /// replay check compares it.
    @Override
    public String toString() {
        return "participants=" + compIds + " facts=" + facts + " sessions=" + new TreeMap<>(participantBySession)
            + " bySession=" + new TreeMap<>(sessionByParticipant);
    }

    /// ADR 066 (T-0614, section 5): the live sessions on a producer ([#producerOf]), in
    /// session order.
    ///
    /// @param producer the producer
    /// @return the sessions
    int[] sessionsOn(final int producer) {
        return new TreeMap<>(participantBySession).keySet().stream().mapToInt(Integer::intValue)
            .filter(s -> producerOf(s) == producer).toArray();
    }

    /// ADR 066 (T-0614, section 4): writes the participants in number order with their facts, and the
    /// sessions both ways, in key order.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putInt(compIds.size());
        for (int i = 0; i < compIds.size(); i++) {
            out.putString(compIds.get(i));
            Facts f = facts.get(i);
            out.putInt(f.firmId());
            out.putBoolean(f.deals());
            out.putInt(f.accountId());
        }
        writeMap(out, participantBySession);
        writeMap(out, sessionByParticipant);
    }

    private static void writeMap(final SnapshotOut out, final Map<Integer, Integer> map) {
        out.putInt(map.size());
        new TreeMap<>(map).forEach((k, v) -> {
            out.putInt(k);
            out.putInt(v);
        });
    }

    /// ADR 066: reads what [#write] wrote.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        byCompId.clear();
        compIds.clear();
        facts.clear();
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            String compId = in.getString();
            compIds.add(compId);
            byCompId.put(compId, i + 1);
            facts.add(new Facts(in.getInt(), in.getBoolean(), in.getInt()));
        }
        readMap(in, participantBySession);
        readMap(in, sessionByParticipant);
    }

    private static void readMap(final SnapshotIn in, final Map<Integer, Integer> map) {
        map.clear();
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            map.put(in.getInt(), in.getInt());
        }
    }

    /// T-0614 (ADR 066, section 5): a session's producer. On a matching cluster a session is
    /// `(producer << 16) | local number` (ADR 057); off one (the application's Topologies B and C, one gateway) a
    /// session has no producer in it and is gateway 1's.
    ///
    /// @param session the session
    /// @return its producer
    static int producerOf(final int session) {
        int producer = session >>> 16;
        return producer == 0 ? 1 : producer;
    }
}
