/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;


/// A FIXP session's outbound application messages (Feature 042 design §3.4): numbered from 1 in
/// the order they are appended, kept for retransmission up to the retention, and the only source of
/// the bytes a connection writes (RTX-1, RTX-4).
///
/// - **Retention.** A store keeps at most [#indexCapacity] messages and [#dataCapacity] bytes, and
///   evicts the oldest first to make room. A message evicted before any connection wrote it (each
///   message's own mark, [#isWritten]) is a report the client never got: it is counted ([#evictedUnsent]) and
///   given to the store's [FixpEvictionListener], which logs it (WARN).
/// - **Journal positions (RTX-6).** A message from matching's event journal is appended with its
///   shard and position, and the store keeps, per shard, the highest position it holds, so that a
///   restart's catch-up does not store an event twice ([#holds]). Positions are compared only within
///   one shard.
///
/// Thread safety: none. Every call is made under the owning FIXP session's lock.
public interface FixpMessageStore extends AutoCloseable {

    /// [#length] and [#read] of a number the store does not hold.
    int NOT_RETAINED = -1;

    /// Returns the number the next message appended will take.
    ///
    /// @return the next number, 1 for a new store
    long nextSeqNo();

    /// Returns the lowest number the store still holds; [#nextSeqNo] when it holds none.
    ///
    /// @return the first retained number
    long firstRetained();

    /// Returns the highest number up to which every message retained has been written by a
    /// connection (one evicted unwritten does not hold it back); 0 when none has.
    ///
    /// @return the highest written number
    long highestWritten();

    /// Records that a connection has written every number up to `seqNo`. A lower number than one
    /// recorded before changes nothing.
    ///
    /// @param seqNo the highest number written
    /// @throws IllegalArgumentException if `seqNo` has not been appended
    void markWritten(long seqNo);

    /// Records that a connection has written one message, whatever is written before it: a
    /// retransmission or a live write past an offline gap leaves the gap unwritten (T-0442), so that
    /// a supersession carries it and retention counts it if it is evicted. [#highestWritten] rises
    /// over every message now written in a row. A message no longer retained changes nothing.
    ///
    /// @param seqNo the number written
    /// @throws IllegalArgumentException if `seqNo` has not been appended
    void markMessageWritten(long seqNo);

    /// Returns whether a connection has written a message; for one no longer retained, whether it
    /// was at or below [#highestWritten].
    ///
    /// @param seqNo its number
    /// @return whether it has
    boolean isWritten(long seqNo);

    /// Appends a message under the next number, evicting the oldest to make room.
    ///
    /// @param buffer the message's bytes
    /// @param offset where they start
    /// @param length how many there are
    /// @param shard the journal shard it comes from, or [com.soliscode.market.session.OrderEntrySink#NO_SHARD]
    /// @param journalPosition its position in that journal, or
    ///     [com.soliscode.market.session.OrderEntrySink#NO_POSITION]
    /// @return the number it took
    /// @throws IllegalArgumentException if the message is longer than the store, or the shard is not
    ///     one of the store's
    long append(DirectBuffer buffer, int offset, int length, int shard, long journalPosition);

    /// Returns the length of a message.
    ///
    /// @param seqNo its number
    /// @return its length, or [#NOT_RETAINED]
    int length(long seqNo);

    /// Copies a message.
    ///
    /// @param seqNo its number
    /// @param destination where it is copied, with room for its [#length]
    /// @param offset where in `destination`
    /// @return its length, or [#NOT_RETAINED]
    int read(long seqNo, MutableDirectBuffer destination, int offset);

    /// Returns the journal shard a message was appended with.
    ///
    /// @param seqNo its number, one the store holds
    /// @return its shard, or [com.soliscode.market.session.OrderEntrySink#NO_SHARD]
    int shardOf(long seqNo);

    /// Returns the journal position a message was appended with.
    ///
    /// @param seqNo its number, one the store holds
    /// @return its position, or [com.soliscode.market.session.OrderEntrySink#NO_POSITION]
    long journalPositionOf(long seqNo);

    /// Returns the highest journal position the store has taken from a shard.
    ///
    /// @param shard the shard, from 0 to [#shardCount] less one
    /// @return the position, or [com.soliscode.market.session.OrderEntrySink#NO_POSITION] when none
    long journalPosition(int shard);

    /// Raises the highest journal position held for a shard, with no message: a superseding FIXP
    /// session takes the old one's positions, so that an event already stored is not stored again
    /// (design §3.6). A lower position than the one held changes nothing.
    ///
    /// @param shard the shard, from 0 to [#shardCount] less one
    /// @param journalPosition the position
    /// @throws IllegalArgumentException if the shard is not one of the store's
    void raiseJournalPosition(int shard, long journalPosition);

    /// Returns whether the store has taken a journal event already: one at or below the highest
    /// position it has taken from the event's shard.
    ///
    /// @param shard the event's shard, or [com.soliscode.market.session.OrderEntrySink#NO_SHARD], which the
    ///     store never holds
    /// @param journalPosition the event's position
    /// @return whether it does
    boolean holds(int shard, long journalPosition);

    /// Returns how many journal shards the store keeps a position for.
    ///
    /// @return the shard count
    int shardCount();

    /// Returns how many messages were evicted before any connection wrote them.
    ///
    /// @return the count
    long evictedUnsent();

    /// The end-of-day cut (design §3.5): evicts every message a connection has written. The numbers
    /// continue.
    void cutWritten();

    /// Returns the most messages the store keeps.
    ///
    /// @return the count
    long indexCapacity();

    /// Returns the most bytes of messages the store keeps, their record headers included.
    ///
    /// @return the bytes
    long dataCapacity();

    /// Releases the store. A mapped store's file stays, to be reopened.
    @Override
    void close();
}
