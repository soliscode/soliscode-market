/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.aggregation.AggregationException.Reason;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.cluster.ClientBlockReader;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

/// T-0539 (ADR 055, section 4) — applies the output records of the shards, each with its entry, to
/// a replica's [OrderRecords]: an entry's client block makes a record at the entry's first output
/// record, an execution report changes or ends one, and a move's fence ends an instrument's.
///
/// Thread safety: none; the replica's one applying thread. It allocates: it is not on the order
/// path.
public final class RecordApplier {

    private final OrderRecords records;
    private final SbeCodec codec = new SbeCodec();
    private final ClientBlock encoder = new ClientBlock();
    private final ByteBuffer decodeBuffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private final UnsafeBuffer decodeView = new UnsafeBuffer(decodeBuffer);

    /// Creates the applier.
    ///
    /// @param recordsArg the state that the records are applied to
    public RecordApplier(final OrderRecords recordsArg) {
        this.records = recordsArg;
    }

    /// Applies one output record of a shard, with its entry.
    ///
    /// @param shard the shard, as the replica numbers it
    /// @param place the record's identity
    /// @param buffer the record
    /// @param offset where it starts
    /// @param length its length
    /// @param entry the record's entry in the shard's log
    /// @throws AggregationException if the record cannot be applied with certainty
    public void apply(final int shard, final Place place, final DirectBuffer buffer, final int offset,
            final int length, final ClientBlockReader.Entry entry) {
        int kindField = buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET);
        if (ClusterProtocol.versionOf(kindField) != ClusterProtocol.FORMAT_VERSION) {
            throw new AggregationException(Reason.BAD_RECORD, "record " + place.recordNumber() + " of shard "
                    + shard + " is of format version " + ClusterProtocol.versionOf(kindField)
                    + "; this release reads version " + ClusterProtocol.FORMAT_VERSION);
        }
        ClientBlock.Order block = entry.block();
        if (block != null && records.firstOfEntry(shard, place)) {
            open(shard, place, entry, block);
        }
        int body = offset + ClusterProtocol.OUT_BODY_OFFSET;
        int kind = ClusterProtocol.kindOf(kindField);
        if (kind == ClusterProtocol.OUT_EVENT) {
            decodeView.putBytes(0, buffer, body, length - ClusterProtocol.OUT_BODY_OFFSET);
            MatchingEvent event = codec.decode(decodeBuffer, 0);
            // Only an execution report names an order: a phase change has the instrument's id there.
            if (event.eventType() == EventType.EXEC_REPORT.wireValue()) {
                records.report(shard, event.orderId(), event.execType(), event.refusedCommandType(),
                        event.fillQuantity(), event.leavesQuantity(), event.clOrdId());
            }
        } else if (kind == ClusterProtocol.OUT_MIGRATION && buffer.getInt(body) == ClusterProtocol.MIG_FENCED) {
            records.fence(shard, buffer.getInt(body + Integer.BYTES));
        }
        records.applied(shard, place);
    }

    private void open(final int shard, final Place place, final ClientBlockReader.Entry entry,
            final ClientBlock.Order block) {
        OrderContext order = block.order();
        // The block's bytes as the log holds them: the codec writes one layout for one order.
        if (!encoder.encode(block.type(), order, block.account(), block.senderCompId(), block.execInstText())) {
            throw new AggregationException(Reason.BAD_RECORD, "the client block of record " + place.recordNumber()
                    + " of shard " + shard + " cannot be written again");
        }
        records.open(new OrderRecord.Origin(shard, place.recordNumber(), place.incarnation(),
                place.commandNumber(), place.count(), place.logPosition(), order.orderId(), order.instrumentId(),
                entry.producerId(), entry.producerEpoch()), block.senderCompId(), order.clOrdId(),
                Arrays.copyOf(encoder.bytes(), encoder.length()), block.type() == ClientBlock.TYPE_SUSPENDED,
                order.quantity());
    }
}
