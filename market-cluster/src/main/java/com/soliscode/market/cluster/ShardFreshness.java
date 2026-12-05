/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.concurrent.atomic.AtomicLongArray;

/// T-0584 (ADR 058, section 5) — a gateway's evidence of how far one shard's output has gone, on the
/// gateway's own monotonic clock, for the age of its copy of the published totals.
///
/// Two kinds, each kept by time in [#SLOTS] slots of one millisecond (the slot of a time is its
/// `System.nanoTime() / 1,000,000`), so that the memory does not grow with the rate:
///
/// - **Arrival:** for each slot, the highest record number of the shard's output that the gateway
///   read in it ([#arrived]).
/// - **Own entries:** for each slot, the last request number that the gateway sent to the shard in
///   it ([#sent]), and the record number named by the watermark-advancing acknowledgement that first
///   covered it ([#acknowledged]).
///
/// What leaves the window is folded into one summary of each kind. [#evidenceAfter] answers, for a
/// published place `P`: the earliest time at which the gateway has evidence that the shard was past
/// `P`.
///
/// Thread safety: [#arrived] from the thread that reads the output; [#sent] and [#acknowledged] from
/// threads that hold the transport's lock (one at a time); [#evidenceAfter] from any thread. Each
/// slot's fields are atomics; a reader that meets a slot being reused sees either its old or its
/// new contents, and a slot's start tells which: a slot whose start is not the time asked for is
/// treated as departed.
public final class ShardFreshness {

    /// How many slots of one millisecond are kept: about 4 s, four times the largest allowed age.
    public static final int SLOTS = 4096;
    /// No evidence: the shard is not known to be past the place.
    public static final long NONE = Long.MAX_VALUE;
    /// The place is older than the window: the copy is stale.
    public static final long STALE = Long.MIN_VALUE;

    private static final int MASK = SLOTS - 1;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long UNCOVERED = -1L;

    private final AtomicLongArray arrivalStart = new AtomicLongArray(SLOTS);
    private final AtomicLongArray arrivalHighest = new AtomicLongArray(SLOTS);
    private volatile long arrivalDeparted;

    private final AtomicLongArray sendStart = new AtomicLongArray(SLOTS);
    private final AtomicLongArray sendLast = new AtomicLongArray(SLOTS);
    private final AtomicLongArray sendCoveredRecord = new AtomicLongArray(SLOTS);
    /// The highest request that left the window, and the record of the ack that covered it (or
    /// [#UNCOVERED]).
    private volatile long sendDepartedRequest;
    private volatile long sendDepartedRecord;
    /// Every request up to this one is covered by a watermark-advancing acknowledgement.
    private volatile long coveredThrough;
    private volatile long coveredRecord;
    /// The millisecond of the oldest send slot that may not be covered yet, and of the newest send.
    private long uncoveredFrom;
    private long newestSend = Long.MIN_VALUE / 2;

    /// Creates empty evidence.
    public ShardFreshness() {
        for (int i = 0; i < SLOTS; i++) {
            arrivalStart.set(i, Long.MIN_VALUE);
            sendStart.set(i, Long.MIN_VALUE);
        }
    }

    /// The output's reader has read up to a record.
    ///
    /// @param recordNumber the highest record number read so far
    /// @param nowNanos the gateway's clock
    public void arrived(final long recordNumber, final long nowNanos) {
        long milli = nowNanos / NANOS_PER_MILLI;
        int slot = (int) (milli & MASK);
        long start = arrivalStart.get(slot);
        if (start != milli) {
            if (start != Long.MIN_VALUE) {
                arrivalDeparted = Math.max(arrivalDeparted, arrivalHighest.get(slot));
            }
            arrivalHighest.set(slot, recordNumber);
            arrivalStart.set(slot, milli);
        } else if (recordNumber > arrivalHighest.get(slot)) {
            arrivalHighest.set(slot, recordNumber);
        }
    }

    /// A request was sent to the shard. Under the transport's lock, where its number is given.
    ///
    /// @param request the request's number
    /// @param nowNanos the gateway's clock
    public void sent(final long request, final long nowNanos) {
        long milli = nowNanos / NANOS_PER_MILLI;
        int slot = (int) (milli & MASK);
        long start = sendStart.get(slot);
        if (start != milli) {
            if (start != Long.MIN_VALUE) {
                long departing = sendLast.get(slot);
                if (departing > sendDepartedRequest) {
                    sendDepartedRequest = departing;
                    sendDepartedRecord = departing <= coveredThrough ? coveredRecordOf(slot) : UNCOVERED;
                }
            }
            sendCoveredRecord.set(slot, UNCOVERED);
            sendLast.set(slot, request);
            sendStart.set(slot, milli);
            newestSend = milli;
        } else {
            sendLast.set(slot, request);
            if (sendCoveredRecord.get(slot) != UNCOVERED) {
                // The slot was covered, but this request is not yet: it is uncovered again, and the
                // next watermark-advancing acknowledgement walks it (with that one's, later, record).
                sendCoveredRecord.set(slot, UNCOVERED);
                uncoveredFrom = Math.min(uncoveredFrom, milli);
            }
        }
    }

    private long coveredRecordOf(final int slot) {
        long record = sendCoveredRecord.get(slot);
        return record == UNCOVERED ? coveredRecord : record;
    }

    /// The acknowledged watermark moved: every request up to `request` is covered, by an
    /// acknowledgement that names `recordNumber` as the shard's last output record. A `GAP` answer,
    /// which moves no watermark, must not be given here.
    ///
    /// @param request the new watermark
    /// @param recordNumber the record that the acknowledgement names
    public void acknowledged(final long request, final long recordNumber) {
        if (request <= coveredThrough) {
            return;
        }
        // Slots are filled in time order with rising request numbers: walk from the oldest slot not
        // yet covered, and stop at the first whose last request is after the watermark.
        long from = newestSend - MASK;
        if (uncoveredFrom < from) {
            // A stall longer than the window: slots before it that are still resident would never be walked.
            // One bounded pass stamps them with this acknowledgement's record, the first that covers them.
            coverResident(request, recordNumber);
        }
        long milli = Math.max(uncoveredFrom, from);
        while (milli <= newestSend) {
            int slot = (int) (milli & MASK);
            if (sendStart.get(slot) == milli) {
                if (sendLast.get(slot) > request) {
                    break;
                }
                if (sendCoveredRecord.get(slot) == UNCOVERED) {
                    sendCoveredRecord.set(slot, recordNumber);
                }
            }
            milli++;
        }
        uncoveredFrom = milli;
        if (sendDepartedRequest > coveredThrough && sendDepartedRequest <= request
                && sendDepartedRecord == UNCOVERED) {
            sendDepartedRecord = recordNumber;
        }
        coveredRecord = recordNumber;
        coveredThrough = request;
    }

    private void coverResident(final long request, final long recordNumber) {
        for (int slot = 0; slot < SLOTS; slot++) {
            if (sendStart.get(slot) != Long.MIN_VALUE && sendLast.get(slot) <= request
                    && sendCoveredRecord.get(slot) == UNCOVERED) {
                sendCoveredRecord.set(slot, recordNumber);
            }
        }
    }

    /// The earliest time, on the gateway's clock, at which the gateway has evidence that the shard
    /// was past a place.
    ///
    /// @param place the record number that a publication covers
    /// @param nowNanos the gateway's clock
    /// @return the time in nanoseconds; [#NONE] if there is no evidence (the shard is not known to
    ///         be past it); [#STALE] if the evidence has left the window
    public long evidenceAfter(final long place, final long nowNanos) {
        if (departedStale(place)) {
            return STALE;
        }
        long oldestMilli = nowNanos / NANOS_PER_MILLI - MASK;
        long through = coveredThrough;
        long earliest = NONE;
        for (int slot = 0; slot < SLOTS; slot++) {
            long arrival = arrivalEvidence(slot, place, oldestMilli);
            long send = sendEvidence(slot, place, oldestMilli, through);
            if (arrival == STALE || send == STALE) {
                return STALE;
            }
            earliest = Math.min(earliest, Math.min(arrival, send));
        }
        return earliest;
    }

    /// Whether what left the window says the shard was past a place that a publication has not reached.
    private boolean departedStale(final long place) {
        if (arrivalDeparted > place) {
            return true;
        }
        long departedRequest = sendDepartedRequest;
        if (departedRequest <= 0L) {
            return false;
        }
        long departedRecord = sendDepartedRecord;
        return departedRequest > coveredThrough || departedRecord == UNCOVERED || departedRecord > place;
    }

    /// An arrival slot's evidence: its start if a record after the place reached the gateway in it;
    /// [#STALE] if that slot is older than the window and not yet folded into the summary.
    private long arrivalEvidence(final int slot, final long place, final long oldestMilli) {
        long start = arrivalStart.get(slot);
        if (start == Long.MIN_VALUE || arrivalHighest.get(slot) <= place) {
            return NONE;
        }
        return start < oldestMilli ? STALE : start * NANOS_PER_MILLI;
    }

    /// A send slot's evidence: its start if a request of it is unanswered, or was answered past the
    /// place; past the window, [#STALE] in those cases (every resident slot that a watermark passed holds
    /// the record of the acknowledgement that first covered it: the walk, or [#coverResident]).
    private long sendEvidence(final int slot, final long place, final long oldestMilli, final long through) {
        long sentAt = sendStart.get(slot);
        if (sentAt == Long.MIN_VALUE) {
            return NONE;
        }
        long record = sendCoveredRecord.get(slot);
        if (sendLast.get(slot) <= through && record != UNCOVERED && record <= place) {
            return NONE;
        }
        return sentAt < oldestMilli ? STALE : sentAt * NANOS_PER_MILLI;
    }
}
