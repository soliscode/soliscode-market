/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.state;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.StatefulProjection;
import com.soliscode.market.eventfeed.source.CommandLogRecord;
import com.soliscode.market.eventfeed.source.OpenResult;

/// The `kill-switch` state table (ADR-037 §3, T-0190), keyed `<SCOPE>:<id>` (e.g. `FIRM:7`), built
/// from two sources:
///
/// - the **command log**: a sequenced `KILL_SWITCH_*` command adds a row, unconfirmed
///   (`confirmed = false`); a `KILL_SWITCH_RELEASE` (the unblock) deletes it;
/// - the **event log**: the matching layer's `KILL_SWITCH_ACK` for that command marks the row
///   `confirmed = true` (or, for a release, deletes it).
///
/// The two sources are read independently, so either may deliver a command's records first; each
/// target keeps the highest command sequence number applied, and an older record never overrides a
/// newer one. The acknowledgement carries the command's sequence number, so a row is confirmed only
/// by the acknowledgement of the command that created it.
///
/// Kill-switch blocks are not persisted across a venue restart, so the event log's recovery fence
/// clears the table; so does a reset of either source (both then replay from the start).
///
/// Columns: [#KEY_COLUMN] (the row key; not `key`, which WebUI reserves for a row's primary key in
/// action expressions — T-0195), `scope`, `targetId`, `confirmed`, `commandSeq`.
///
/// Thread safety: feed thread only.
public final class KillSwitchProjection implements StatefulProjection {

    /// Entity name.
    public static final String ENTITY = "kill-switch";

    /// The key column, `<SCOPE>:<id>` (rows carry their key, ADR-037 §3 rule 6).
    public static final String KEY_COLUMN = "blockKey";

    private static final Logger LOG = LoggerFactory.getLogger(KillSwitchProjection.class);
    private static final int ROW_VERSION = 1;
    /// `MatchingRecoveryCoordinator`'s recovery-fence event type.
    private static final int RECOVERY_FENCE_EVENT_TYPE = -1;
    /// T-0524: the first int of a saved state with each target's producer; a state saved before starts with its
    /// count (>= 0).
    private static final int STATE_FORMAT_WITH_PRODUCER = -2;
    /// T-0524 (ADR 061, section 1): a venue command id is `[0:1][producer:12][count:51]`.
    private static final int PRODUCER_SHIFT = 51;
    private static final long PRODUCER_MASK = 0xFFFL;
    private static final long COUNT_MASK = (1L << PRODUCER_SHIFT) - 1L;

    private final Codec<MatchingCommand, MatchingEvent> codec;
    private final LongSupplier clock;
    private final Map<String, Target> targets = new HashMap<>();

    /// Creates the projection.
    ///
    /// @param codecArg the venue's matching-command codec (`market.codec.type`: SBE by default), to
    ///        decode command-log payloads
    /// @param clockArg epoch-millis clock for the rows' timestamp
    public KillSwitchProjection(final Codec<MatchingCommand, MatchingEvent> codecArg, final LongSupplier clockArg) {
        this.codec = codecArg;
        this.clock = clockArg;
    }

    /// Returns the command-log half of the projection.
    ///
    /// @return a projection over command-log records
    public Projection<CommandLogRecord> commandLog() {
        return new Projection<>() {
            @Override
            public void onRecord(final CommandLogRecord record, final long srcSeq, final FeedSink sink) {
                onCommand(record, srcSeq, sink);
            }

            @Override
            public void onSourceReset(final OpenResult reason, final FeedSink sink) {
                clear(sink);
            }
        };
    }

    /// Returns the event-log half of the projection.
    ///
    /// @return a projection over event-log records
    public Projection<MatchingEvent> eventLog() {
        return new Projection<>() {
            @Override
            public void onRecord(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
                onEvent(event, srcSeq, sink);
            }

            @Override
            public void onSourceReset(final OpenResult reason, final FeedSink sink) {
                clear(sink);
            }
        };
    }

    /// T-0524 (ADR 063, section 4): the half over a matching cluster's output, which has no command log: each
    /// shard's `KILL_SWITCH_ACK` sets the row, confirmed. One ack comes from each shard, read at different speeds,
    /// so an ack is ordered by its venue command id (`fillId`): for a producer's command with an id, a target's row
    /// is set by the highest count of that producer, and an older one is passed over; an ack without an id (the
    /// admin process's, until T-0594) and acks of different producers are taken as read.
    ///
    /// @return a projection over the output's events
    public Projection<MatchingEvent> outputLog() {
        return new Projection<>() {
            @Override
            public void onRecord(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
                onOutputAck(event, srcSeq, sink);
            }

            @Override
            public void onSourceReset(final OpenResult reason, final FeedSink sink) {
                clear(sink);
            }
        };
    }

    private void onOutputAck(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
        if (event.eventType() != EventType.KILL_SWITCH_ACK.wireValue()) {
            return;
        }
        KillSwitchScope scope = KillSwitchScope.fromWireValue(event.execType());
        if (scope == null) {
            return;
        }
        int id = (int) (event.orderId() & 0xFFFF_FFFFL);
        long venueCommand = event.fillId();
        int producer = venueCommand == 0L ? 0 : (int) ((venueCommand >>> PRODUCER_SHIFT) & PRODUCER_MASK);
        long count = venueCommand & COUNT_MASK;
        String key = scope.name() + ":" + id;
        Target target = targets.computeIfAbsent(key, k -> new Target());
        if (producer != 0 && count < target.counts.getOrDefault(producer, -1L)) {
            return; // an older command of that producer, from a shard that is behind
        }
        if (producer != 0) {
            target.counts.put(producer, count);
        }
        target.producer = producer;
        target.commandSeq = count;
        boolean blocked = event.fillPrice() == 1L;
        target.blocked = blocked;
        target.confirmed = true;
        if (!blocked) {
            sink.delete(ENTITY, key);
            return;
        }
        sink.upsert(ENTITY, key, FeedRow.builder(ROW_VERSION, srcSeq, clock.getAsLong())
                .string(KEY_COLUMN, key)
                .string("scope", scope.name())
                .int64("targetId", id)
                .bool("confirmed", true)
                .int64("commandSeq", count)
                .build());
    }

    @Override
    public String stateKey() {
        return ENTITY;
    }

    /// T-0197: each target's last applied command and its blocked / confirmed flags.
    @Override
    public byte[] saveState() {
        StateCodec out = StateCodec.writer().putInt(STATE_FORMAT_WITH_PRODUCER).putInt(targets.size());
        targets.forEach((key, target) -> {
            out.putString(key).putLong(target.commandSeq).putBoolean(target.blocked).putBoolean(target.confirmed)
                    .putInt(target.producer).putInt(target.counts.size());
            target.counts.forEach((producer, count) -> out.putInt(producer).putLong(count));
        });
        return out.toByteArray();
    }

    @Override
    public void restoreState(final byte[] state) {
        StateCodec in = StateCodec.reader(state);
        targets.clear();
        int first = in.getInt();
        boolean withProducer = first == STATE_FORMAT_WITH_PRODUCER;
        int count = withProducer ? in.getInt() : first;
        for (int i = 0; i < count; i++) {
            String key = in.getString();
            Target target = new Target();
            target.commandSeq = in.getLong();
            target.blocked = in.getBoolean();
            target.confirmed = in.getBoolean();
            target.producer = withProducer ? in.getInt() : 0;
            int producers = withProducer ? in.getInt() : 0;
            for (int j = 0; j < producers; j++) {
                target.counts.put(in.getInt(), in.getLong());
            }
            targets.put(key, target);
        }
    }

    private void onCommand(final CommandLogRecord record, final long srcSeq, final FeedSink sink) {
        MatchingCommand command;
        try {
            command = codec.decodeCommand(ByteBuffer.wrap(record.payloadCopy()), 0);
        } catch (final RuntimeException e) {
            LOG.warn("Undecodable command-log record seq={}: {}", record.sequenceNumber(), e.toString());
            return;
        }
        int type = command.commandType();
        KillSwitchScope scope;
        boolean blocked = true;
        if (type == CommandType.KILL_SWITCH_SESSION.wireValue()) {
            scope = KillSwitchScope.SESSION;
        } else if (type == CommandType.KILL_SWITCH_FIRM.wireValue()) {
            scope = KillSwitchScope.FIRM;
        } else if (type == CommandType.KILL_SWITCH_ACCOUNT.wireValue()) {
            scope = KillSwitchScope.ACCOUNT;
        } else if (type == CommandType.KILL_SWITCH_RELEASE.wireValue()) {
            scope = KillSwitchScope.fromWireValue(command.quantity());
            blocked = false;
        } else {
            return;
        }
        if (scope == null) {
            return;
        }
        int id = switch (scope) {
            case SESSION -> command.sessionId();
            case FIRM -> command.firmId();
            case ACCOUNT -> command.accountId();
        };
        apply(scope, id, blocked, false, record.sequenceNumber(), srcSeq, sink);
    }

    private void onEvent(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
        if (event.eventType() == RECOVERY_FENCE_EVENT_TYPE) {
            clear(sink);
            return;
        }
        if (event.eventType() != EventType.KILL_SWITCH_ACK.wireValue()) {
            return;
        }
        KillSwitchScope scope = KillSwitchScope.fromWireValue(event.execType());
        if (scope == null) {
            return;
        }
        int id = (int) (event.orderId() & 0xFFFF_FFFFL);
        apply(scope, id, event.fillPrice() == 1L, true, event.leavesQuantity(), srcSeq, sink);
    }

    private void apply(final KillSwitchScope scope, final int id, final boolean blocked, final boolean ack,
            final long commandSeq, final long srcSeq, final FeedSink sink) {
        String key = scope.name() + ":" + id;
        Target target = targets.computeIfAbsent(key, k -> new Target());
        if (commandSeq < target.commandSeq) {
            return; // an older command than the one already applied
        }
        if (commandSeq > target.commandSeq) {
            target.commandSeq = commandSeq;
            target.confirmed = false;
        }
        target.blocked = blocked;
        target.confirmed |= ack;
        if (!blocked) {
            sink.delete(ENTITY, key);
            return;
        }
        sink.upsert(ENTITY, key, FeedRow.builder(ROW_VERSION, srcSeq, clock.getAsLong())
                .string(KEY_COLUMN, key)
                .string("scope", scope.name())
                .int64("targetId", id)
                .bool("confirmed", target.confirmed)
                .int64("commandSeq", commandSeq)
                .build());
    }

    private void clear(final FeedSink sink) {
        targets.clear();
        sink.clear(ENTITY);
    }

    /// The last applied command for one target.
    private static final class Target {
        private long commandSeq = -1L;
        /// T-0524: the producer of the venue command last applied from a matching cluster's output; 0 for none.
        private int producer;
        /// T-0524: the highest venue command count applied for the target, by producer (Codex's review).
        private final java.util.Map<Integer, Long> counts = new HashMap<>();
        private boolean blocked;
        private boolean confirmed;
    }
}
