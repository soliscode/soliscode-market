/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.aggregation.ReadBackProtocol.ShardDay;
import com.soliscode.market.aggregation.ReadBackProtocol.VenueCommand;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static com.soliscode.market.aggregation.RecordFeed.CANCEL;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/// T-0523 (ADR 061, sections 1, 2 and 4): a replica's `DAY_CLOSED` handling, each shard's day, and the
/// venue marks and outstanding venue commands made from the shards' records; a checkpoint and a
/// read-back's state keep them.
@Tag("unit")
class VenueCommandsTest {

    private static final int GATEWAY = 5;
    private static final int OTHER = 6;
    private static final int EPOCH = 2;
    private static final long DAY = 20_261_204L;
    private static final long NEXT = 20_261_205L;
    private static final Totals.VolumeKey VOLUME = new Totals.VolumeKey(7, 4, GATEWAY, 0);

    @TempDir
    private Path dir;

    private final RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));

    private VenueCommands venue() {
        return feed.records().venueCommands();
    }

    private static long id(final int producer, final long count) {
        return VenueCommandIds.of(producer, count);
    }

    private void apply(final int shard, final MutableMatchingEvent event) {
        feed.event(shard, command(9, 1, 50, 0, null), event);
    }

    private static MutableMatchingEvent killSwitch(final KillSwitchScope scope, final int target, final boolean block,
            final long id) {
        return new MutableMatchingEvent().eventType(EventType.KILL_SWITCH_ACK.wireValue()).orderId(target)
                .execType(scope.wireValue()).fillPrice(block ? 1L : 0L).fillId(id).clOrdId("");
    }

    private static MutableMatchingEvent stateAck(final int target, final long subPhase, final long marker,
            final long id) {
        return new MutableMatchingEvent().eventType(EventType.STATE_ACK.wireValue()).execType(target)
                .fillQuantity(subPhase).fillPrice(marker).fillId(id).clOrdId("");
    }

    private static MutableMatchingEvent closed(final int outcome, final long date, final long before,
            final long after, final long id, final long start, final long first) {
        return RecordFeed.dayClosed(outcome, date, before, after, id).receiptTimestampNs(start).orderId(first);
    }

    /// A logged-off session's order with a fill on shard 0, so that the shard has a daily volume and a tail.
    private void dayOfTrading() {
        feed.logon(0, GATEWAY, EPOCH, 10, 1, "S1");
        feed.order(0, GATEWAY, EPOCH, 11, RecordFeed.counted(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100,
                Side.BUY.wireValue(), 7, 100_000L, true, NotionalBasis.DEFAULT));
        feed.event(0, command(OTHER, EPOCH, 12, CANCEL, null), exec(40, ExecType.PARTIAL_FILL, 10, 1_000L, 90, ""));
        feed.logoff(0, GATEWAY, EPOCH, 13, 1, "S1");
    }

    private int tailSize() {
        feed.readBack().settle();
        ReadBackState.Session session = feed.readBack().session(0, "S1");
        return session == null ? 0 : session.tail().size();
    }

    @Test
    @DisplayName("only a closed DAY_CLOSED resets the shard's daily volumes and logged-off tails: already, started "
            + "and already at a start change nothing")
    void onlyClosedEndsTheDay() {
        dayOfTrading();
        assertThat(feed.records().totals().volumes()).containsKey(VOLUME);
        assertThat(tailSize()).isEqualTo(2);

        apply(0, RecordFeed.dayEnd(DayClose.ALREADY));
        apply(0, RecordFeed.dayEnd(DayClose.STARTED));
        apply(0, RecordFeed.dayEnd(DayClose.ALREADY_AT_START));
        assertThat(feed.records().totals().volumes()).as("not a day end").containsKey(VOLUME);
        assertThat(tailSize()).as("not a day end").isEqualTo(2);

        apply(0, RecordFeed.dayEnd(DayClose.CLOSED));
        assertThat(feed.records().totals().volumes()).isEmpty();
        assertThat(tailSize()).isZero();
    }

    @Test
    @DisplayName("each shard's day follows its DAY_CLOSED records; a shard of none has a day of zeros")
    void theShardDaysFollowTheRecords() {
        assertThat(venue().days()).containsExactly(new ShardDay(0, 0L, false, 0L, 0L),
                new ShardDay(1, 0L, false, 0L, 0L));

        apply(1, closed(DayClose.STARTED, DAY, 0L, DAY, 0L, DAY, 0L));
        assertThat(venue().days()).containsExactly(new ShardDay(0, 0L, false, 0L, 0L),
                new ShardDay(1, DAY, true, DAY, 0L));

        apply(1, closed(DayClose.ALREADY_AT_START, DAY, DAY, DAY, 0L, DAY, 0L));
        assertThat(venue().days().get(1)).isEqualTo(new ShardDay(1, DAY, true, DAY, 0L));

        apply(1, closed(DayClose.CLOSED, NEXT, DAY, NEXT, 0L, DAY, NEXT));
        assertThat(venue().days().get(1)).isEqualTo(new ShardDay(1, NEXT, false, DAY, NEXT));

        apply(1, closed(DayClose.ALREADY, DAY, NEXT, NEXT, 0L, DAY, NEXT));
        assertThat(venue().days().get(1)).isEqualTo(new ShardDay(1, NEXT, false, DAY, NEXT));
        assertThat(venue().outstanding()).as("id 0 is no venue command").isEmpty();
    }

    @Test
    @DisplayName("a command that one of two shards reported is outstanding with the other missing; once both "
            + "have it, it is dropped")
    void outstandingUntilEveryShardHasIt() {
        long first = id(GATEWAY, 1);
        apply(0, killSwitch(KillSwitchScope.FIRM, 3, true, first));

        assertThat(venue().outstanding(GATEWAY)).containsExactly(new VenueCommand(first,
                CommandType.KILL_SWITCH_FIRM.wireValue(), -1, 0L, 0L, 0L, 0L, 0, 3, 0, List.of(1)));
        assertThat(venue().marks(GATEWAY)).containsExactly(first, 0L);

        apply(1, killSwitch(KillSwitchScope.FIRM, 3, true, first));
        assertThat(venue().outstanding()).isEmpty();
        assertThat(venue().marks(GATEWAY)).containsExactly(first, first);
    }

    @Test
    @DisplayName("a shard has every id at or below its mark: a later id drops the earlier ones it passes")
    void aMarkCoversTheEarlierIds() {
        apply(0, stateAck(2, 0L, 0L, id(GATEWAY, 1)));
        apply(0, stateAck(3, 0L, 0L, id(GATEWAY, 2)));
        apply(0, stateAck(4, 0L, 0L, id(GATEWAY, 3)));
        assertThat(venue().outstanding(GATEWAY)).extracting(VenueCommand::id)
                .containsExactly(id(GATEWAY, 1), id(GATEWAY, 2), id(GATEWAY, 3));

        apply(1, stateAck(3, 0L, 0L, id(GATEWAY, 2)));
        assertThat(venue().outstanding(GATEWAY)).extracting(VenueCommand::id).containsExactly(id(GATEWAY, 3));
        assertThat(venue().outstanding(GATEWAY).get(0).missingShards()).containsExactly(1);
    }

    @Test
    @DisplayName("marks are each producer's: one producer's commands neither cover nor show among another's")
    void marksArePerProducer() {
        apply(0, killSwitch(KillSwitchScope.SESSION, 9, true, id(GATEWAY, 4)));
        apply(1, killSwitch(KillSwitchScope.SESSION, 9, true, id(OTHER, 7)));

        assertThat(venue().outstanding(GATEWAY)).extracting(VenueCommand::id, VenueCommand::missingShards)
                .containsExactly(tuple(id(GATEWAY, 4), List.of(1)));
        assertThat(venue().outstanding(OTHER)).extracting(VenueCommand::id, VenueCommand::missingShards)
                .containsExactly(tuple(id(OTHER, 7), List.of(0)));
        assertThat(venue().outstanding(99)).isEmpty();
        assertThat(venue().marks(99)).containsExactly(0L, 0L);
        assertThat(venue().highestCount(GATEWAY)).isEqualTo(4L);
        assertThat(venue().highestCount(OTHER)).isEqualTo(7L);
        assertThat(venue().highestCount(99)).isZero();
    }

    @Test
    @DisplayName("each kind of record rebuilds its command: blocks by scope, releases with the scope in the "
            + "quantity, a close with its date and start, a state transition with its target, sub-phase and marker")
    void eachKindRebuildsItsCommand() {
        apply(0, killSwitch(KillSwitchScope.SESSION, 11, true, id(GATEWAY, 1)));
        apply(0, killSwitch(KillSwitchScope.ACCOUNT, 12, true, id(GATEWAY, 2)));
        apply(0, killSwitch(KillSwitchScope.SESSION, 11, false, id(GATEWAY, 3)));
        apply(0, killSwitch(KillSwitchScope.FIRM, 13, false, id(GATEWAY, 4)));
        apply(0, killSwitch(KillSwitchScope.ACCOUNT, 12, false, id(GATEWAY, 5)));
        apply(0, closed(DayClose.CLOSED, NEXT, DAY, NEXT, id(GATEWAY, 6), 0L, NEXT));
        apply(0, closed(DayClose.STARTED, DAY, 0L, DAY, id(GATEWAY, 7), DAY, 0L));
        apply(0, stateAck(4, 2L, 77L, id(GATEWAY, 8)));

        int release = CommandType.KILL_SWITCH_RELEASE.wireValue();
        int close = CommandType.CLOSE_DAY.wireValue();
        List<Integer> one = List.of(1);
        assertThat(venue().outstanding(GATEWAY)).containsExactly(
                new VenueCommand(id(GATEWAY, 1), CommandType.KILL_SWITCH_SESSION.wireValue(), -1, 0L, 0L, 0L, 0L,
                        11, 0, 0, one),
                new VenueCommand(id(GATEWAY, 2), CommandType.KILL_SWITCH_ACCOUNT.wireValue(), -1, 0L, 0L, 0L, 0L,
                        0, 0, 12, one),
                new VenueCommand(id(GATEWAY, 3), release, -1, 0L, KillSwitchScope.SESSION.wireValue(), 0L, 0L, 11, 0,
                        0, one),
                new VenueCommand(id(GATEWAY, 4), release, -1, 0L, KillSwitchScope.FIRM.wireValue(), 0L, 0L, 0, 13, 0,
                        one),
                new VenueCommand(id(GATEWAY, 5), release, -1, 0L, KillSwitchScope.ACCOUNT.wireValue(), 0L, 0L, 0, 0,
                        12, one),
                new VenueCommand(id(GATEWAY, 6), close, -1, NEXT, 0L, 0L, 0L, 0, 0, 0, one),
                new VenueCommand(id(GATEWAY, 7), close, -1, DAY, 1L, 0L, 0L, 0, 0, 0, one),
                new VenueCommand(id(GATEWAY, 8), CommandType.STATE_TRANSITION.wireValue(), -1, 0L, 4L, 2L, 77L, 0, 0,
                        0, one));
    }

    @Test
    @DisplayName("a start that one shard applied as a close stays a start for the shards that do not have it")
    void aStartStaysAStart() {
        OrderRecords three = new OrderRecords(3, 1_000, 100);
        RecordFeed wide = new RecordFeed(three);
        long start = id(GATEWAY, 1);
        wide.event(0, command(9, 1, 50, 0, null), closed(DayClose.CLOSED, NEXT, DAY, NEXT, start, DAY, NEXT));
        assertThat(three.venueCommands().outstanding(GATEWAY).get(0).quantity()).isZero();

        wide.event(1, command(9, 1, 51, 0, null), closed(DayClose.STARTED, NEXT, 0L, NEXT, start, NEXT, 0L));
        wide.event(1, command(9, 1, 52, 0, null), closed(DayClose.CLOSED, NEXT, 0L, NEXT, start, DAY, NEXT));
        assertThat(three.venueCommands().outstanding(GATEWAY)).extracting(VenueCommand::id, VenueCommand::quantity,
                VenueCommand::missingShards).containsExactly(tuple(start, 1L, List.of(2)));
    }

    @Test
    @DisplayName("a start that every shard reporting it applied as a close is still a start, by the record's side")
    void aStartIsAStartByTheRecordsSide() {
        OrderRecords three = new OrderRecords(3, 1_000, 100);
        RecordFeed wide = new RecordFeed(three);
        long start = id(GATEWAY, 1);
        wide.event(0, command(9, 1, 50, 0, null), closed(DayClose.CLOSED, NEXT, DAY, NEXT, start, DAY, NEXT)
                .attribution(0, 1, 0));
        assertThat(three.venueCommands().outstanding(GATEWAY).get(0).quantity())
                .as("the shard closed, but the command was a start").isEqualTo(1L);
    }

    @Test
    @DisplayName("a checkpoint keeps the days, the marks and the outstanding commands, and gives the same bytes "
            + "again; a replica of more shards reads them with the new shard missing")
    void aCheckpointKeepsThem() throws Exception {
        apply(0, closed(DayClose.CLOSED, NEXT, DAY, NEXT, id(GATEWAY, 1), DAY, NEXT));
        apply(0, killSwitch(KillSwitchScope.FIRM, 3, true, id(OTHER, 2)));
        apply(1, killSwitch(KillSwitchScope.FIRM, 3, true, id(OTHER, 2)));
        apply(1, stateAck(4, 1L, 2L, id(OTHER, 3)));
        Path file = dir.resolve("venue.ckpt");
        CheckpointFile.write(feed.records(), file);

        OrderRecords read = CheckpointFile.read(file, 2);
        assertThat(read.venueCommands().days()).isEqualTo(venue().days());
        assertThat(read.venueCommands().outstanding()).isEqualTo(venue().outstanding());
        assertThat(read.venueCommands().marks(GATEWAY)).containsExactly(venue().marks(GATEWAY));
        assertThat(read.venueCommands().marks(OTHER)).containsExactly(venue().marks(OTHER));
        Path again = dir.resolve("again.ckpt");
        CheckpointFile.write(read, again);
        assertThat(Files.readAllBytes(again)).isEqualTo(Files.readAllBytes(file));

        OrderRecords wider = CheckpointFile.read(file, 3);
        assertThat(wider.venueCommands().days().get(2)).isEqualTo(new ShardDay(2, 0L, false, 0L, 0L));
        assertThat(wider.venueCommands().outstanding(GATEWAY)).extracting(VenueCommand::missingShards)
                .containsExactly(List.of(1, 2));
        assertThat(wider.venueCommands().outstanding(OTHER)).extracting(VenueCommand::id)
                .containsExactly(id(OTHER, 3));
    }

    @Test
    @DisplayName("a read-back's state carries the asking producer's highest venue count and outstanding commands, "
            + "and every shard's day")
    void aReadBackStateCarriesThem() {
        apply(0, closed(DayClose.STARTED, DAY, 0L, DAY, id(GATEWAY, 1), DAY, 0L));
        apply(0, stateAck(4, 1L, 2L, id(GATEWAY, 2)));
        apply(1, stateAck(4, 1L, 2L, id(GATEWAY, 2)));
        apply(1, killSwitch(KillSwitchScope.ACCOUNT, 8, false, id(OTHER, 9)));

        ReadBackProtocol.State five = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true,
                GATEWAY));
        assertThat(five.highestVenueCount()).isEqualTo(2L);
        assertThat(five.venueCommands()).isEqualTo(venue().outstanding(GATEWAY));
        assertThat(five.venueCommands()).isEmpty(); // shard 1 is at id 2, past id 1
        assertThat(five.days()).isEqualTo(venue().days());
        assertThat(five.days().get(0)).isEqualTo(new ShardDay(0, DAY, true, DAY, 0L));

        ReadBackProtocol.State six = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true, OTHER));
        assertThat(six.highestVenueCount()).isEqualTo(9L);
        assertThat(six.venueCommands()).containsExactly(new VenueCommand(id(OTHER, 9),
                CommandType.KILL_SWITCH_RELEASE.wireValue(), -1, 0L, KillSwitchScope.ACCOUNT.wireValue(), 0L, 0L, 0,
                0, 8, List.of(0)));

        ReadBackProtocol.State none = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true, 99));
        assertThat(none.highestVenueCount()).isZero();
        assertThat(none.venueCommands()).isEmpty();
        assertThat(none.days()).hasSize(2);
    }

    @Test
    @DisplayName("a state made by the shorter constructors has no venue commands, no days and a venue count of 0")
    void shorterConstructors() {
        ReadBackProtocol.Heading heading = new ReadBackProtocol.Heading(true, false, 0L, 0L, List.of());
        ReadBackProtocol.State state = new ReadBackProtocol.State(heading, 3L, List.of(), List.of());
        assertThat(state.highestVenueCount()).isZero();
        assertThat(state.venueCommands()).isEmpty();
        assertThat(state.days()).isEmpty();
        assertThat(state.blocks()).isEmpty();
    }
}
