/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

/// T-0543 (ADR 056, section 4) — what a gateway asks a replica, and what the replica answers: its
/// heading (whether it is ready and complete, and where it is), its state as of a fence, and a
/// session's report tail.
///
/// **On the wire** (Aeron, UDP; integers as Agrona writes them). A request arrives on
/// [#STREAM_ID] at the replica's gateway endpoint:
///
/// | Offset | Field |
/// |-------:|-------|
/// | 0 | [#REQUEST] (int) |
/// | 4 | [#VERSION] (int) |
/// | 8 | a correlation id (long), which every message of the answer repeats |
/// | 16 | what is asked: [#ASK_HEADING], [#ASK_STATE] or [#ASK_TAIL] (int) |
/// | 20 | the stream of the answer (int) |
/// | 24 | the channel of the answer (a length and ASCII), then the request's body (a length and bytes) |
///
/// The answer is one or more messages on the channel and stream that the request names:
///
/// | Offset | Field |
/// |-------:|-------|
/// | 0 | [#ANSWER] (int) |
/// | 4 | [#VERSION] (int) |
/// | 8 | the correlation id (long) |
/// | 16 | the status ([Status]'s code, int) |
/// | 20 | the whole body's length (long) |
/// | 28 | where this message's bytes start in the body (long) |
/// | 36 | how many bytes this message has (int), then the bytes |
///
/// A request's and an answer's body are written big-endian, as a checkpoint is. A body is an
/// answer's own state of the replica between two records: it is assembled on the replica's applying
/// thread, and sent from another.
///
/// A state's body holds, in order: the heading, the producer's highest count, its open records,
/// its used `ClOrdID`s, its positions and daily volumes, every shard's kill-switch blocks and breach
/// states (as a checkpoint holds them), then (version 5, T-0523) the producer's highest venue
/// command count (long), its outstanding venue commands (a count, then each id, type, instrument,
/// price, quantity, display quantity, minimum quantity, session, firm, account and its missing
/// shards as a count and ints, in id order) and every shard's day (a count, then each shard, closed
/// date, whether at a starting point, starting point and first close date, in shard order).
///
/// Thread safety: static methods and immutable values.
public final class ReadBackProtocol {

    /// The stream on which a replica takes gateways' requests.
    public static final int STREAM_ID = 4212;
    /// The version of this protocol. It also covers the client block's version and the output
    /// record's format, as a checkpoint's version does. T-0522 (ADR 057): 2, with 32-bit sessions
    /// and order ids that carry the producer. T-0584 (ADR 058): 3, with the producer's own
    /// positions and daily volumes in a state, client blocks of version 3, and the totals' ask.
    /// T-0587 (ADR 059): 4, with every shard's kill-switch blocks and breach states in a state, and
    /// each open order's origin record. T-0523 (ADR 061): 5, with the producer's highest venue
    /// command count and outstanding venue commands, and every shard's day, in a state.
    public static final int VERSION = 5;
    /// A message's type: a request.
    public static final int REQUEST = 1;
    /// A message's type: a part of an answer.
    public static final int ANSWER = 2;
    /// Asked: the replica's heading.
    public static final int ASK_HEADING = 1;
    /// Asked: the replica's state as of a fence.
    public static final int ASK_STATE = 2;
    /// Asked: a session's report tail.
    public static final int ASK_TAIL = 3;

    static final int TYPE_OFFSET = 0;
    static final int VERSION_OFFSET = 4;
    static final int CORRELATION_OFFSET = 8;
    static final int ASK_OFFSET = 16;
    static final int ANSWER_STREAM_OFFSET = 20;
    static final int ANSWER_CHANNEL_OFFSET = 24;
    static final int STATUS_OFFSET = 16;
    static final int TOTAL_OFFSET = 20;
    static final int CHUNK_OFFSET_OFFSET = 28;
    static final int CHUNK_LENGTH_OFFSET = 36;
    static final int CHUNK_BYTES_OFFSET = 40;
    /// The most bytes of a body in one message.
    static final int CHUNK_LENGTH = 32 * 1024;
    /// The longest request body: a tail's, with a `SenderCompID` and a place for each shard.
    static final int MAX_REQUEST_BODY = 4096;

    private ReadBackProtocol() {
    }

    /// How a replica answered.
    public enum Status {
        /// The answer's body follows.
        OK(0),
        /// The replica is of another version of this protocol.
        OTHER_VERSION(1),
        /// A state was asked as of a fence that is not the producer's latest fence record that the
        /// replica has applied in every shard: it has not reached it yet, or it reads a stretch of a
        /// restored log that does not have it.
        NOT_AT_FENCE(2),
        /// A tail was asked as of places that the replica has not reached in its own history: it has
        /// not read that far, or it applied the record of that number in another incarnation (it
        /// reads a stretch of a restored log that was abandoned), or it started after that record.
        BEHIND(3),
        /// The replica could not make the answer: it is stopping, or its applying thread did not
        /// take the request in time.
        FAILED(4),
        /// The request cannot be read, or names another number of shards than the replica reads.
        BAD_REQUEST(5),
        /// No answer came in the time allowed (a client's own status; never sent).
        NO_ANSWER(6);

        private final int code;

        Status(final int codeArg) {
            this.code = codeArg;
        }

        /// The status's code on the wire.
        ///
        /// @return the code
        public int code() {
            return code;
        }

        /// The status of a code.
        ///
        /// @param code the code read
        /// @return the status; [#FAILED] for a code that this release does not know
        public static Status of(final int code) {
            for (final Status status : values()) {
                if (status.code == code) {
                    return status;
                }
            }
            return FAILED;
        }
    }

    /// A shard's record, named by its identity.
    ///
    /// @param incarnation the record's incarnation
    /// @param recordNumber the record's number; 0 for no record
    public record RecordId(long incarnation, long recordNumber) {

        /// No record of the shard.
        public static final RecordId NONE = new RecordId(0L, 0L);
    }

    /// A replica's heading.
    ///
    /// @param ready whether the replica is ready (ADR 055, section 10)
    /// @param incomplete whether its state is incomplete: orders from before its first record have
    ///        no record
    /// @param clOrdIdRetentionNanos its retention of used `ClOrdID`s
    /// @param reportHoldNanos its hold of reports in a logged-on session's tail
    /// @param places the place that it has applied in each shard; [RecordId#NONE] for none
    public record Heading(boolean ready, boolean incomplete, long clOrdIdRetentionNanos, long reportHoldNanos,
            List<RecordId> places) {

        /// Copies the list.
        public Heading {
            places = List.copyOf(places);
        }
    }

    /// One open order's record, as a gateway reads it back.
    public static final class Order {
        private final int shard;
        private final long orderId;
        private final boolean suspended;
        private final ReadBackState.After now;
        private final String senderCompId;
        private final long originRecord;

        Order(final int shardArg, final long orderIdArg, final boolean suspendedArg, final ReadBackState.After nowArg,
                final String senderCompIdArg, final long originRecordArg) {
            this.shard = shardArg;
            this.orderId = orderIdArg;
            this.suspended = suspendedArg;
            this.now = nowArg;
            this.senderCompId = senderCompIdArg;
            this.originRecord = originRecordArg;
        }

        /// T-0587 (ADR 059, section 3): the number of the first output record of the order's entry
        /// in its shard (its origin, ADR 055): a gateway sweeps the order if a block of its target in
        /// the shard began before it.
        ///
        /// @return the record number
        public long originRecord() {
            return originRecord;
        }

        /// The shard whose log holds the order.
        ///
        /// @return the shard
        public int shard() {
            return shard;
        }

        /// The order's id.
        ///
        /// @return the order id
        public long orderId() {
            return orderId;
        }

        /// Whether the order is suspended.
        ///
        /// @return `true` for a suspended order
        public boolean suspended() {
            return suspended;
        }

        /// The order as it is: its quantities, the value of its fills, its `ClOrdID`s and the client
        /// block in force.
        ///
        /// @return the order
        public ReadBackState.After now() {
            return now;
        }

        /// The session's `SenderCompID`.
        ///
        /// @return the sender
        public String senderCompId() {
            return senderCompId;
        }
    }

    /// A used `ClOrdID`, as a gateway reads it back.
    ///
    /// @param senderCompId the session's `SenderCompID`
    /// @param clOrdId the `ClOrdID`
    /// @param shard the shard whose log holds the request
    /// @param orderId the order that the request made or named
    /// @param closed whether that order has closed
    /// @param closedAt the shard's log time when it closed
    public record UsedClOrdId(String senderCompId, String clOrdId, int shard, long orderId, boolean closed,
            long closedAt) {
    }

    /// A replica's state as of a fence: everything of one producer, and every shard's blocks, breach
    /// states and day.
    ///
    /// @param heading the replica's heading when the state was taken: its places are the state's
    /// @param highestCount the highest count (the low 48 bits) among the order ids of the
    ///        producer's entries with a client block, over every shard
    /// @param orders every open record of the producer, suspended ones included
    /// @param used every used `ClOrdID` of the producer
    /// @param positions T-0584: the producer's rows of the replica's positions
    /// @param volumes T-0584: the producer's rows of the replica's daily volumes
    /// @param blocks T-0587: every shard's blocked kill-switch targets, of every producer, in the
    ///        order of shard, scope and target
    /// @param breaches T-0587: every shard's breach states, of every firm, in the order of shard,
    ///        firm and limit
    /// @param highestVenueCount T-0523: the highest count among the producer's venue marks in every
    ///        shard; 0 if no shard reported a venue command of the producer
    /// @param venueCommands T-0523: the producer's outstanding venue commands, in id order
    /// @param days T-0523: every shard's day, in shard order
    public record State(Heading heading, long highestCount, List<Order> orders, List<UsedClOrdId> used,
            List<OwnPosition> positions, List<OwnVolume> volumes, List<KillSwitchBlock> blocks,
            List<BreachState> breaches, long highestVenueCount, List<VenueCommand> venueCommands,
            List<ShardDay> days) {

        /// Copies the lists.
        public State {
            orders = List.copyOf(orders);
            used = List.copyOf(used);
            positions = List.copyOf(positions);
            volumes = List.copyOf(volumes);
            blocks = List.copyOf(blocks);
            breaches = List.copyOf(breaches);
            venueCommands = List.copyOf(venueCommands);
            days = List.copyOf(days);
        }

        /// A state with no venue commands or days.
        ///
        /// @param headingArg the heading
        /// @param highestCountArg the highest count
        /// @param ordersArg the open records
        /// @param usedArg the used `ClOrdID`s
        /// @param positionsArg the producer's positions
        /// @param volumesArg the producer's daily volumes
        /// @param blocksArg the blocked kill-switch targets
        /// @param breachesArg the breach states
        public State(final Heading headingArg, final long highestCountArg, final List<Order> ordersArg,
                final List<UsedClOrdId> usedArg, final List<OwnPosition> positionsArg,
                final List<OwnVolume> volumesArg, final List<KillSwitchBlock> blocksArg,
                final List<BreachState> breachesArg) {
            this(headingArg, highestCountArg, ordersArg, usedArg, positionsArg, volumesArg, blocksArg, breachesArg,
                    0L, List.of(), List.of());
        }

        /// A state with no blocks, breach states, venue commands or days.
        ///
        /// @param headingArg the heading
        /// @param highestCountArg the highest count
        /// @param ordersArg the open records
        /// @param usedArg the used `ClOrdID`s
        /// @param positionsArg the producer's positions
        /// @param volumesArg the producer's daily volumes
        public State(final Heading headingArg, final long highestCountArg, final List<Order> ordersArg,
                final List<UsedClOrdId> usedArg, final List<OwnPosition> positionsArg,
                final List<OwnVolume> volumesArg) {
            this(headingArg, highestCountArg, ordersArg, usedArg, positionsArg, volumesArg, List.of(), List.of());
        }

        /// A state with no positions, daily volumes, blocks, breach states, venue commands or days.
        ///
        /// @param headingArg the heading
        /// @param highestCountArg the highest count
        /// @param ordersArg the open records
        /// @param usedArg the used `ClOrdID`s
        public State(final Heading headingArg, final long highestCountArg, final List<Order> ordersArg,
                final List<UsedClOrdId> usedArg) {
            this(headingArg, highestCountArg, ordersArg, usedArg, List.of(), List.of());
        }
    }

    /// T-0523 (ADR 061, section 1): a venue command of the asking producer that some shard has
    /// reported and some shard does not have (its mark for the producer is below the id), as its
    /// first record rebuilds it. The gateway sends it again, with its own id, to the missing shards.
    ///
    /// @param id the venue command id
    /// @param commandType the command's type (`CommandType`'s wire value)
    /// @param instrumentId the instrument: −1
    /// @param price the price field: a `CLOSE_DAY`'s date
    /// @param quantity the quantity field: 1 for a start, a release's scope, a state's target
    /// @param displayQuantity the display quantity: a state transition's sub-phase
    /// @param minQuantity the minimum quantity: a state transition's marker
    /// @param sessionId a session kill switch's target
    /// @param firmId a firm kill switch's target
    /// @param accountId an account kill switch's target
    /// @param missingShards the shards whose mark is below the id, ascending
    public record VenueCommand(long id, int commandType, int instrumentId, long price, long quantity,
            long displayQuantity, long minQuantity, int sessionId, int firmId, int accountId,
            List<Integer> missingShards) {

        /// Copies the list.
        public VenueCommand {
            missingShards = List.copyOf(missingShards);
        }
    }

    /// T-0523 (ADR 061, section 2): a shard's day, as its latest `DAY_CLOSED` record left it.
    ///
    /// @param shard the shard
    /// @param closedDate the last date it closed (`yyyymmdd`); 0 if none
    /// @param atStart whether that date was set by a start with no close after it
    /// @param startDate the shard's starting point; 0 if none
    /// @param firstClosedDate its first close date; 0 if none
    public record ShardDay(int shard, long closedDate, boolean atStart, long startDate, long firstClosedDate) {
    }

    /// T-0587 (ADR 059, sections 3 and 6): a target that a shard holds blocked by a kill switch, as
    /// its records left it at the state's place. A gateway installs it, and sweeps its own open
    /// orders of the target whose origin in the shard is after [#firstRecord].
    ///
    /// @param shard the shard
    /// @param scope the kill switch's scope
    /// @param target the session, firm or account
    /// @param latestRecord the number of the shard's latest record of the target
    /// @param firstRecord the number of the record that began its continuous block
    public record KillSwitchBlock(int shard, KillSwitchScope scope, int target, long latestRecord,
            long firstRecord) {
    }

    /// T-0587 (ADR 059, sections 3, 5 and 6): a firm's breach state of one limit in one shard, as the
    /// shard's latest record of it left it at the state's place.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @param bits the limit's bit set of active levels
    /// @param action the limit's own action
    /// @param gapNanos the throttle's gap, in nanoseconds; 0 if none
    /// @param operatorLimit the highest limit under which an active `operator` level was set
    /// @param digest the digest of the list of levels that the bits index
    /// @param latestRecord the number of the latest record
    /// @param refusingSince the number of the record that began the firm's unbroken refusing interval
    ///        in the shard, over both limits ([BreachAction#REJECT_NEW] or stronger; T-0587 review);
    ///        0 when this limit's state is not refusing
    public record BreachState(int shard, int firm, BreachLimit limit, long bits, BreachAction action, long gapNanos,
            long operatorLimit, long digest, long latestRecord, long refusingSince) {
    }

    /// T-0584 (ADR 058, section 4): a row of the producer's own positions.
    ///
    /// @param account the account
    /// @param instrument the instrument
    /// @param bought the quantity bought
    /// @param sold the quantity sold
    public record OwnPosition(int account, int instrument, long bought, long sold) {
    }

    /// T-0584 (ADR 058, section 4): a row of the producer's own daily volumes, for one shard.
    ///
    /// @param account the account
    /// @param instrument the instrument
    /// @param shard the shard whose output carried the fills
    /// @param quantity the day's quantity
    /// @param notional the day's notional
    public record OwnVolume(int account, int instrument, int shard, long quantity, long notional) {
    }

    /// One report of a session's tail, with its shard.
    ///
    /// @param shard the shard
    /// @param report the report
    public record TailReport(int shard, ReadBackState.Report report) {
    }

    /// An answer.
    ///
    /// @param status how the replica answered
    /// @param value the answer's value if the status is [Status#OK], else `null`
    /// @param <T> the value's type
    public record Answer<T>(Status status, @Nullable T value) {
    }

    // --- Requests' bodies ---

    static byte[] stateRequest(final int producerId, final List<RecordId> fences) {
        return bytes(out -> {
            out.writeInt(producerId);
            writeIds(out, fences);
        });
    }

    static byte[] tailRequest(final String senderCompId, final List<RecordId> places) {
        return bytes(out -> {
            writeText(out, senderCompId);
            writeIds(out, places);
        });
    }

    private static void writeIds(final DataOutputStream out, final List<RecordId> ids) throws IOException {
        out.writeInt(ids.size());
        for (final RecordId id : ids) {
            out.writeLong(id.incarnation());
            out.writeLong(id.recordNumber());
        }
    }

    static List<RecordId> readIds(final DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > MAX_REQUEST_BODY / (2 * Long.BYTES)) {
            throw new IOException("a request that names " + count + " shards");
        }
        List<RecordId> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long incarnation = in.readLong();
            ids.add(new RecordId(incarnation, in.readLong()));
        }
        return ids;
    }

    // --- Answers' bodies, made on the applying thread ---

    /// The heading of a state.
    static Heading headingOf(final OrderRecords state, final boolean ready) {
        List<RecordId> places = new ArrayList<>(state.shardCount());
        for (int shard = 0; shard < state.shardCount(); shard++) {
            Place place = state.place(shard);
            places.add(place == null ? RecordId.NONE : new RecordId(place.incarnation(), place.recordNumber()));
        }
        return new Heading(ready, !state.incomplete().isEmpty(), state.readBack().clOrdIdRetentionNanos(),
                state.readBack().reportHoldNanos(), places);
    }

    static byte[] heading(final OrderRecords state, final boolean ready) {
        return bytes(out -> writeHeading(out, headingOf(state, ready)));
    }

    /// Whether the fences that a gateway names are the producer's latest fence records that the
    /// state has applied, in every shard.
    static boolean atFences(final OrderRecords state, final int producerId, final List<RecordId> fences) {
        if (fences.size() != state.shardCount()) {
            return false;
        }
        for (int shard = 0; shard < fences.size(); shard++) {
            ReadBackState.Producer producer = state.readBack().producerOf(shard, producerId);
            RecordId fence = fences.get(shard);
            if (producer == null || fence.recordNumber() == 0L || producer.fenceRecord() != fence.recordNumber()
                    || producer.fenceIncarnation() != fence.incarnation()) {
                return false;
            }
        }
        return true;
    }

    static byte[] state(final OrderRecords state, final boolean ready, final int producerId) {
        ReadBackState readBack = state.readBack();
        long highest = 0L;
        for (int shard = 0; shard < state.shardCount(); shard++) {
            ReadBackState.Producer producer = readBack.producerOf(shard, producerId);
            highest = Math.max(highest, producer == null ? 0L : producer.highestCount());
        }
        long highestCount = highest;
        List<OrderRecord> orders = new ArrayList<>();
        for (final OrderRecord record : state.all()) {
            if (record.origin().producerId() == producerId) {
                orders.add(record);
            }
        }
        return bytes(out -> {
            writeHeading(out, headingOf(state, ready));
            out.writeLong(highestCount);
            out.writeInt(orders.size());
            for (final OrderRecord record : orders) {
                out.writeInt(record.shard());
                out.writeLong(record.orderId());
                out.writeBoolean(record.suspended());
                writeText(out, record.senderCompId());
                writeAfter(out, ReadBackState.After.of(record));
                out.writeLong(record.firstRecordNumber()); // T-0587: the origin, for the sweep
            }
            List<Map.Entry<ReadBackState.UsedKey, ReadBackState.Used>> used = new ArrayList<>();
            for (final Map.Entry<ReadBackState.UsedKey, ReadBackState.Used> entry : readBack.used().entrySet()) {
                if (entry.getValue().producerId() == producerId) {
                    used.add(entry);
                }
            }
            out.writeInt(used.size());
            for (final Map.Entry<ReadBackState.UsedKey, ReadBackState.Used> entry : used) {
                writeText(out, entry.getKey().senderCompId());
                writeText(out, entry.getKey().clOrdId());
                out.writeInt(entry.getKey().shard());
                out.writeLong(entry.getKey().orderId());
                out.writeBoolean(entry.getValue().closed());
                out.writeLong(entry.getValue().closedAt());
            }
            writeOwnTotals(out, state.totals(), producerId);
            state.blockStates().write(out); // T-0587
            writeVenue(out, state.venueCommands(), producerId); // T-0523
        });
    }

    /// T-0523: the producer's highest venue count, its outstanding venue commands, every shard's day.
    private static void writeVenue(final DataOutputStream out, final VenueCommands venue, final int producerId)
            throws IOException {
        out.writeLong(venue.highestCount(producerId));
        List<VenueCommand> commands = venue.outstanding(producerId);
        out.writeInt(commands.size());
        for (final VenueCommand command : commands) {
            out.writeLong(command.id());
            out.writeInt(command.commandType());
            out.writeInt(command.instrumentId());
            out.writeLong(command.price());
            out.writeLong(command.quantity());
            out.writeLong(command.displayQuantity());
            out.writeLong(command.minQuantity());
            out.writeInt(command.sessionId());
            out.writeInt(command.firmId());
            out.writeInt(command.accountId());
            out.writeInt(command.missingShards().size());
            for (final int shard : command.missingShards()) {
                out.writeInt(shard);
            }
        }
        List<ShardDay> days = venue.days();
        out.writeInt(days.size());
        for (final ShardDay day : days) {
            out.writeInt(day.shard());
            out.writeLong(day.closedDate());
            out.writeBoolean(day.atStart());
            out.writeLong(day.startDate());
            out.writeLong(day.firstClosedDate());
        }
    }

    private static List<VenueCommand> readVenueCommands(final DataInputStream in) throws IOException {
        int count = in.readInt();
        List<VenueCommand> commands = new ArrayList<>(Math.max(0, Math.min(count, 1 << 16)));
        for (int i = 0; i < count; i++) {
            long id = in.readLong();
            int type = in.readInt();
            int instrument = in.readInt();
            long price = in.readLong();
            long quantity = in.readLong();
            long display = in.readLong();
            long min = in.readLong();
            int session = in.readInt();
            int firm = in.readInt();
            int account = in.readInt();
            int missingCount = in.readInt();
            List<Integer> missing = new ArrayList<>(Math.max(0, Math.min(missingCount, 1 << 12)));
            for (int j = 0; j < missingCount; j++) {
                missing.add(in.readInt());
            }
            commands.add(new VenueCommand(id, type, instrument, price, quantity, display, min, session, firm, account,
                    missing));
        }
        return commands;
    }

    private static List<ShardDay> readDays(final DataInputStream in) throws IOException {
        int count = in.readInt();
        List<ShardDay> days = new ArrayList<>(Math.max(0, Math.min(count, 1 << 12)));
        for (int i = 0; i < count; i++) {
            int shard = in.readInt();
            long closed = in.readLong();
            boolean atStart = in.readBoolean();
            long start = in.readLong();
            days.add(new ShardDay(shard, closed, atStart, start, in.readLong()));
        }
        return days;
    }

    private static List<KillSwitchBlock> readBlocks(final DataInputStream in) throws IOException {
        int count = in.readInt();
        List<KillSwitchBlock> blocks = new ArrayList<>(Math.max(0, Math.min(count, 1 << 16)));
        for (int i = 0; i < count; i++) {
            int shard = in.readInt();
            int scopeWire = in.readByte();
            KillSwitchScope scope = KillSwitchScope.fromWireValue(scopeWire);
            if (scope == null) {
                throw new IOException("a kill switch of scope " + scopeWire);
            }
            int target = in.readInt();
            long latest = in.readLong();
            blocks.add(new KillSwitchBlock(shard, scope, target, latest, in.readLong()));
        }
        return blocks;
    }

    private static List<BreachState> readBreaches(final DataInputStream in) throws IOException {
        int count = in.readInt();
        List<BreachState> breaches = new ArrayList<>(Math.max(0, Math.min(count, 1 << 16)));
        for (int i = 0; i < count; i++) {
            int shard = in.readInt();
            int firm = in.readInt();
            int limitWire = in.readByte();
            long bits = in.readLong();
            int actionWire = in.readByte();
            BreachLimit limit = BreachLimit.fromWireValue(limitWire);
            BreachAction action = BreachAction.fromWireValue(actionWire);
            if (limit == null || action == null) {
                throw new IOException("a breach state of limit " + limitWire + " and action " + actionWire);
            }
            long gap = in.readLong();
            long operatorLimit = in.readLong();
            long digest = in.readLong();
            long latest = in.readLong();
            breaches.add(new BreachState(shard, firm, limit, bits, action, gap, operatorLimit, digest, latest,
                    in.readLong()));
        }
        return breaches;
    }

    /// T-0584: the producer's own rows of the positions and the daily volumes. T-0617 (ADR 067, section 10):
    /// never RFQ's ([Totals#RFQ_PRODUCER]), which no gateway has.
    private static void writeOwnTotals(final DataOutputStream out, final Totals totals, final int producerId)
            throws IOException {
        if (producerId == Totals.RFQ_PRODUCER) {
            out.writeInt(0);
            out.writeInt(0);
            return;
        }
        List<Map.Entry<Totals.PositionKey, Totals.Values>> positions = new ArrayList<>();
        for (final Map.Entry<Totals.PositionKey, Totals.Values> row : totals.positions().entrySet()) {
            if (row.getKey().producer() == producerId) {
                positions.add(row);
            }
        }
        out.writeInt(positions.size());
        for (final Map.Entry<Totals.PositionKey, Totals.Values> row : positions) {
            out.writeInt(row.getKey().account());
            out.writeInt(row.getKey().instrument());
            out.writeLong(row.getValue().first());
            out.writeLong(row.getValue().second());
        }
        List<Map.Entry<Totals.VolumeKey, Totals.Values>> volumes = new ArrayList<>();
        for (final Map.Entry<Totals.VolumeKey, Totals.Values> row : totals.volumes().entrySet()) {
            if (row.getKey().producer() == producerId) {
                volumes.add(row);
            }
        }
        out.writeInt(volumes.size());
        for (final Map.Entry<Totals.VolumeKey, Totals.Values> row : volumes) {
            out.writeInt(row.getKey().account());
            out.writeInt(row.getKey().instrument());
            out.writeInt(row.getKey().shard());
            out.writeLong(row.getValue().first());
            out.writeLong(row.getValue().second());
        }
    }

    /// Whether the state has reached the places that a gateway names, in its own history: the
    /// record at each place is one that the state applied in the incarnation that the gateway
    /// names. A state that reads an abandoned stretch of a restored log holds other records under
    /// the same numbers, and has not reached the gateway's place, however far it has read.
    static boolean reached(final OrderRecords state, final List<RecordId> places) {
        if (places.size() != state.shardCount()) {
            return false;
        }
        for (int shard = 0; shard < places.size(); shard++) {
            RecordId asked = places.get(shard);
            if (asked.recordNumber() == 0L) {
                continue; // the gateway has read nothing of the shard
            }
            Place place = state.place(shard);
            if (place == null || place.recordNumber() < asked.recordNumber()
                    || state.readBack().incarnationAt(shard, asked.recordNumber()) != asked.incarnation()) {
                return false;
            }
        }
        return true;
    }

    /// A session's tail as of a gateway's places: in each shard, the reports up to the gateway's
    /// place there. The later ones reach the gateway on the shard's output.
    static byte[] tail(final OrderRecords state, final String senderCompId, final List<RecordId> places) {
        state.readBack().settle();
        List<TailReport> reports = new ArrayList<>();
        for (int shard = 0; shard < state.shardCount(); shard++) {
            ReadBackState.Session session = state.readBack().session(shard, senderCompId);
            if (session == null) {
                continue;
            }
            long through = places.get(shard).recordNumber();
            for (final ReadBackState.Report report : session.tail()) {
                if (report.recordNumber() <= through) {
                    reports.add(new TailReport(shard, report));
                }
            }
        }
        return bytes(out -> {
            out.writeInt(reports.size());
            for (final TailReport tail : reports) {
                ReadBackState.Report report = tail.report();
                out.writeInt(tail.shard());
                out.writeLong(report.recordNumber());
                out.writeLong(report.incarnation());
                out.writeLong(report.time());
                writeBytes(out, report.recordBytes());
                writeAfter(out, report.after());
            }
        });
    }

    // --- Answers' bodies, read by a client ---

    static Heading readHeading(final byte[] body) {
        return read(body, ReadBackProtocol::readHeading);
    }

    static State readState(final byte[] body) {
        return read(body, in -> {
            Heading heading = readHeading(in);
            long highestCount = in.readLong();
            int count = in.readInt();
            List<Order> orders = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int shard = in.readInt();
                long orderId = in.readLong();
                boolean suspended = in.readBoolean();
                String sender = readText(in);
                ReadBackState.After after = readAfter(in);
                orders.add(new Order(shard, orderId, suspended, after, sender, in.readLong()));
            }
            int usedCount = in.readInt();
            List<UsedClOrdId> used = new ArrayList<>(usedCount);
            for (int i = 0; i < usedCount; i++) {
                String sender = readText(in);
                String clOrdId = readText(in);
                int shard = in.readInt();
                long orderId = in.readLong();
                boolean closed = in.readBoolean();
                used.add(new UsedClOrdId(sender, clOrdId, shard, orderId, closed, in.readLong()));
            }
            int positionCount = in.readInt();
            List<OwnPosition> positions = new ArrayList<>(positionCount);
            for (int i = 0; i < positionCount; i++) {
                int account = in.readInt();
                int instrument = in.readInt();
                long bought = in.readLong();
                positions.add(new OwnPosition(account, instrument, bought, in.readLong()));
            }
            int volumeCount = in.readInt();
            List<OwnVolume> volumes = new ArrayList<>(volumeCount);
            for (int i = 0; i < volumeCount; i++) {
                int account = in.readInt();
                int instrument = in.readInt();
                int shard = in.readInt();
                long quantity = in.readLong();
                volumes.add(new OwnVolume(account, instrument, shard, quantity, in.readLong()));
            }
            List<KillSwitchBlock> blocks = readBlocks(in);
            List<BreachState> breaches = readBreaches(in);
            long highestVenueCount = in.readLong();
            List<VenueCommand> venueCommands = readVenueCommands(in);
            return new State(heading, highestCount, orders, used, positions, volumes, blocks, breaches,
                    highestVenueCount, venueCommands, readDays(in));
        });
    }

    static List<TailReport> readTail(final byte[] body) {
        return read(body, in -> {
            int count = in.readInt();
            List<TailReport> reports = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int shard = in.readInt();
                long recordNumber = in.readLong();
                long incarnation = in.readLong();
                long time = in.readLong();
                byte[] record = readBytes(in);
                reports.add(new TailReport(shard, new ReadBackState.Report(recordNumber, incarnation, time, record,
                        readAfter(in))));
            }
            return List.copyOf(reports);
        });
    }

    private static void writeHeading(final DataOutputStream out, final Heading heading) throws IOException {
        out.writeBoolean(heading.ready());
        out.writeBoolean(heading.incomplete());
        out.writeLong(heading.clOrdIdRetentionNanos());
        out.writeLong(heading.reportHoldNanos());
        writeIds(out, heading.places());
    }

    private static Heading readHeading(final DataInputStream in) throws IOException {
        boolean ready = in.readBoolean();
        boolean incomplete = in.readBoolean();
        long retention = in.readLong();
        long hold = in.readLong();
        int count = in.readInt();
        List<RecordId> places = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long incarnation = in.readLong();
            places.add(new RecordId(incarnation, in.readLong()));
        }
        return new Heading(ready, incomplete, retention, hold, places);
    }

    private static void writeAfter(final DataOutputStream out, final ReadBackState.After after) throws IOException {
        out.writeLong(after.openQuantity());
        out.writeLong(after.doneQuantity());
        out.writeLong(after.fillValue());
        writeText(out, after.clOrdId());
        writeText(out, after.previousClOrdId());
        writeBytes(out, after.blockBytes());
    }

    private static ReadBackState.After readAfter(final DataInputStream in) throws IOException {
        long open = in.readLong();
        long done = in.readLong();
        long value = in.readLong();
        String clOrdId = readText(in);
        String previous = readText(in);
        return new ReadBackState.After(open, done, value, clOrdId, previous, readBytes(in));
    }

    static void writeText(final DataOutputStream out, final String text) throws IOException {
        writeBytes(out, text.getBytes(StandardCharsets.ISO_8859_1));
    }

    static String readText(final DataInputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.ISO_8859_1);
    }

    private static void writeBytes(final DataOutputStream out, final byte[] bytes) throws IOException {
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static byte[] readBytes(final DataInputStream in) throws IOException {
        byte[] bytes = new byte[in.readUnsignedShort()];
        in.readFully(bytes);
        return bytes;
    }

    /// Writes a body.
    @FunctionalInterface
    private interface Writer {
        void write(DataOutputStream out) throws IOException;
    }

    /// Reads a body.
    @FunctionalInterface
    private interface Reader<T> {
        T read(DataInputStream in) throws IOException;
    }

    private static byte[] bytes(final Writer writer) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            writer.write(out);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private static <T> T read(final byte[] body, final Reader<T> reader) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            return reader.read(in);
        } catch (final IOException e) {
            throw new UncheckedIOException("an answer's body cannot be read", e);
        }
    }
}
