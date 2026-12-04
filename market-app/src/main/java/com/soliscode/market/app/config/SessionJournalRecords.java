/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

/// T-0269 (ADR 043) — the records of the session journal an active order-entry session process
/// writes for its spare: an Aeron stream recorded in the process's archive, which the spare
/// replays as it grows. Every record starts with its type (int) and the time it was written (epoch
/// milliseconds, long); then, little-endian, strings as a length (short) and ASCII bytes:
///
/// - [#START]: the writer's start time (long), and the same in seconds since the venue's origin (int;
///   until T-0543 the writer's producer epoch).
/// - [#SENT]: sequence number (int), sequence index (int), message type (long), venue CompID,
///   participant CompID, the message (length int, bytes).
/// - [#SEQUENCE]: the venue's session id (int), last sent (int), last received (int), sequence index
///   (int), venue CompID, participant CompID.
/// - [#PUT]: an order context ([com.soliscode.market.session.OrderContextCodec]).
/// - [#REMOVE]: order id (long).
/// - [#CL_ORD_ID]: order id (long), `ClOrdID`.
/// - [#ROUTED]: stream event id (long).
///
/// A [#SEQUENCE] record's last-received number counts only messages whose requests the matching
/// cluster has acknowledged: a spare that resumes from it asks again for any request that might not
/// have reached the cluster.
public final class SessionJournalRecords {

    /// The writer started (first record of a journal).
    public static final int START = 0;
    /// A message sent on an order-entry session.
    public static final int SENT = 1;
    /// A session's sequence numbers.
    public static final int SEQUENCE = 2;
    /// An order context stored.
    public static final int PUT = 3;
    /// An order context removed.
    public static final int REMOVE = 4;
    /// An order's new `ClOrdID`.
    public static final int CL_ORD_ID = 5;
    /// An event of the matching cluster's output streams reported, with every one before it.
    public static final int ROUTED = 6;
    /// T-0286: an order's terms after a confirmed replace, in the PUT body's layout.
    public static final int REPLACED = 7;
    /// T-0378: a cancel or cancel/replace request accepted for an order, in
    /// `PendingRequestCodec`'s layout. A spare of an older version skips it.
    public static final int REQUEST = 8;
    /// T-0378: an order's request ended: the order id and the request's `ClOrdID`.
    public static final int REQUEST_END = 9;

    /// Where the type is.
    public static final int TYPE_OFFSET = 0;
    /// Where the time is.
    public static final int TIME_OFFSET = 4;
    /// Where the body starts.
    public static final int BODY_OFFSET = 12;

    private SessionJournalRecords() {
    }

    /// The shard of a stream event id.
    ///
    /// @param streamEventId the id
    /// @return the shard index
    public static int shardOf(final long streamEventId) {
        return (int) (streamEventId >>> 48) - 1;
    }

    /// The record number of a stream event id.
    ///
    /// @param streamEventId the id
    /// @return the record number in its shard's output stream
    public static long recordOf(final long streamEventId) {
        return streamEventId & 0x0000_FFFF_FFFF_FFFFL;
    }
}
