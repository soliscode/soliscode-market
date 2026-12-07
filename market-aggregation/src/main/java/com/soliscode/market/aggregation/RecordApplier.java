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
import org.jspecify.annotations.Nullable;

import com.soliscode.market.aggregation.AggregationException.Reason;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.KillSwitchScope;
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
        ReadBackState readBack = records.readBack();
        int body = offset + ClusterProtocol.OUT_BODY_OFFSET;
        int kind = ClusterProtocol.kindOf(kindField);
        long time = entry.timestamp();
        if (kind == ClusterProtocol.OUT_FENCE) {
            // T-0543: the fence's entry is the successor's, not the old gateway's: the sessions are
            // logged off with their tails as the old gateway's last entry left them.
            readBack.fence(shard, buffer.getInt(body), buffer.getInt(body + Integer.BYTES), place.incarnation(),
                    place.recordNumber(), time);
            records.applied(shard, place);
            return;
        }
        readBack.entry(shard, entry.producerId(), time);
        ClientBlock.Order block = entry.block();
        byte[] replaceBlock = null;
        if (block != null) {
            boolean first = records.firstOfEntry(shard, place);
            if (first) {
                readBack.count(shard, entry.producerId(), block.order().orderId());
            }
            if (block.type() == ClientBlock.TYPE_REPLACE) {
                replaceBlock = encoded(shard, place, block);
                if (first) {
                    usedByReplace(shard, entry, block);
                }
            } else if (first) {
                open(shard, place, entry, block);
            }
        }
        switch (kind) {
            case ClusterProtocol.OUT_EVENT -> event(shard, place, buffer, offset, length, entry, block, replaceBlock);
            case ClusterProtocol.OUT_MIGRATION -> {
                if (buffer.getInt(body) == ClusterProtocol.MIG_FENCED) {
                    records.fence(shard, buffer.getInt(body + Integer.BYTES));
                }
            }
            case ClusterProtocol.OUT_SESSION -> session(shard, place, entry);
            case ClusterProtocol.OUT_SUSPENDED_END -> {
                ClientBlockReader.SuspendedEnd end = entry.end();
                if (end != null) {
                    records.endSuspended(shard, end.orderId(), end.clOrdId(), entry.producerId());
                }
            }
            default -> {
                // A kind with nothing more for the records: market data, a refresh's end, a change of
                // incarnation, a suspended order's own record (its entry's block made it), an alive
                // entry (its time is taken above).
            }
        }
        records.applied(shard, place);
    }

    private void event(final int shard, final Place place, final DirectBuffer buffer, final int offset,
            final int length, final ClientBlockReader.Entry entry, final ClientBlock.@Nullable Order block,
            final byte @Nullable [] replaceBlock) {
        decodeView.putBytes(0, buffer, offset + ClusterProtocol.OUT_BODY_OFFSET,
                length - ClusterProtocol.OUT_BODY_OFFSET);
        MatchingEvent event = codec.decode(decodeBuffer, 0);
        // Only an execution report names an order: a phase change has the instrument's id there.
        if (event.eventType() == EventType.EXEC_REPORT.wireValue()) {
            byte[] record = new byte[length];
            buffer.getBytes(offset, record);
            boolean ofThisOrder = block != null && replaceBlock != null && block.order().orderId() == event.orderId();
            records.report(shard, place, event, entry, record, ofThisOrder ? replaceBlock : null,
                    ofThisOrder ? block.order().clOrdId() : "");
        } else if (event.eventType() == EventType.DAY_CLOSED.wireValue()) {
            dayClosed(shard, event);
        } else if (event.eventType() == EventType.KILL_SWITCH_ACK.wireValue()) {
            killSwitch(shard, place, event);
        } else if (event.eventType() == EventType.STATE_ACK.wireValue()) {
            reported(shard, event.fillId(), new VenueCommands.Command(CommandType.STATE_TRANSITION.wireValue(), -1,
                    0L, event.execType(), event.fillQuantity(), event.fillPrice(), 0, 0, 0));
        } else if (event.eventType() == EventType.BREACH_LEVEL_ACK.wireValue()) {
            breach(shard, place, event);
        } else if (event.eventType() == EventType.BREACH_RELEASE_ACK.wireValue()) {
            release(shard, place, event);
        }
    }

    /// T-0523 (ADR 061, sections 2 and 4): a shard's `DAY_CLOSED`: only the outcome `closed` ends a
    /// day (the report tails and the daily volumes); every outcome gives the shard's day, and a
    /// venue command id its report.
    private void dayClosed(final int shard, final MatchingEvent event) {
        int outcome = event.execType();
        if (DayClose.endsDay(outcome)) {
            records.readBack().dayEnd(shard); // T-0543: a logged-off session's tail is cut at the day end
            records.totals().dayEnd(shard); // T-0584: the shard's daily volumes
        }
        boolean started = outcome == DayClose.STARTED;
        records.venueCommands().day(new ReadBackProtocol.ShardDay(shard, event.fillQuantity(),
                started || outcome == DayClose.ALREADY_AT_START, event.receiptTimestampNs(), event.orderId()));
        // the command's own start flag (its side), whatever this shard made of it
        boolean start = started || event.side() == 1;
        reported(shard, event.fillId(), new VenueCommands.Command(CommandType.CLOSE_DAY.wireValue(), -1,
                event.fillPrice(), start ? 1L : 0L, 0L, 0L, 0, 0, 0));
    }

    /// T-0523 (ADR 061, section 1): a shard's report of a venue command; id 0 is none.
    private void reported(final int shard, final long id, final VenueCommands.Command command) {
        if (id != 0L) {
            records.venueCommands().reported(shard, id, command);
        }
    }

    /// T-0587 (ADR 059, section 6): a kill switch's or its release's record: the target in the
    /// order id, the scope in the exec type, and 1 for a block or 0 for a release in the fill price.
    /// T-0523: the venue command id in the fill id.
    private void killSwitch(final int shard, final Place place, final MatchingEvent event) {
        KillSwitchScope scope = KillSwitchScope.fromWireValue(event.execType());
        if (scope == null || event.fillPrice() < 0L || event.fillPrice() > 1L) {
            throw new AggregationException(Reason.BAD_RECORD, "the kill switch's record " + place.recordNumber()
                    + " of shard " + shard + " has scope " + event.execType() + " and state " + event.fillPrice());
        }
        int target = (int) event.orderId();
        boolean blocked = event.fillPrice() == 1L;
        records.blockStates().killSwitch(new BlockStates.BlockKey(shard, scope, target), blocked,
                place.recordNumber());
        reported(shard, event.fillId(), killSwitchCommand(scope, target, blocked));
    }

    /// T-0523: a kill switch's command as its record gives it: a block's type is its scope's, a
    /// release carries its scope in the quantity; the target is in the scope's field.
    private static VenueCommands.Command killSwitchCommand(final KillSwitchScope scope, final int target,
            final boolean blocked) {
        CommandType type = switch (scope) {
            case SESSION -> CommandType.KILL_SWITCH_SESSION;
            case FIRM -> CommandType.KILL_SWITCH_FIRM;
            case ACCOUNT -> CommandType.KILL_SWITCH_ACCOUNT;
        };
        return new VenueCommands.Command(blocked ? type.wireValue() : CommandType.KILL_SWITCH_RELEASE.wireValue(),
                -1, 0L, blocked ? 0L : scope.wireValue(), 0L, 0L, scope == KillSwitchScope.SESSION ? target : 0,
                scope == KillSwitchScope.FIRM ? target : 0, scope == KillSwitchScope.ACCOUNT ? target : 0);
    }

    /// T-0587 (ADR 059, section 6): a breach level's record: the firm in the order id, the limit in
    /// the exec type, the action in the fill price, the bit set in the fill quantity, the gap in the
    /// cumulative quantity, the highest `operator` limit in the receipt time and the digest in the
    /// fill id.
    private void breach(final int shard, final Place place, final MatchingEvent event) {
        BreachLimit limit = BreachLimit.fromWireValue(event.execType());
        BreachAction action = BreachAction.fromWireValue(event.fillPrice());
        if (limit == null || action == null) {
            throw new AggregationException(Reason.BAD_RECORD, "the breach level's record " + place.recordNumber()
                    + " of shard " + shard + " has limit " + event.execType() + " and action " + event.fillPrice());
        }
        records.blockStates().breach(new BlockStates.BreachKey(shard, (int) event.orderId(), limit),
                event.fillQuantity(), action, event.cumulativeQuantity(), event.receiptTimestampNs(), event.fillId(),
                place.recordNumber(), event.executionTimestampNs());
    }

    /// T-0588 (ADR 060, section 4): an operator's release of a firm's limit: the firm in the order id
    /// and the limit in the exec type. Pending until a state of shard 0 names it.
    private void release(final int shard, final Place place, final MatchingEvent event) {
        BreachLimit limit = BreachLimit.fromWireValue(event.execType());
        if (limit == null) {
            throw new AggregationException(Reason.BAD_RECORD, "the breach release's record " + place.recordNumber()
                    + " of shard " + shard + " has limit " + event.execType());
        }
        records.blockStates().release(shard, (int) event.orderId(), limit, place.recordNumber());
    }

    /// T-0543: a replace's own `ClOrdID` is a used one, whether the engine applies the replace or
    /// refuses it. If its order has no open record any more, it is kept as a closed order's.
    private void usedByReplace(final int shard, final ClientBlockReader.Entry entry, final ClientBlock.Order block) {
        String sender = block.senderCompId() == null ? "" : block.senderCompId();
        long orderId = block.order().orderId();
        if (records.hasOpen(shard, orderId)) {
            records.readBack().used(shard, sender, block.order().clOrdId(), orderId, entry.producerId());
        } else {
            records.readBack().usedOfClosed(shard, sender, block.order().clOrdId(), orderId, entry.producerId());
        }
    }

    /// T-0543: a session's logon or logoff entry.
    private void session(final int shard, final Place place, final ClientBlockReader.Entry entry) {
        ClientBlockReader.Session session = entry.session();
        if (session == null) {
            return;
        }
        if (entry.kind() == ClusterProtocol.SESSION_LOGON) {
            records.readBack().logon(shard, session.senderCompId(), session.number(), entry.producerId(),
                    entry.producerEpoch(), place.recordNumber(), entry.timestamp());
        } else {
            records.readBack().logoff(shard, session.senderCompId(), session.number(), entry.producerId(),
                    place.recordNumber(), entry.timestamp());
        }
    }

    /// The block's bytes as the log holds them: the codec writes one layout for one order.
    private byte[] encoded(final int shard, final Place place, final ClientBlock.Order block) {
        if (!encoder.encode(block.type(), block.order(), block.account(), block.senderCompId(),
                block.execInstText())) {
            throw new AggregationException(Reason.BAD_RECORD, "the client block of record " + place.recordNumber()
                    + " of shard " + shard + " cannot be written again");
        }
        encoder.counted(block.counted());
        encoder.firmCounts(block.firmCounted(), block.restingCounted(), block.basis());
        return Arrays.copyOf(encoder.bytes(), encoder.length());
    }

    private void open(final int shard, final Place place, final ClientBlockReader.Entry entry,
            final ClientBlock.Order block) {
        OrderContext order = block.order();
        records.open(new OrderRecord.Origin(shard, place.recordNumber(), place.incarnation(),
                place.commandNumber(), place.count(), place.logPosition(), order.orderId(), order.instrumentId(),
                entry.producerId(), entry.producerEpoch()), block.senderCompId(), order.clOrdId(),
                encoded(shard, place, block), block.type() == ClientBlock.TYPE_SUSPENDED, order.quantity());
    }
}
