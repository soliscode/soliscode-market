/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0511 (ADR 054) — the texts of the ids that clients and operators see, made from the identity
/// of a matching shard's output record so that a log that is emptied or restored never gives one
/// again.
///
/// Both are written in the URL-safe 64-character alphabet (`A`–`Z`, `a`–`z`, `0`–`9`, `-`, `_`),
/// six bits a character, most significant first:
///
/// - **An `ExecID`** is 20 characters: 10 for the low 60 bits of the log incarnation, then 10 for
///   the shard (4 bits) and the record's number in the shard's output (56 bits). The same record
///   gives the same `ExecID` in every process and after every restart.
/// - **A trade id** is 22 characters: 11 for the log incarnation and 11 for the trade's 64-bit
///   number (the fill id), each as an unsigned number. Two are equal only if both parts are.
///
/// Thread safety: static methods. A call that returns a `String` allocates the string and nothing
/// else; the `put` methods allocate nothing.
public final class VenueIds {

    /// The length of an `ExecID` made from a record's identity.
    public static final int EXEC_ID_LENGTH = 20;
    /// The length of a trade id's text.
    public static final int TRADE_ID_LENGTH = 22;

    /// How many shard numbers a trade's number can name: the matching shards, and RFQ's.
    public static final int TRADE_SHARDS = 16;

    private static final byte[] ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".getBytes(
                    java.nio.charset.StandardCharsets.US_ASCII);
    private static final int BITS = 6;
    private static final int HALF_EXEC_ID = 10;
    private static final int HALF_TRADE_ID = 11;
    private static final long SIXTY_BITS = (1L << 60) - 1;
    private static final int RECORD_BITS = 56;
    private static final long RECORD_MASK = (1L << RECORD_BITS) - 1;
    private static final int SHARD_MASK = 0xF;
    private static final int TRADE_SHARD_SHIFT = 59;
    /// Each thread's buffer for a text on its way to a `String`: the string is the one allocation.
    private static final ThreadLocal<byte[]> SCRATCH = ThreadLocal.withInitial(() -> new byte[TRADE_ID_LENGTH]);

    private VenueIds() {
    }

    /// The `ExecID` of the report of one output record.
    ///
    /// @param logIncarnation the incarnation of the shard's log
    /// @param shard the shard, 0 to 15
    /// @param recordNumber the record's number in the shard's output, below 2^56
    /// @return the `ExecID`, [#EXEC_ID_LENGTH] characters
    public static String execId(final long logIncarnation, final int shard, final long recordNumber) {
        byte[] text = SCRATCH.get();
        putExecId(text, 0, logIncarnation, shard, recordNumber);
        return ascii(text, EXEC_ID_LENGTH);
    }

    /// Writes the `ExecID` of the report of one output record.
    ///
    /// @param target where to write
    /// @param offset the first byte to write
    /// @param logIncarnation the incarnation of the shard's log
    /// @param shard the shard, 0 to 15
    /// @param recordNumber the record's number in the shard's output, below 2^56
    /// @return the bytes written, [#EXEC_ID_LENGTH]
    public static int putExecId(final byte[] target, final int offset, final long logIncarnation, final int shard,
            final long recordNumber) {
        put(target, offset, logIncarnation & SIXTY_BITS, HALF_EXEC_ID);
        long shardAndRecord = ((long) (shard & SHARD_MASK) << RECORD_BITS) | (recordNumber & RECORD_MASK);
        put(target, offset + HALF_EXEC_ID, shardAndRecord, HALF_EXEC_ID);
        return EXEC_ID_LENGTH;
    }

    /// The text of a trade's id.
    ///
    /// @param logIncarnation the incarnation of the log of the shard that made the trade
    /// @param tradeNumber the trade's 64-bit number (its fill id)
    /// @return the trade id, [#TRADE_ID_LENGTH] characters
    public static String tradeId(final long logIncarnation, final long tradeNumber) {
        byte[] text = SCRATCH.get();
        putTradeId(text, 0, logIncarnation, tradeNumber);
        return ascii(text, TRADE_ID_LENGTH);
    }

    /// Writes the text of a trade's id.
    ///
    /// @param target where to write
    /// @param offset the first byte to write
    /// @param logIncarnation the incarnation of the log of the shard that made the trade
    /// @param tradeNumber the trade's 64-bit number (its fill id)
    /// @return the bytes written, [#TRADE_ID_LENGTH]
    public static int putTradeId(final byte[] target, final int offset, final long logIncarnation,
            final long tradeNumber) {
        put(target, offset, logIncarnation, HALF_TRADE_ID);
        put(target, offset + HALF_TRADE_ID, tradeNumber, HALF_TRADE_ID);
        return TRADE_ID_LENGTH;
    }

    /// The shard that made a trade, from the trade's number (a fill id: the shard is in the four
    /// bits below its sign). 15 is RFQ's.
    ///
    /// @param tradeNumber the trade's 64-bit number
    /// @return the shard, 0 to 15
    public static int shardOfTrade(final long tradeNumber) {
        return (int) (tradeNumber >>> TRADE_SHARD_SHIFT) & SHARD_MASK;
    }

    /// Writes the low `characters * 6` bits of `value`, most significant first. With 11 characters
    /// the first holds the top 4 bits of the 64.
    private static void put(final byte[] target, final int offset, final long value, final int characters) {
        long rest = value;
        for (int i = characters - 1; i >= 0; i--) {
            target[offset + i] = ALPHABET[(int) (rest & (ALPHABET.length - 1))];
            rest >>>= BITS;
        }
    }

    private static String ascii(final byte[] text, final int length) {
        return new String(text, 0, length, java.nio.charset.StandardCharsets.ISO_8859_1);
    }
}
