/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;

/// T-0363, ADR 048: what a participant's disconnects (and a start's END) ended, kept for its QuoteStatusRequests
/// while the RFQ is among the remembered RFQs, by participant number; each journaled as it is kept.
///
/// Thread safety: the RFQ consumer thread only.
final class RfqEndedRecords {

    /// An RFQ (`quoteId` 0) or a quote that a participant's disconnect ended.
    ///
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote withdrawn, or 0 for the RFQ
    /// @param instrumentId the instrument
    /// @param dealer whether the participant was the RFQ's dealer rather than its requester
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param bidSize the size stated at the quote's bid, or 0 (T-0358: each side's own)
    /// @param offerSize the size stated at its offer, or 0
    /// @param text why it ended
    record Ended(long rfqId, long quoteId, int instrumentId, boolean dealer, long bid, long offer,
                 long bidSize, long offerSize, String text) { }

    private final Map<Integer, ArrayDeque<Ended>> byParticipant = new TreeMap<>();
    private final RfqEventPublisher publisher;

    /// Creates the records.
    ///
    /// @param publisherArg journals each record kept
    RfqEndedRecords(final RfqEventPublisher publisherArg) {
        this.publisher = publisherArg;
    }

    /// Keeps what ended for the participant, and journals it.
    ///
    /// @param participantId the participant, 0 for none (nothing kept)
    /// @param e what ended
    /// @param floor the highest RFQ id no longer remembered
    void remember(final int participantId, final Ended e, final long floor) {
        ArrayDeque<Ended> ended = of(participantId, floor);
        if (ended == null) {
            return;
        }
        ended.addLast(e);
        publisher.publishEndedRecord(participantId, e.rfqId(), e.quoteId(), e.instrumentId(), e.dealer(),
            e.bid(), e.offer(), e.bidSize(), e.offerSize(), e.text());
    }

    /// What the participant's disconnects ended and the venue still remembers, created when absent; `null`
    /// for an unknown participant (0).
    private @Nullable ArrayDeque<Ended> of(final int participantId, final long floor) {
        if (participantId == 0) {
            return null;
        }
        ArrayDeque<Ended> ended = byParticipant.computeIfAbsent(participantId, k -> new ArrayDeque<>());
        ended.removeIf(e -> e.rfqId() <= floor);
        return ended;
    }

    /// The participant's records, once empty, are dropped (its session went down).
    ///
    /// @param participantId the participant
    void dropIfEmpty(final int participantId) {
        ArrayDeque<Ended> ended = byParticipant.get(participantId);
        if (ended != null && ended.isEmpty()) {
            byParticipant.remove(participantId);
        }
    }

    /// The reports (QuoteStatus 6) of the participant's RFQs and quotes a disconnect ended.
    ///
    /// @param command the status request
    /// @param participant the participant
    /// @param rfq the RFQ named, or 0
    /// @param quote the quote named, or 0
    /// @param ref the request's reference
    /// @param floor the highest RFQ id no longer remembered
    /// @return how many reports were published
    int report(final RfqCommand command, final int participant, final long rfq, final long quote, final long ref,
               final long floor) {
        ArrayDeque<Ended> ended = byParticipant.containsKey(participant) ? of(participant, floor) : null;
        if (ended == null) {
            return 0;
        }
        int instrument = command.instrumentId();
        int reports = 0;
        for (final Ended e : ended) {
            if ((instrument == 0 || e.instrumentId() == instrument)
                    && (rfq == 0 || e.rfqId() == rfq || isLineOf(command, e.rfqId()))
                    && (quote == 0 || e.quoteId() == quote)) {
                publisher.publishStatusReport(participant, e.rfqId(), e.quoteId(), e.instrumentId(),
                    RfqEventPublisher.QS_REMOVED_FROM_MARKET, e.bid(), e.offer(), e.bidSize(), e.offerSize(), 0L,
                    e.text(), ref, 0, 0L, 0);
                reports++;
            }
        }
        return reports;
    }

    private static boolean isLineOf(final RfqCommand command, final long rfqId) {
        for (int i = 0; i < command.lineCount(); i++) {
            if (command.lineRfqId(i) == rfqId) {
                return true;
            }
        }
        return false;
    }

    /// ADR 066 (T-0614, section 4): writes every record, by participant, each participant's in order.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putInt(byParticipant.size());
        byParticipant.forEach((participant, ended) -> {
            out.putInt(participant);
            out.putInt(ended.size());
            for (final Ended e : ended) {
                out.putLong(e.rfqId());
                out.putLong(e.quoteId());
                out.putInt(e.instrumentId());
                out.putBoolean(e.dealer());
                out.putLong(e.bid());
                out.putLong(e.offer());
                out.putLong(e.bidSize());
                out.putLong(e.offerSize());
                out.putString(e.text());
            }
        });
    }

    /// ADR 066: reads what [#write] wrote.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        byParticipant.clear();
        int participants = in.getInt();
        for (int i = 0; i < participants; i++) {
            ArrayDeque<Ended> ended = new ArrayDeque<>();
            byParticipant.put(in.getInt(), ended);
            int n = in.getInt();
            for (int k = 0; k < n; k++) {
                ended.addLast(new Ended(in.getLong(), in.getLong(), in.getInt(), in.getBoolean(), in.getLong(),
                    in.getLong(), in.getLong(), in.getLong(), in.getString()));
            }
        }
    }

    /// Every record kept, by participant; the state digest's.
    @Override
    public String toString() {
        return byParticipant.toString();
    }
}
