/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import io.aeron.ExclusivePublication;

/// T-0533 (ADR 041, "The output on disk") — who owns the publication of a member's output
/// recording: the member's recorder thread or its service thread, one at a time.
///
/// One atomic state says who. The recorder writes to the publication only in [#RECORDER], and the
/// service offers to it only in [#SERVICE]. The recorder offers it with the number of the next
/// record that the recording needs ([#offer]); the service takes it ([#OFFERED] to [#SERVICE]),
/// declines it ([#DECLINED]: its ring no longer holds that record, or cannot compare the
/// recording's last record) or refuses the recording ([#REFUSED]: its last record is not one that
/// this log made). The service gives it back when its ring is overrun, or when the recorder asks
/// ([#ASKED_BACK]). Each move is a volatile write or a compare-and-set, which also makes the plain
/// fields here, and the publication's own, visible to the thread that reads the state next.
///
/// Thread safety: the fields that a state hands over are written before the state that hands them
/// over, by the side that owns them then, and read by the other side only after it has read that
/// state.
final class RecordingHandover {

    /// The recorder owns the publication (or there is none yet).
    static final int RECORDER = 0;
    /// The recorder offers it to the service.
    static final int OFFERED = 1;
    /// The service owns it.
    static final int SERVICE = 2;
    /// The service declined the offer; the recorder owns it again.
    static final int DECLINED = 3;
    /// The recorder asks the service to give it back.
    static final int ASKED_BACK = 4;
    /// The service refused the recording: it holds a record that this log did not make.
    static final int REFUSED = 5;

    private final AtomicInteger owner = new AtomicInteger(RECORDER);
    private final UnsafeBuffer tail;

    private @Nullable ExclusivePublication publication;
    private long next;
    private boolean verified;
    private int tailLength;
    private long returnedNext;
    private @Nullable String refusal;
    private volatile long recordedThrough;
    private volatile long offeredPosition;
    private volatile long stalledOffers;

    /// Creates the handover.
    ///
    /// @param longestRecord T-0614 (ADR 066, section 3): the service's longest record, the size of the
    ///        tail it keeps
    RecordingHandover(final int longestRecord) {
        this.tail = new UnsafeBuffer(new byte[longestRecord]);
    }

    /// The state.
    ///
    /// @return one of the constants
    int state() {
        return owner.get();
    }

    /// The recorder offers the publication to the service. Only from [#RECORDER]: an offer never
    /// overwrites a state in which the service owns the publication, or has been asked for it.
    ///
    /// @param publicationArg the recording's publication
    /// @param nextArg the number of the next record that the recording needs
    /// @param lastRecord the recording's last record, to compare with the log's; `null` if the
    ///        recorder knows that this log made it (the filler wrote it, or the recording is empty)
    /// @param lastOffset where it starts
    /// @param lastLength its length
    /// @throws IllegalStateException if the recorder does not own the publication
    void offer(final ExclusivePublication publicationArg, final long nextArg, final @Nullable DirectBuffer lastRecord,
            final int lastOffset, final int lastLength) {
        this.publication = publicationArg;
        this.next = nextArg;
        this.verified = lastRecord == null;
        this.tailLength = lastRecord == null ? 0 : lastLength;
        if (lastRecord != null) {
            tail.putBytes(0, lastRecord, lastOffset, lastLength);
        }
        if (!owner.compareAndSet(RECORDER, OFFERED)) {
            throw new IllegalStateException("the recorder does not own the recording's publication (state "
                    + owner.get() + ")");
        }
    }

    /// The recorder takes an offer back, or asks the service for the publication.
    ///
    /// @return whether the recorder owns the publication now; if not, it waits for [#RECORDER]
    boolean askBack() {
        if (owner.compareAndSet(OFFERED, RECORDER)) {
            return true;
        }
        owner.compareAndSet(SERVICE, ASKED_BACK);
        int state = owner.get();
        return state == RECORDER || state == DECLINED || state == REFUSED;
    }

    /// The recorder has seen that the service declined.
    void declineSeen() {
        owner.compareAndSet(DECLINED, RECORDER);
    }

    /// The service takes the offer.
    ///
    /// @return whether it owns the publication now
    boolean take() {
        return owner.compareAndSet(OFFERED, SERVICE);
    }

    /// The service declines the offer.
    void decline() {
        owner.compareAndSet(OFFERED, DECLINED);
    }

    /// The service refuses the recording.
    ///
    /// @param reason why, for the member's error
    void refuse(final String reason) {
        this.refusal = reason;
        owner.set(REFUSED);
    }

    /// The service gives the publication back.
    ///
    /// @param nextArg the number of the next record that the recording needs
    void giveBack(final long nextArg) {
        this.returnedNext = nextArg;
        owner.set(RECORDER);
    }

    /// The publication on offer; read by the service after [#OFFERED].
    ///
    /// @return the publication
    ExclusivePublication publication() {
        ExclusivePublication offered = publication;
        if (offered == null) {
            throw new IllegalStateException("no publication on offer");
        }
        return offered;
    }

    /// The number of the next record that the recording needs, as offered.
    ///
    /// @return the number
    long next() {
        return next;
    }

    /// Whether the recorder knows that this log made the recording's last record.
    ///
    /// @return whether there is nothing to compare
    boolean verified() {
        return verified;
    }

    /// The recording's last record, when it is to be compared.
    ///
    /// @return the record, from offset 0
    DirectBuffer tail() {
        return tail;
    }

    /// The length of [#tail].
    ///
    /// @return the length
    int tailLength() {
        return tailLength;
    }

    /// The number that the service gave back with; read by the recorder after [#RECORDER].
    ///
    /// @return the number of the next record that the recording needs
    long returnedNext() {
        return returnedNext;
    }

    /// Why the service refused; read after [#REFUSED].
    ///
    /// @return the reason
    String refusal() {
        String reason = refusal;
        return reason == null ? "" : reason;
    }

    /// The service reports, between entries, how far it has written.
    ///
    /// @param through the number of the last record given to the publication
    /// @param position the publication's position after it
    void progress(final long through, final long position) {
        if (recordedThrough != through) {
            recordedThrough = through;
            offeredPosition = position;
        }
    }

    /// The last record that the service gave to the publication, as last reported.
    ///
    /// @return the record's number, 0 before any
    long recordedThrough() {
        return recordedThrough;
    }

    /// The publication's position after that record.
    ///
    /// @return the position
    long offeredPosition() {
        return offeredPosition;
    }

    /// Counts an offer that the publication did not take.
    void stalled() {
        long stalled = stalledOffers + 1; // one writer, the service thread
        stalledOffers = stalled;
    }

    /// Offers that the publication did not take; the service offered them again from its ring.
    ///
    /// @return the count
    long stalledOffers() {
        return stalledOffers;
    }
}
