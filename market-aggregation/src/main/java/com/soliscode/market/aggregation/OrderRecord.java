/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.Arrays;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ClientBlock;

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
    private byte[] block;
    private final boolean suspended;
    private String clOrdId;
    /// T-0543: the `ClOrdID` that the record had before its last replace; empty if none.
    private String previousClOrdId = "";
    private long openQuantity;
    private long doneQuantity;
    /// T-0543: the value of the order's fills: the sum of price times quantity.
    private long fillValue;
    private boolean replaced;
    /// T-0543: where the entry of the replace whose block the record has ends in the log; 0 if the
    /// block is the order's own. One replace's block is taken once, whichever of its records shows
    /// first that it was accepted.
    private long replacePosition;
    /// T-0584: what the block in force counts in the totals, decoded once for each block.
    private Totals.@Nullable Counted counted;
    private Totals.@Nullable Filler filler;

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

    /// The client block in force: that of the order's entry, or of its last accepted replace
    /// (T-0543), which is the order as it is after the replace.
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

    /// Whether the order was replaced. The block is then that of the last replace whose entry had
    /// one, or the order as first sent if no replace's entry had a block.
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

    /// The `ClOrdID` that the order had before its last replace (FIX's `OrigClOrdID`).
    ///
    /// @return the `ClOrdID`, empty if the order was never replaced
    public String previousClOrdId() {
        return previousClOrdId;
    }

    /// The value of the order's fills: the sum of price times quantity, less what a bust took back.
    ///
    /// @return the value
    public long fillValue() {
        return fillValue;
    }

    /// Where the entry of the replace whose block the record has ends in the shard's log.
    ///
    /// @return the log position, 0 if the block is the order's own
    public long replacePosition() {
        return replacePosition;
    }

    void open(final long quantity) {
        openQuantity = quantity;
    }

    void fill(final long quantity, final long price) {
        doneQuantity += quantity;
        fillValue += quantity * price;
    }

    /// A bust of a fill takes the fill's quantity and value back, as a gateway does.
    void bust(final long quantity, final long price) {
        doneQuantity -= quantity;
        fillValue -= quantity * price;
    }

    /// T-0543: an accepted replace's block becomes the record's, and the `ClOrdID` that the record
    /// had becomes its previous one.
    void switchTo(final byte[] replaceBlock, final String newClOrdId, final long position) {
        block = replaceBlock;
        counted = null;
        filler = null;
        previousClOrdId = clOrdId;
        clOrdId = newClOrdId;
        replaced = true;
        replacePosition = position;
    }

    /// A replace's report whose entry had no block (an admin's, or a release before T-0543): the
    /// record takes the report's `ClOrdID`, and keeps its block.
    void replace(final String newClOrdId, final long quantity) {
        if (!newClOrdId.equals(clOrdId)) {
            previousClOrdId = clOrdId;
            clOrdId = newClOrdId;
        }
        openQuantity = quantity;
        replaced = true;
    }

    /// T-0584 (ADR 058, section 2): what the block in force counts in its firm's row of the totals.
    ///
    /// @return the firm, the producer and the counted values
    public Totals.Counted counted() {
        Totals.Counted known = counted;
        if (known == null) {
            ClientBlock.Order order = ClientBlock.decode(block, 0, block.length);
            known = new Totals.Counted(order.order().firmId(), producerId, order.firmCounted(),
                    order.restingCounted() ? 1L : 0L);
            counted = known;
        }
        return known;
    }

    /// T-0584 (ADR 058, section 2): what a fill of the order counts in the positions and volumes.
    ///
    /// @return the account, instrument, producer, side and notional basis of the block in force
    public Totals.Filler filler() {
        Totals.Filler known = filler;
        if (known == null) {
            ClientBlock.Order order = ClientBlock.decode(block, 0, block.length);
            known = new Totals.Filler(order.order().accountId(), instrumentId, producerId, order.order().side(),
                    order.basis());
            filler = known;
        }
        return known;
    }

    /// The gateway that sent the order's entry.
    ///
    /// @return the producer id
    public int producerId() {
        return producerId;
    }

    /// Restores what the checkpoint holds beyond the constructor's fields.
    void restore(final long done, final boolean wasReplaced, final long value, final String previous,
            final long position) {
        doneQuantity = done;
        replaced = wasReplaced;
        fillValue = value;
        previousClOrdId = previous;
        replacePosition = position;
    }
}
