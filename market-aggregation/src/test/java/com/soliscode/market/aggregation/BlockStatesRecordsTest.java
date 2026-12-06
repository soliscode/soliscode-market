/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.aggregation.BlockStates.Block;
import com.soliscode.market.aggregation.BlockStates.BlockKey;
import com.soliscode.market.aggregation.BlockStates.Breach;
import com.soliscode.market.aggregation.BlockStates.BreachKey;
import com.soliscode.market.aggregation.ReadBackProtocol.BreachState;
import com.soliscode.market.aggregation.ReadBackProtocol.KillSwitchBlock;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static com.soliscode.market.aggregation.RecordFeed.command;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

/// T-0587 (ADR 059, sections 3 and 6, and acceptance box 1): the blocks and breach states that a
/// replica's records make, from the shards' `KILL_SWITCH_ACK` and `BREACH_LEVEL_ACK` records, with
/// the record that began each continuous block; a checkpoint keeps them, a read-back's state carries
/// them, and two states that read the same records write the same bytes and the same answers.
@Tag("unit")
class BlockStatesRecordsTest {

    private static final int GATEWAY = 5;
    private static final int OTHER = 6;
    private static final int EPOCH = 2;
    private static final int FIRM = 3;
    private static final BlockKey FIRM_ON_0 = new BlockKey(0, KillSwitchScope.FIRM, FIRM);
    private static final BreachKey RESTING_ON_0 = new BreachKey(0, FIRM, BreachLimit.FIRM_RESTING_ORDERS);
    /// How many steps [#step] has.
    private static final int STEPS = 12;

    @TempDir
    private Path dir;

    private final RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));

    private BlockStates states() {
        return feed.records().blockStates();
    }

    /// A kill switch's record, as part A's `ControlAck` writes it.
    private static MutableMatchingEvent killSwitch(final KillSwitchScope scope, final int target,
            final boolean block) {
        return new MutableMatchingEvent().eventType(EventType.KILL_SWITCH_ACK.wireValue()).orderId(target)
                .execType(scope.wireValue()).fillPrice(block ? 1L : 0L).clOrdId("");
    }

    /// A breach level's record, as part A's `ControlAck` writes it.
    private static MutableMatchingEvent breach(final int firm, final BreachLimit limit, final BreachAction action,
            final long bits, final long gap, final long operatorLimit, final long digest) {
        return new MutableMatchingEvent().eventType(EventType.BREACH_LEVEL_ACK.wireValue()).orderId(firm)
                .execType(limit.wireValue()).fillPrice(action.wireValue()).fillQuantity(bits)
                .cumulativeQuantity(gap).receiptTimestampNs(operatorLimit).fillId(digest).clOrdId("");
    }

    /// T-0588: an operator's release's record, as the clustered service echoes it.
    private static MutableMatchingEvent release(final int firm, final BreachLimit limit) {
        return new MutableMatchingEvent().eventType(EventType.BREACH_RELEASE_ACK.wireValue()).orderId(firm)
                .execType(limit.wireValue()).clOrdId("");
    }

    private long apply(final int shard, final MutableMatchingEvent event) {
        return feed.event(shard, command(GATEWAY, EPOCH, 10, 0, null), event).recordNumber();
    }

    @Test
    @DisplayName("a block starts the continuous block; a repeat moves only the latest record; a release removes "
            + "it; a block after it starts again")
    void blockRepeatReleaseReblock() {
        long first = apply(0, killSwitch(KillSwitchScope.FIRM, FIRM, true));
        assertThat(states().blocks()).containsExactly(entry(FIRM_ON_0, new Block(first, first)));

        apply(0, killSwitch(KillSwitchScope.ACCOUNT, 7, false)); // another target's release
        long repeat = apply(0, killSwitch(KillSwitchScope.FIRM, FIRM, true));
        assertThat(states().blocks()).as("a repeat does not move the first record")
                .containsExactly(entry(FIRM_ON_0, new Block(repeat, first)));

        apply(0, killSwitch(KillSwitchScope.FIRM, FIRM, false));
        assertThat(states().blocks()).as("released").isEmpty();

        long again = apply(0, killSwitch(KillSwitchScope.FIRM, FIRM, true));
        assertThat(states().blocks()).containsExactly(entry(FIRM_ON_0, new Block(again, again)));
    }

    @Test
    @DisplayName("each shard, scope and target is its own row, in key order; a release in one shard leaves the "
            + "other's block")
    void eachShardScopeAndTargetIsItsOwn() {
        long onOne = apply(1, killSwitch(KillSwitchScope.FIRM, FIRM, true));
        long session = apply(0, killSwitch(KillSwitchScope.SESSION, FIRM, true));
        long firm = apply(0, killSwitch(KillSwitchScope.FIRM, FIRM, true));
        apply(1, killSwitch(KillSwitchScope.SESSION, 9, true));
        apply(1, killSwitch(KillSwitchScope.SESSION, 9, false));

        assertThat(states().blocks()).containsExactly(
                entry(new BlockKey(0, KillSwitchScope.SESSION, FIRM), new Block(session, session)),
                entry(FIRM_ON_0, new Block(firm, firm)),
                entry(new BlockKey(1, KillSwitchScope.FIRM, FIRM), new Block(onOne, onOne)));
    }

    @Test
    @DisplayName("a breach state keeps its latest values; the refusing state begins at the first record at "
            + "reject-new or stronger, holds through a stronger or equal one, and ends below reject-new")
    void aBreachStateRisesAndFalls() {
        BreachLimit limit = BreachLimit.FIRM_RESTING_ORDERS;
        long alert = apply(0, breach(FIRM, limit, BreachAction.ALERT, 0b1, 0, 0, 77));
        assertThat(states().breaches()).containsExactly(entry(RESTING_ON_0,
                new Breach(0b1, BreachAction.ALERT, 0, 0, 77, alert, 0)));

        long throttle = apply(0, breach(FIRM, limit, BreachAction.THROTTLE, 0b11, 250_000_000L, 0, 77));
        assertThat(states().breaches().get(RESTING_ON_0)).isEqualTo(
                new Breach(0b11, BreachAction.THROTTLE, 250_000_000L, 0, 77, throttle, 0));

        long reject = apply(0, breach(FIRM, limit, BreachAction.REJECT_NEW, 0b111, 250_000_000L, 500, 77));
        assertThat(states().breaches().get(RESTING_ON_0).refusingSince()).isEqualTo(reject);

        long halt = apply(0, breach(FIRM, limit, BreachAction.HALT, 0b1111, 250_000_000L, 500, 77));
        long resend = apply(0, breach(FIRM, limit, BreachAction.HALT, 0b1111, 250_000_000L, 500, 77));
        assertThat(states().breaches().get(RESTING_ON_0)).as("stronger, then a resend: the start stays")
                .isEqualTo(new Breach(0b1111, BreachAction.HALT, 250_000_000L, 500, 77, resend, reject));
        assertThat(halt).isLessThan(resend);

        long weaker = apply(0, breach(FIRM, limit, BreachAction.CANCEL_ALL, 0b111, 0, 500, 77));
        assertThat(states().breaches().get(RESTING_ON_0).refusingSince()).as("weaker but still refusing")
                .isEqualTo(reject);
        assertThat(states().breaches().get(RESTING_ON_0).latestRecord()).isEqualTo(weaker);

        long below = apply(0, breach(FIRM, limit, BreachAction.THROTTLE, 0b11, 100L, 0, 77));
        assertThat(states().breaches().get(RESTING_ON_0)).as("below reject-new ends it")
                .isEqualTo(new Breach(0b11, BreachAction.THROTTLE, 100L, 0, 77, below, 0));

        long again = apply(0, breach(FIRM, limit, BreachAction.REJECT_NEW, 0b111, 0, 0, 77));
        assertThat(states().breaches().get(RESTING_ON_0).refusingSince()).isEqualTo(again);

        apply(0, breach(FIRM, limit, BreachAction.NONE, 0, 0, 0, 77));
        assertThat(states().breaches()).as("no bits and no action: no state").isEmpty();
    }

    @Test
    @DisplayName("each limit is its own row: a release of one leaves the other's state")
    void eachLimitIsItsOwn() {
        long exposure = apply(0, breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.CANCEL_ALL, 1, 0, 0, 5));
        apply(0, breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.ALERT, 1, 0, 0, 5));
        apply(0, breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.NONE, 0, 0, 0, 5));

        assertThat(states().breaches()).containsExactly(entry(new BreachKey(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE),
                new Breach(1, BreachAction.CANCEL_ALL, 0, 0, 5, exposure, exposure)));
    }

    @Test
    @DisplayName("T-0587 review: the refusing start is the firm's over both limits: one limit's release while "
            + "the other still refuses does not move it, and a checkpoint and a read-back keep it")
    void theRefusingStartIsTheFirmsOverBothLimits() throws IOException {
        BreachKey exposureKey = new BreachKey(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE);
        long exposure = apply(0, breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.REJECT_NEW, 1, 0, 0, 5));
        long resting = apply(0, breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.REJECT_NEW, 1, 0, 0, 5));
        assertThat(states().breaches().get(RESTING_ON_0).refusingSince()).as("the firm already refused")
                .isEqualTo(exposure);
        apply(0, breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.NONE, 0, 0, 0, 5));
        assertThat(states().breaches()).containsExactly(entry(RESTING_ON_0,
                new Breach(1, BreachAction.REJECT_NEW, 0, 0, 5, resting, exposure)));
        apply(0, breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.ALERT, 1, 0, 0, 5));
        assertThat(states().breaches().get(exposureKey).refusingSince()).as("not refusing").isZero();

        Path file = dir.resolve("overlap.ckpt");
        CheckpointFile.write(feed.records(), file);
        OrderRecords read = CheckpointFile.read(file, 2);
        assertThat(read.blockStates().breaches()).isEqualTo(states().breaches());
        assertThat(ReadBackProtocol.readState(ReadBackProtocol.state(read, true, 99)).breaches())
                .contains(new BreachState(0, FIRM, BreachLimit.FIRM_RESTING_ORDERS, 1, BreachAction.REJECT_NEW, 0, 0,
                        5, resting, exposure));

        // Restored from the checkpoint, a limit that refuses again takes the firm's unbroken start.
        RecordFeed restarted = new RecordFeed(new OrderRecords(2, 1_000, 100));
        restarted.on(read);
        restarted.event(0, command(GATEWAY, EPOCH, 10, 0, null),
                breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 1, 0, 0, 5));
        assertThat(restarted.records().blockStates().breaches().get(exposureKey).refusingSince())
                .isEqualTo(exposure);

        // Neither refuses: the interval ends, and the next refusing record starts a new one.
        apply(0, breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.THROTTLE, 1, 10, 0, 5));
        long fresh = apply(0, breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.CANCEL_ALL, 1, 0, 0, 5));
        assertThat(states().breaches().get(exposureKey).refusingSince()).isEqualTo(fresh);
    }

    @Test
    @DisplayName("T-0588: shard 0's release is pending until a state of shard 0 names it; a checkpoint keeps it")
    void aReleaseIsPendingUntilAStateOfShardZeroNamesIt() throws Exception {
        BlockStates.ReleaseKey key = new BlockStates.ReleaseKey(FIRM, BreachLimit.FIRM_RESTING_ORDERS);
        apply(1, release(FIRM, BreachLimit.FIRM_RESTING_ORDERS));
        assertThat(states().pendingReleases()).as("another shard's release record is passed by").isEmpty();

        long released = apply(0, release(FIRM, BreachLimit.FIRM_RESTING_ORDERS));
        assertThat(states().pendingReleases()).containsExactly(Map.entry(key, released));
        apply(0, breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.ALERT, 1, 0, 0, 5));
        assertThat(states().pendingReleases()).as("a state that names no release").containsKey(key);
        apply(1, breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.ALERT, 1, 0, 0, 5)
                .executionTimestampNs(released));
        assertThat(states().pendingReleases()).as("another shard's state").containsKey(key);
        apply(0, breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.ALERT, 1, 0, 0, 5)
                .executionTimestampNs(released));
        assertThat(states().pendingReleases()).as("another limit's state").containsKey(key);

        Path file = dir.resolve("pending.ckpt");
        CheckpointFile.write(feed.records(), file);
        assertThat(CheckpointFile.read(file, 2).blockStates().pendingReleases()).as("kept by a checkpoint")
                .containsExactly(Map.entry(key, released));

        long none = apply(0, breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.NONE, 0, 0, 0, 5)
                .executionTimestampNs(released));
        assertThat(states().pendingReleases()).as("the answer, a \"none\" state, ends it").isEmpty();
        assertThat(states().lastBreachRecord(RESTING_ON_0)).as("its record counts though its row is gone")
                .isEqualTo(none);
        assertThat(states().lastReleaseReflected(RESTING_ON_0)).as("and the release it names").isEqualTo(released);
        assertThat(states().lastReleaseReflected(new BreachKey(1, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE))).isZero();
        assertThat(states().breaches()).doesNotContainKey(RESTING_ON_0);

        long again = apply(0, release(FIRM, BreachLimit.FIRM_RESTING_ORDERS));
        apply(0, breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.ALERT, 1, 0, 0, 5)
                .executionTimestampNs(released));
        assertThat(states().pendingReleases()).as("an answer to an earlier release does not end a later one")
                .containsExactly(Map.entry(key, again));
    }

    @Test
    @DisplayName("a record of an unknown scope, state, limit or action is refused, not guessed at")
    void anUnknownRecordIsRefused() {
        MutableMatchingEvent scope = killSwitch(KillSwitchScope.FIRM, FIRM, true).execType(9);
        assertThatThrownBy(() -> apply(0, scope)).isInstanceOf(AggregationException.class)
                .hasMessageContaining("scope 9");
        MutableMatchingEvent state = killSwitch(KillSwitchScope.FIRM, FIRM, true).fillPrice(2);
        assertThatThrownBy(() -> apply(0, state)).isInstanceOf(AggregationException.class);
        MutableMatchingEvent limit = breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 1, 0, 0, 0)
                .execType(3);
        assertThatThrownBy(() -> apply(0, limit)).isInstanceOf(AggregationException.class)
                .hasMessageContaining("limit 3");
        MutableMatchingEvent action = breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 1, 0, 0, 0)
                .fillPrice(6);
        assertThatThrownBy(() -> apply(0, action)).isInstanceOf(AggregationException.class)
                .hasMessageContaining("action 6");
        assertThat(states().blocks()).isEmpty();
        assertThat(states().breaches()).isEmpty();
    }

    // --- Equal places, equal states ---

    /// Kill switches and breach levels on two shards, among an order of each producer.
    private static void step(final RecordFeed to, final int step) {
        int session = (GATEWAY << 16) | 1;
        Consumer<RecordFeed> each = switch (step) {
            case 0 -> f -> f.order(0, GATEWAY, EPOCH, 10, RecordFeed.block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 10));
            case 1 -> f -> f.event(0, command(OTHER, EPOCH, 11, 0, null), killSwitch(KillSwitchScope.FIRM, FIRM, true));
            case 2 -> f -> f.event(1, command(OTHER, EPOCH, 12, 0, null),
                    killSwitch(KillSwitchScope.SESSION, session, true));
            case 3 -> f -> f.event(0, command(GATEWAY, EPOCH, 13, 0, null),
                    breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE, 1, 300, 0, 42));
            case 4 -> f -> f.event(1, command(GATEWAY, EPOCH, 14, 0, null),
                    breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.REJECT_NEW, 3, 0, 900, 42));
            case 5 -> f -> f.event(0, command(OTHER, EPOCH, 15, 0, null), killSwitch(KillSwitchScope.FIRM, FIRM, true));
            case 6 -> f -> f.order(1, OTHER, EPOCH, 16, RecordFeed.block(ClientBlock.TYPE_ORDER, 41, "S2", "B", 5));
            case 7 -> f -> f.event(1, command(GATEWAY, EPOCH, 17, 0, null),
                    breach(FIRM, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.HALT, 7, 0, 900, 42));
            case 8 -> f -> f.event(0, command(GATEWAY, EPOCH, 18, 0, null),
                    breach(FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.CANCEL_ALL, 3, 300, 0, 42));
            case 9 -> f -> f.event(1, command(OTHER, EPOCH, 19, 0, null),
                    killSwitch(KillSwitchScope.SESSION, session, false));
            case 10 -> f -> f.event(1, command(OTHER, EPOCH, 20, 0, null),
                    killSwitch(KillSwitchScope.ACCOUNT, 7, true));
            default -> f -> f.alive(0, GATEWAY, EPOCH, 21);
        };
        each.accept(to);
    }

    @Test
    @DisplayName("a checkpoint keeps the blocks and breach states exactly; two states fed the same records, one "
            + "through a restart from a checkpoint midway, write the same bytes and give the same answers")
    void equalPlacesEqualStates() throws IOException {
        for (int step = 0; step < STEPS; step++) {
            step(feed, step);
        }
        OrderRecords straight = feed.records();
        assertThat(straight.blockStates().blocks()).hasSize(2);
        assertThat(straight.blockStates().breaches()).hasSize(2);

        Path file = dir.resolve("straight.ckpt");
        CheckpointFile.write(straight, file);
        OrderRecords read = CheckpointFile.read(file, 2);
        assertThat(read.blockStates().blocks()).isEqualTo(straight.blockStates().blocks());
        assertThat(read.blockStates().breaches()).isEqualTo(straight.blockStates().breaches());

        RecordFeed other = new RecordFeed(new OrderRecords(2, 1_000, 100));
        for (int step = 0; step < STEPS / 2; step++) {
            step(other, step);
        }
        Path mid = dir.resolve("mid.ckpt");
        CheckpointFile.write(other.records(), mid);
        other.on(CheckpointFile.read(mid, 2));
        for (int step = STEPS / 2; step < STEPS; step++) {
            step(other, step);
        }
        Path restarted = dir.resolve("restarted.ckpt");
        CheckpointFile.write(other.records(), restarted);
        assertThat(Files.readAllBytes(restarted)).isEqualTo(Files.readAllBytes(file));

        for (final int producer : new int[] {GATEWAY, OTHER, 99}) {
            assertThat(ReadBackProtocol.state(other.records(), true, producer)).as("producer " + producer)
                    .isEqualTo(ReadBackProtocol.state(straight, true, producer));
        }
    }

    @Test
    @DisplayName("a read-back's state carries every shard's blocks and breach states, with their latest and first "
            + "records, whatever the producer asking")
    void theStateCarriesThem() {
        for (int step = 0; step < STEPS; step++) {
            step(feed, step);
        }
        ReadBackProtocol.State state = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true, 99));

        // Shard 0: records 1 (the order), 2 (block), 3 (throttle), 4 (repeat), 5 (cancel-all).
        // Shard 1: records 1 (session block), 2 (reject-new), 3 (the order), 4 (halt), 5 (release), 6 (account).
        assertThat(state.blocks()).containsExactly(
                new KillSwitchBlock(0, KillSwitchScope.FIRM, FIRM, 4, 2),
                new KillSwitchBlock(1, KillSwitchScope.ACCOUNT, 7, 6, 6));
        assertThat(state.breaches()).containsExactly(
                new BreachState(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 3, BreachAction.CANCEL_ALL, 300, 0, 42, 5, 5),
                new BreachState(1, FIRM, BreachLimit.FIRM_RESTING_ORDERS, 7, BreachAction.HALT, 0, 900, 42, 4, 2));
        assertThat(state.orders()).isEmpty();
        List<ReadBackProtocol.Order> own = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true,
                GATEWAY)).orders();
        assertThat(own).as("the orders stay the producer's own").hasSize(1);
        // Each with its origin record, for a gateway's sweep (ADR 059, section 3).
        assertThat(own.get(0).originRecord()).isEqualTo(own.get(0).shard() == 0 ? 1L : 3L);
    }

    @Test
    @DisplayName("a state with none reads back with none")
    void noneReadsBackAsNone() {
        feed.order(0, GATEWAY, EPOCH, 10, RecordFeed.block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 10));
        ReadBackProtocol.State state = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true,
                GATEWAY));
        assertThat(state.blocks()).isEqualTo(List.of());
        assertThat(state.breaches()).isEqualTo(List.of());
    }
}
