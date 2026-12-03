/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.Arrays;

/// T-0539 (ADR 055, section 4) — one client order's record: the order as its client sent it (the
/// client block of its log entry), with what the shard's output has reported of it since.
///
/// A record is named for good by the first output record of its entry: the shard and that
/// record's number. Thread safety: none; a replica's records belong to its one applying thread.
public final class OrderRecord {

    private final int shard;
    private final long firstRecordNumber;
    private final long incarnation;
    private final long commandNumber;
    private final int count;
    private final long logPosition;
    private final long orderId;
    private final int instrumentId;
    private final int producerId;
    private final int producerEpoch;
    private final String senderCompId;
    private final byte[] block;
    private final boolean suspended;
    private String clOrdId;
    private long openQuantity;
    private long doneQuantity;
    private boolean replaced;

    /// What a record is made from: the first output record of its entry, and the entry.
    ///
    /// @param shard the shard whose log holds the entry
    /// @param firstRecordNumber the number of the entry's first output record
    /// @param incarnation that record's incarnation
    /// @param commandNumber the entry's command number
    /// @param count that record's count within its entry
    /// @param logPosition where the entry ends in the log
    /// @param orderId the order's id
    /// @param instrumentId the order's instrument
    /// @param producerId the gateway that sent the entry
    /// @param producerEpoch its epoch
    public record Origin(int shard, long firstRecordNumber, long incarnation, long commandNumber, int count,
            long logPosition, long orderId, int instrumentId, int producerId, int producerEpoch) {
    }

    /// Creates a record.
    ///
    /// @param origin where the record comes from
    /// @param senderCompIdArg the session's `SenderCompID`, empty if the block has none
    /// @param clOrdIdArg the order's `ClOrdID`
    /// @param blockArg the client block's bytes; kept, not copied
    /// @param suspendedArg whether the order entered suspended
    /// @param openQuantityArg the quantity that is open
    OrderRecord(final Origin origin, final String senderCompIdArg, final String clOrdIdArg, final byte[] blockArg,
            final boolean suspendedArg, final long openQuantityArg) {
        this.shard = origin.shard();
        this.firstRecordNumber = origin.firstRecordNumber();
        this.incarnation = origin.incarnation();
        this.commandNumber = origin.commandNumber();
        this.count = origin.count();
        this.logPosition = origin.logPosition();
        this.orderId = origin.orderId();
        this.instrumentId = origin.instrumentId();
        this.producerId = origin.producerId();
        this.producerEpoch = origin.producerEpoch();
        this.senderCompId = senderCompIdArg;
        this.clOrdId = clOrdIdArg;
        this.block = blockArg;
        this.suspended = suspendedArg;
        this.openQuantity = openQuantityArg;
    }

    /// Where the record comes from.
    ///
    /// @return its origin
    public Origin origin() {
        return new Origin(shard, firstRecordNumber, incarnation, commandNumber, count, logPosition, orderId,
                instrumentId, producerId, producerEpoch);
    }

    /// The shard whose log holds the order's entry.
    ///
    /// @return the shard
    public int shard() {
        return shard;
    }

    /// The number of the first output record of the order's entry.
    ///
    /// @return the record number
    public long firstRecordNumber() {
        return firstRecordNumber;
    }

    /// The order's id.
    ///
    /// @return the order id
    public long orderId() {
        return orderId;
    }

    /// The order's instrument.
    ///
    /// @return the instrument id
    public int instrumentId() {
        return instrumentId;
    }

    /// The session's `SenderCompID`, as the block has it.
    ///
    /// @return the sender, empty if the block has none
    public String senderCompId() {
        return senderCompId;
    }

    /// The order's current `ClOrdID`: the one it was sent with, or its last replace's.
    ///
    /// @return the `ClOrdID`
    public String clOrdId() {
        return clOrdId;
    }

    /// The client block of the order's entry.
    ///
    /// @return a copy of its bytes
    public byte[] block() {
        return Arrays.copyOf(block, block.length);
    }

    /// The block's bytes themselves, for the checkpoint's writer.
    byte[] blockBytes() {
        return block;
    }

    /// Whether the order entered suspended.
    ///
    /// @return `true` for a suspended order
    public boolean suspended() {
        return suspended;
    }

    /// Whether the order was replaced: the block is then the order as first sent.
    ///
    /// @return `true` after a replace
    public boolean replaced() {
        return replaced;
    }

    /// The quantity that is open, from the order's last report.
    ///
    /// @return the open quantity
    public long openQuantity() {
        return openQuantity;
    }

    /// The quantity that is done: the sum of the order's fills.
    ///
    /// @return the done quantity
    public long doneQuantity() {
        return doneQuantity;
    }

    void open(final long quantity) {
        openQuantity = quantity;
    }

    void fill(final long quantity) {
        doneQuantity += quantity;
    }

    void replace(final String newClOrdId, final long quantity) {
        clOrdId = newClOrdId;
        openQuantity = quantity;
        replaced = true;
    }

    /// Restores what the checkpoint holds beyond the constructor's fields.
    void restore(final long done, final boolean wasReplaced) {
        doneQuantity = done;
        replaced = wasReplaced;
    }
}
