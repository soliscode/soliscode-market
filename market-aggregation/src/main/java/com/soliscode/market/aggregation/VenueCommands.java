/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.VenueCommandIds;

/// T-0523 (ADR 061, sections 1 and 2) — a replica's view of the venue commands, made only from the
/// shards' `KILL_SWITCH_ACK`, `DAY_CLOSED` and `STATE_ACK` records, and of each shard's day.
///
/// | Table | Key | Values |
/// |---|---|---|
/// | venue marks | producer | for each shard, the highest venue command id that the shard reported for it |
/// | outstanding | venue command id | the command, rebuilt from the first record of it |
/// | days | shard | its closed date, whether at a starting point, its starting point, its first close date |
///
/// A shard **has** a venue command when its mark for the command's producer is at or past the
/// command's id (a shard passes over an id at or below its mark). A command is **outstanding** when
/// some shard has reported it and some shard does not have it; it is dropped once every shard has
/// it. A gateway that starts or takes over sends its producer's outstanding commands again
/// (section 1's take-up).
///
/// The tables are a function of the records applied, held in maps ordered by their keys, so that
/// two replicas at the same places hold the same tables and write the same bytes.
///
/// Thread safety: none; the replica's one applying thread. It allocates: it is not on the order path.
public final class VenueCommands {

    /// A venue command, as rebuilt from a shard's record of it.
    ///
    /// @param commandType the command's type ([CommandType]'s wire value)
    /// @param instrumentId the instrument: −1 for every venue command
    /// @param price the command's price field: a `CLOSE_DAY`'s date
    /// @param quantity the command's quantity field: 1 for a start, a release's scope, a state's target
    /// @param displayQuantity the command's display quantity: a state transition's sub-phase
    /// @param minQuantity the command's minimum quantity: a state transition's marker
    /// @param sessionId a session kill switch's target
    /// @param firmId a firm kill switch's target
    /// @param accountId an account kill switch's target
    public record Command(int commandType, int instrumentId, long price, long quantity, long displayQuantity,
            long minQuantity, int sessionId, int firmId, int accountId) {
    }

    private final int shardCount;
    private final NavigableMap<Integer, long[]> marks = new TreeMap<>();
    private final NavigableMap<Long, Command> outstanding = new TreeMap<>();
    private final ReadBackProtocol.ShardDay[] days;

    /// Creates empty tables.
    ///
    /// @param shardCountArg how many shards the replica reads
    public VenueCommands(final int shardCountArg) {
        this.shardCount = shardCountArg;
        this.days = new ReadBackProtocol.ShardDay[shardCountArg];
        for (int shard = 0; shard < shardCountArg; shard++) {
            days[shard] = new ReadBackProtocol.ShardDay(shard, 0L, false, 0L, 0L);
        }
    }

    /// A shard's record of a venue command that it applied.
    ///
    /// @param shard the shard whose record it is
    /// @param id the venue command id; not 0
    /// @param command the command, as the record gives it
    public void reported(final int shard, final long id, final Command command) {
        int producer = VenueCommandIds.producer(id);
        long[] producerMarks = marks.computeIfAbsent(producer, p -> new long[shardCount]);
        producerMarks[shard] = Math.max(producerMarks[shard], id);
        long lowest = lowest(producerMarks);
        if (id > lowest) {
            Command held = outstanding.get(id);
            if (held == null) {
                outstanding.put(id, command);
            } else if (startOf(command, held)) {
                // A start that a shard with a closed date applied as a close is still a start elsewhere.
                outstanding.put(id, command);
            }
        }
        long low = VenueCommandIds.of(producer, 1);
        if (lowest >= low) {
            outstanding.subMap(low, true, lowest, true).clear();
        }
    }

    private static boolean startOf(final Command command, final Command held) {
        return command.commandType() == CommandType.CLOSE_DAY.wireValue() && command.quantity() == 1L
                && held.quantity() == 0L;
    }

    private static long lowest(final long[] producerMarks) {
        long lowest = Long.MAX_VALUE;
        for (final long mark : producerMarks) {
            lowest = Math.min(lowest, mark);
        }
        return lowest;
    }

    /// A shard's day state, from its `DAY_CLOSED` record.
    ///
    /// @param day the shard's day
    public void day(final ReadBackProtocol.ShardDay day) {
        days[day.shard()] = day;
    }

    /// Every shard's day, in shard order.
    ///
    /// @return a read-only list
    public List<ReadBackProtocol.ShardDay> days() {
        return List.of(days);
    }

    /// The venue marks, by producer: for each shard, the highest id it reported.
    ///
    /// @param producer the producer
    /// @return a copy of the marks, one for each shard; all 0 for a producer of no record
    public long[] marks(final int producer) {
        long[] held = marks.get(producer);
        return held == null ? new long[shardCount] : held.clone();
    }

    /// The outstanding commands of every producer, by id.
    ///
    /// @return a read-only view
    public NavigableMap<Long, Command> outstanding() {
        return Collections.unmodifiableNavigableMap(outstanding);
    }

    /// The highest count among a producer's venue marks in every shard.
    ///
    /// @param producer the producer
    /// @return the count; 0 if no shard reported a command of the producer
    public long highestCount(final int producer) {
        long[] held = marks.get(producer);
        long highest = 0L;
        if (held != null) {
            for (final long mark : held) {
                highest = Math.max(highest, VenueCommandIds.count(mark));
            }
        }
        return highest;
    }

    /// A producer's outstanding commands, in id order, each with the shards that do not have it.
    ///
    /// @param producer the producer
    /// @return the commands
    public List<ReadBackProtocol.VenueCommand> outstanding(final int producer) {
        List<ReadBackProtocol.VenueCommand> commands = new ArrayList<>();
        long[] held = marks.get(producer);
        if (held == null) {
            return commands;
        }
        long low = VenueCommandIds.of(producer, 1);
        long high = VenueCommandIds.of(producer, VenueCommandIds.MAX_COUNT);
        for (final Map.Entry<Long, Command> row : outstanding.subMap(low, true, high, true).entrySet()) {
            List<Integer> missing = new ArrayList<>();
            for (int shard = 0; shard < held.length; shard++) {
                if (held[shard] < row.getKey()) {
                    missing.add(shard);
                }
            }
            Command command = row.getValue();
            commands.add(new ReadBackProtocol.VenueCommand(row.getKey(), command.commandType(),
                    command.instrumentId(), command.price(), command.quantity(), command.displayQuantity(),
                    command.minQuantity(), command.sessionId(), command.firmId(), command.accountId(), missing));
        }
        return commands;
    }

    /// Writes the tables, as a checkpoint holds them, big-endian: each shard's day (closed date,
    /// whether at a starting point as a byte, starting point, first close date), the marks (a count,
    /// then each producer and a mark for each shard, in producer order), then the outstanding
    /// commands (a count, then each id, type, instrument, price, quantity, display quantity, minimum
    /// quantity, session, firm and account, in id order).
    void write(final DataOutputStream out) throws IOException {
        for (final ReadBackProtocol.ShardDay day : days) {
            out.writeLong(day.closedDate());
            out.writeByte(day.atStart() ? 1 : 0);
            out.writeLong(day.startDate());
            out.writeLong(day.firstClosedDate());
        }
        out.writeInt(marks.size());
        for (final Map.Entry<Integer, long[]> row : marks.entrySet()) {
            out.writeInt(row.getKey());
            for (final long mark : row.getValue()) {
                out.writeLong(mark);
            }
        }
        out.writeInt(outstanding.size());
        for (final Map.Entry<Long, Command> row : outstanding.entrySet()) {
            Command command = row.getValue();
            out.writeLong(row.getKey());
            out.writeInt(command.commandType());
            out.writeInt(command.instrumentId());
            out.writeLong(command.price());
            out.writeLong(command.quantity());
            out.writeLong(command.displayQuantity());
            out.writeLong(command.minQuantity());
            out.writeInt(command.sessionId());
            out.writeInt(command.firmId());
            out.writeInt(command.accountId());
        }
    }

    /// Reads the tables as [#write] wrote them for a checkpoint of `shards` shards; a shard that the
    /// checkpoint does not have keeps no day and no marks.
    void read(final DataInputStream in, final int shards) throws IOException {
        for (int shard = 0; shard < shards; shard++) {
            long closed = in.readLong();
            boolean atStart = in.readByte() != 0;
            long start = in.readLong();
            days[shard] = new ReadBackProtocol.ShardDay(shard, closed, atStart, start, in.readLong());
        }
        int producers = in.readInt();
        for (int i = 0; i < producers; i++) {
            long[] producerMarks = new long[shardCount];
            int producer = in.readInt();
            for (int shard = 0; shard < shards; shard++) {
                producerMarks[shard] = in.readLong();
            }
            marks.put(producer, producerMarks);
        }
        int commands = in.readInt();
        for (int i = 0; i < commands; i++) {
            long id = in.readLong();
            int type = in.readInt();
            int instrument = in.readInt();
            long price = in.readLong();
            long quantity = in.readLong();
            long display = in.readLong();
            long min = in.readLong();
            int session = in.readInt();
            int firm = in.readInt();
            outstanding.put(id, new Command(type, instrument, price, quantity, display, min, session, firm,
                    in.readInt()));
        }
    }
}
