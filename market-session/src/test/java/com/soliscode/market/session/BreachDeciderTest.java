/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PublishedTotals;
import com.soliscode.market.api.SystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0587 (ADR 059, sections 2 and 4): the decider's commands, its resends until each shard reports,
/// its start from the shards' states, and an operator's release.
@Tag("unit")
class BreachDeciderTest {

    private static final int FIRM = 7;
    private static final int OTHER = 8;
    private static final long RESEND = 1_000_000_000L;
    private static final BreachLimit EXPOSURE = BreachLimit.FIRM_OPEN_EXPOSURE;
    private static final BreachLimit RESTING = BreachLimit.FIRM_RESTING_ORDERS;
    private static final BreachLevelList LIST = BreachLevelFixtures.eurex();
    private static final long REJECT = 0b0100L;
    private static final long CANCEL = 0b1000L;

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final Map<String, Long> totals = new HashMap<>();
    private final Map<String, Long> limits = new HashMap<>();
    private final List<Sent> sent = new ArrayList<>();
    private LogBlocks blocks;
    private boolean refuse;

    private record Sent(int shard, int firm, BreachLimit limit, BreachState state) {
    }

    @BeforeEach
    void setUp() {
        blocks = new LogBlocks();
        limits.put(key(FIRM, EXPOSURE), 1_000L);
        limits.put(key(FIRM, RESTING), 100L);
        limits.put(key(OTHER, EXPOSURE), 1_000L);
        limits.put(key(OTHER, RESTING), 100L);
    }

    // -------------------------------------------------------------------------
    // Commands
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("nothing is decided before the start, and nothing is sent while no level changes")
    void nothingBeforeTheStart() {
        BreachDecider decider = decider(2, false);
        total(FIRM, EXPOSURE, 950);
        decider.tick(0L);
        assertThat(sent).isEmpty();
        assertThat(decider.started()).isFalse();

        decider.start();
        decider.start(); // once
        assertThat(sent).hasSize(2);
        sent.clear();
        later(BreachDecider.EVALUATE_NANOS);
        decider.tick(0L);
        assertThat(sent).as("no change").isEmpty();
    }

    @Test
    @DisplayName("one command per changed firm and limit, to every shard, each with its own action, gap, limit and "
            + "digest")
    void oneCommandPerChangedFirmAndLimit() {
        BreachDecider decider = started(2, false);
        total(FIRM, EXPOSURE, 950);
        evaluate(decider);

        assertThat(sent).extracting(Sent::shard).containsExactly(0, 1);
        assertThat(sent).allSatisfy(s -> {
            assertThat(s.firm()).isEqualTo(FIRM);
            assertThat(s.limit()).isEqualTo(EXPOSURE);
            assertThat(s.state()).isEqualTo(new BreachState(0b0011L, BreachAction.THROTTLE, BreachLevelFixtures.GAP,
                    0L, LIST.digest()));
        });
        assertThat(decider.setCount(BreachAction.ALERT)).isEqualTo(1);
        assertThat(decider.setCount(BreachAction.THROTTLE)).isEqualTo(1);

        sent.clear();
        total(FIRM, RESTING, 101);
        evaluate(decider);
        assertThat(sent).extracting(Sent::limit).containsOnly(RESTING);
        assertThat(sent.get(0).state()).isEqualTo(new BreachState(0b0111L, BreachAction.REJECT_NEW,
                BreachLevelFixtures.GAP, 100L, LIST.digest()));
        assertThat(decider.stateOf(FIRM, EXPOSURE).action()).as("the other limit's own action")
                .isEqualTo(BreachAction.THROTTLE);

        sent.clear();
        total(FIRM, RESTING, 0);
        evaluate(decider);
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0).state()).as("the auto levels end; the operator level stays")
                .isEqualTo(new BreachState(REJECT, BreachAction.REJECT_NEW, 0L, 100L, LIST.digest()));
        assertThat(decider.releasedCount(BreachAction.THROTTLE)).isEqualTo(1);
        assertThat(decider.stateOf(FIRM, EXPOSURE).action()).as("a change of one limit leaves the other's action")
                .isEqualTo(BreachAction.THROTTLE);
    }

    @Test
    @DisplayName("a publication of the totals is evaluated at once, before the 10 ms tick")
    void aPublicationIsEvaluatedAtOnce() {
        BreachDecider decider = started(1, false);
        decider.tick(5L);
        total(OTHER, EXPOSURE, 801);
        decider.tick(5L);
        assertThat(sent).as("no publication, no 10 ms").isEmpty();
        decider.tick(6L);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).firm()).isEqualTo(OTHER);
    }

    @Test
    @DisplayName("a firm with its own list is evaluated whatever its sessions, and with an empty list it has none")
    void aFirmWithItsOwnList() {
        BreachLevelList own = new BreachLevelList(List.of(
                new BreachLevel(50, BreachAction.HALT, 0L, BreachLevel.Release.OPERATOR, 0)));
        BreachLevelLists lists = new BreachLevelLists(Map.of(EXPOSURE, LIST),
                Map.of(9, Map.of(EXPOSURE, own), OTHER, Map.of(EXPOSURE, BreachLevelList.EMPTY)));
        limits.put(key(9, EXPOSURE), 1_000L);
        BreachDecider decider = new BreachDecider(lists, blocks, 1, this::send, false, totals(),
                () -> new int[] {FIRM, OTHER, 9}, clock::get, RESEND);
        decider.start();
        total(9, EXPOSURE, 501);
        total(OTHER, EXPOSURE, 2_000);
        evaluate(decider);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).firm()).isEqualTo(9);
        assertThat(sent.get(0).state().action()).isEqualTo(BreachAction.HALT);
        assertThat(sent.get(0).state().digest()).isEqualTo(own.digest());
    }

    // -------------------------------------------------------------------------
    // Until reported
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a state is sent to each shard again until that shard reports it")
    void resendUntilReported() {
        BreachDecider decider = started(2, false);
        total(FIRM, EXPOSURE, 801);
        evaluate(decider);
        BreachState alert = sent.get(0).state();
        sent.clear();

        report(0, FIRM, EXPOSURE, alert);
        later(RESEND - 1);
        decider.tick(0L);
        assertThat(sent).as("not yet due").isEmpty();
        later(1);
        decider.tick(0L);
        assertThat(sent).as("shard 0 reported it").extracting(Sent::shard).containsExactly(1);
        assertThat(decider.pending(FIRM, EXPOSURE)).isTrue();

        report(1, FIRM, EXPOSURE, alert);
        decider.tick(0L);
        assertThat(decider.pending(FIRM, EXPOSURE)).isFalse();
        sent.clear();
        later(RESEND * 5);
        decider.tick(0L);
        assertThat(sent).isEmpty();
    }

    @Test
    @DisplayName("a send the transport refuses is tried at the next tick")
    void aRefusedSendIsTriedAgain() {
        BreachDecider decider = started(1, false);
        refuse = true;
        total(FIRM, EXPOSURE, 801);
        evaluate(decider);
        assertThat(sent).isEmpty();
        refuse = false;
        decider.tick(0L);
        assertThat(sent).hasSize(1);
    }

    @Test
    @DisplayName("a newer state replaces an older for the shards that have not reported it, and goes to a shard "
            + "that was sent the older even when its last record states the newer")
    void aNewerStateReplacesAnOlder() {
        BreachDecider decider = started(2, false);
        total(FIRM, EXPOSURE, 801);
        evaluate(decider);
        BreachState alert = sent.get(0).state();
        report(0, FIRM, EXPOSURE, alert);
        decider.tick(0L);
        sent.clear();

        total(FIRM, EXPOSURE, 0);
        evaluate(decider);
        assertThat(sent).as("shard 0 reported the alert and is sent its end; shard 1 was sent the alert, which is on "
                + "its way, so it is sent the end too although it states none").extracting(Sent::shard)
                .containsExactly(0, 1);
        assertThat(sent).allSatisfy(s -> assertThat(s.state().isNone()).isTrue());
        sent.clear();

        report(1, FIRM, EXPOSURE, alert); // the older one lands late
        report(0, FIRM, EXPOSURE, BreachState.NONE);
        later(RESEND);
        decider.tick(0L);
        assertThat(sent).as("shard 1's last record is the older state").extracting(Sent::shard).containsExactly(1);
        report(1, FIRM, EXPOSURE, BreachState.NONE);
        decider.tick(0L);
        assertThat(decider.pending(FIRM, EXPOSURE)).isFalse();
    }

    @Test
    @DisplayName("off a cluster the state is applied to the gateway's blocks before it is sent, and a send taken is "
            + "the end of it")
    void offAClusterTheStateIsAppliedFirst() {
        BreachDecider decider = new BreachDecider(lists(), blocks, 1, (shard, firm, limit, state) -> {
            assertThat(blocks.view().firmAction(firm)).as("applied before it is sent").isEqualTo(state.action());
            return send(shard, firm, limit, state);
        }, true, totals(), () -> new int[] {FIRM}, clock::get, RESEND);
        decider.start();
        total(FIRM, EXPOSURE, 1_101);
        evaluate(decider);
        assertThat(sent).hasSize(1);
        assertThat(blocks.view().firmAction(FIRM)).isEqualTo(BreachAction.CANCEL_ALL);
        assertThat(decider.pending(FIRM, EXPOSURE)).isFalse();
    }

    @Test
    @DisplayName("off a cluster a suspended order of a firm the decider applies as cancel-all is ended, closed and "
            + "released at once, with no record of the engine's read")
    void offAClusterTheDeciderEndsSuspendedOrders() {
        OrderContextStore store = new OrderContextStore();
        MutableOrderContext ctx = new MutableOrderContext(new OrderContext(1L, "ORD-1", 1, 3, 0, 0, 0, 10_000L,
                100L, 0L, 0L, 11, FIRM, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null);
        store.put(ctx);
        ctx.markSuspended();
        ctx.markSuspendedEntrySent();
        List<Long> ends = new ArrayList<>();
        List<Long> released = new ArrayList<>();
        BlockSweep sweep = new BlockSweep(blocks, store, (session, instrument, order) -> true,
                (instrument, order) -> ends.add(order), clock::get);
        sweep.setSuspendedReleased(released::add);
        BreachDecider decider = new BreachDecider(lists(), blocks, 1, this::send, true, totals(),
                () -> new int[] {FIRM}, clock::get, RESEND);
        decider.onCancelling(sweep::endSuspended);
        decider.start();

        total(FIRM, EXPOSURE, 950);
        evaluate(decider);
        assertThat(ends).as("a throttle ends nothing").isEmpty();

        total(FIRM, EXPOSURE, 1_101);
        evaluate(decider);
        assertThat(blocks.view().firmAction(FIRM)).isEqualTo(BreachAction.CANCEL_ALL);
        assertThat(ends).containsExactly(1L);
        assertThat(ctx.closedStatus()).isEqualTo(MutableOrderContext.CLOSED_CANCELLED);
        assertThat(released).containsExactly(1L);

        sweep.endSuspended(FIRM); // the poller's path, should a record be read after all
        assertThat(ends).as("once").containsExactly(1L);
        assertThat(released).containsExactly(1L);
    }

    // -------------------------------------------------------------------------
    // Start
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the start merges the shards' states under its list: the union of the bits and the highest limit, "
            + "and sends each shard that differs")
    void theStartMergesTheShardsStates() {
        report(0, FIRM, EXPOSURE, new BreachState(REJECT, BreachAction.REJECT_NEW, 0L, 1_000L, LIST.digest()));
        report(1, FIRM, EXPOSURE, new BreachState(CANCEL, BreachAction.CANCEL_ALL, 0L, 1_200L, LIST.digest()));
        BreachDecider decider = decider(3, false);
        decider.start();

        BreachState merged = new BreachState(REJECT | CANCEL, BreachAction.CANCEL_ALL, 0L, 1_200L, LIST.digest());
        assertThat(decider.stateOf(FIRM, EXPOSURE)).as("1,000 is not above 1,200: held").isEqualTo(merged);
        assertThat(sent).extracting(Sent::shard).containsExactly(0, 1, 2);
        assertThat(sent).allSatisfy(s -> assertThat(s.state()).isEqualTo(merged));
    }

    @Test
    @DisplayName("the start sends nothing to a shard whose state is the merged one")
    void theStartSendsNothingToAShardThatAgrees() {
        BreachState held = new BreachState(REJECT, BreachAction.REJECT_NEW, 0L, 1_000L, LIST.digest());
        report(0, FIRM, EXPOSURE, held);
        BreachDecider decider = decider(2, false);
        decider.start();
        assertThat(sent).extracting(Sent::shard).as("only the shard a lost decider's command never reached")
                .containsExactly(1);
    }

    @Test
    @DisplayName("a state under another list is held as it is, sent unchanged where a shard differs, and evaluated "
            + "by the decider's list only after an operator's release")
    void aForeignStateIsHeldUntilRelease() {
        BreachState foreign = new BreachState(0b1L, BreachAction.HALT, 0L, 0L, 0xDEADL);
        report(0, FIRM, EXPOSURE, foreign);
        BreachDecider decider = decider(2, false);
        decider.start();

        assertThat(decider.held(FIRM, EXPOSURE)).isTrue();
        assertThat(decider.stateOf(FIRM, EXPOSURE)).isEqualTo(foreign);
        assertThat(sent).extracting(Sent::shard).containsExactly(1);
        assertThat(sent.get(0).state()).isEqualTo(foreign);
        sent.clear();
        later(BreachDecider.EVALUATE_NANOS);
        decider.tick(0L);
        assertThat(sent).as("not evaluated").isEmpty();

        BreachReleases.Outcome outcome = decider.release(FIRM, EXPOSURE);
        assertThat(outcome.served()).isTrue();
        assertThat(outcome.text()).contains("another list");
        assertThat(decider.held(FIRM, EXPOSURE)).isFalse();
        assertThat(decider.stateOf(FIRM, EXPOSURE).isNone()).isTrue();
        assertThat(sent).extracting(Sent::shard).as("shard 1 was sent the held state").containsExactly(0, 1);
        assertThat(sent).allSatisfy(s -> assertThat(s.state().isNone()).isTrue());
    }

    @Test
    @DisplayName("shards reporting under two digests: the state with the strongest action is held")
    void twoDigestsHoldTheStrongest() {
        report(0, FIRM, EXPOSURE, new BreachState(0b1L, BreachAction.ALERT, 0L, 0L, LIST.digest()));
        BreachState halt = new BreachState(0b10L, BreachAction.HALT, 0L, 0L, 0xBEEFL);
        report(1, FIRM, EXPOSURE, halt);
        BreachDecider decider = decider(2, false);
        decider.start();
        assertThat(decider.held(FIRM, EXPOSURE)).isTrue();
        assertThat(decider.stateOf(FIRM, EXPOSURE)).isEqualTo(halt);
        assertThat(sent).extracting(Sent::shard).containsExactly(0);
    }

    // -------------------------------------------------------------------------
    // Release
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an operator's release clears the operator levels; a level whose total is still above is set again")
    void anOperatorsRelease() {
        BreachDecider decider = started(1, false);
        total(FIRM, EXPOSURE, 1_101);
        evaluate(decider);
        total(FIRM, EXPOSURE, 0);
        evaluate(decider);
        assertThat(decider.stateOf(FIRM, EXPOSURE).bits()).as("held after the total falls").isEqualTo(REJECT | CANCEL);
        sent.clear();

        total(FIRM, EXPOSURE, 1_050);
        evaluate(decider);
        sent.clear();
        BreachReleases.Outcome again = decider.release(FIRM, EXPOSURE);
        assertThat(again.text()).contains("set again");
        assertThat(decider.stateOf(FIRM, EXPOSURE).bits()).as("cancel-all ends, reject-new is set again")
                .isEqualTo(0b0111L);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).state().action()).isEqualTo(BreachAction.REJECT_NEW);
        assertThat(sent.get(0).state().operatorLimit()).isEqualTo(1_000L);

        total(FIRM, EXPOSURE, 0);
        evaluate(decider);
        BreachReleases.Outcome released = decider.release(FIRM, EXPOSURE);
        assertThat(released.served()).isTrue();
        assertThat(released.text()).contains("released").contains("NONE");
        assertThat(decider.stateOf(FIRM, EXPOSURE).isNone()).isTrue();
        assertThat(decider.releasedCount(BreachAction.REJECT_NEW)).isEqualTo(1);
    }

    @Test
    @DisplayName("a raised limit above the highest set-under limit ends the operator levels; one between does not")
    void aRaisedLimitEndsTheOperatorLevels() {
        BreachDecider decider = started(1, false);
        total(FIRM, EXPOSURE, 1_001);
        evaluate(decider);
        total(FIRM, EXPOSURE, 0);
        evaluate(decider);
        assertThat(decider.stateOf(FIRM, EXPOSURE).bits()).isEqualTo(REJECT);
        limits.put(key(FIRM, EXPOSURE), 1_000L);
        evaluate(decider);
        assertThat(decider.stateOf(FIRM, EXPOSURE).bits()).isEqualTo(REJECT);
        limits.put(key(FIRM, EXPOSURE), 1_500L);
        evaluate(decider);
        assertThat(decider.stateOf(FIRM, EXPOSURE).isNone()).isTrue();
    }

    @Test
    @DisplayName("a release is refused before the start, and answers when there is nothing to release")
    void aReleaseWithNothingToRelease() {
        BreachDecider decider = decider(1, false);
        assertThat(decider.release(FIRM, EXPOSURE).served()).isFalse();
        decider.start();
        assertThat(decider.release(FIRM, EXPOSURE).text()).contains("no breach level");
        total(FIRM, EXPOSURE, 801);
        evaluate(decider);
        BreachReleases.Outcome auto = decider.release(FIRM, EXPOSURE);
        assertThat(auto.served()).isTrue();
        assertThat(auto.text()).contains("no operator level");
        assertThat(decider.stateOf(FIRM, EXPOSURE).action()).isEqualTo(BreachAction.ALERT);
    }

    @Test
    @DisplayName("the test reset forgets every state")
    void theTestResetForgetsEveryState() {
        BreachDecider decider = started(1, false);
        total(FIRM, EXPOSURE, 1_001);
        evaluate(decider);
        decider.reset();
        assertThat(decider.stateOf(FIRM, EXPOSURE).isNone()).isTrue();
        assertThat(decider.pending(FIRM, EXPOSURE)).isFalse();
        assertThat(decider.held(FIRM, EXPOSURE)).isFalse();
    }

    @Test
    @DisplayName("a decider has a shard at least")
    void aDeciderHasAShard() {
        assertThatThrownBy(() -> new BreachDecider(lists(), blocks, 0, this::send, false, totals(),
                () -> new int[0], clock::get, RESEND)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the totals add the other gateways' shares to this gateway's counts, and resolve the limits")
    void theTotals() {
        FirmOpenOrderTracker exposure = new FirmOpenOrderTracker(null);
        exposure.tryAddOrder(FIRM, 1L, 400L);
        RestingOrderCounts resting = new RestingOrderCounts(0, 50, 0);
        resting.tryAdd(1L, 1, FIRM);
        SystemConfigService config = mock(SystemConfigService.class);
        when(config.get(RiskKeys.MAX_FIRM_OPEN_EXPOSURE)).thenReturn(2_000L);
        BreachTotals t = new BreachTotals(exposure, resting, new LimitResolver(config));
        assertThat(t.total(FIRM, EXPOSURE)).isEqualTo(400L);
        assertThat(t.total(FIRM, RESTING)).isEqualTo(1L);
        t.setOthers(new PublishedTotals() {
            @Override
            public Pair firm(final int firmId) {
                return new Pair(100L, 3L);
            }

            @Override
            public Pair position(final int accountId, final int instrumentId) {
                return Pair.ZERO;
            }

            @Override
            public Pair dailyVolume(final int accountId, final int instrumentId) {
                return Pair.ZERO;
            }

            @Override
            public long ageNanos(final long nowNanos) {
                return 0L;
            }
        });
        assertThat(t.total(FIRM, EXPOSURE)).isEqualTo(500L);
        assertThat(t.total(FIRM, RESTING)).isEqualTo(4L);
        assertThat(t.limit(FIRM, EXPOSURE)).isEqualTo(2_000L);
        assertThat(t.limit(FIRM, RESTING)).isEqualTo(50L);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private BreachLevelLists lists() {
        return new BreachLevelLists(Map.of(EXPOSURE, LIST, RESTING, LIST), Map.of());
    }

    private BreachDecider decider(final int shards, final boolean localApply) {
        return new BreachDecider(lists(), blocks, shards, this::send, localApply, totals(),
                () -> new int[] {FIRM, OTHER}, clock::get, RESEND);
    }

    private BreachDecider started(final int shards, final boolean localApply) {
        BreachDecider decider = decider(shards, localApply);
        decider.start();
        sent.clear();
        return decider;
    }

    private BreachDecider.Totals totals() {
        return new BreachDecider.Totals() {
            @Override
            public long total(final int firm, final BreachLimit limit) {
                return totals.getOrDefault(key(firm, limit), 0L);
            }

            @Override
            public long limit(final int firm, final BreachLimit limit) {
                return limits.getOrDefault(key(firm, limit), 0L);
            }
        };
    }

    private boolean send(final int shard, final int firm, final BreachLimit limit, final BreachState state) {
        if (refuse) {
            return false;
        }
        sent.add(new Sent(shard, firm, limit, state));
        return true;
    }

    private void evaluate(final BreachDecider decider) {
        later(BreachDecider.EVALUATE_NANOS);
        decider.tick(0L);
    }

    private void later(final long nanos) {
        clock.addAndGet(nanos);
    }

    private void total(final int firm, final BreachLimit limit, final long value) {
        totals.put(key(firm, limit), value);
    }

    private void report(final int shard, final int firm, final BreachLimit limit, final BreachState state) {
        blocks.breach(shard, firm, limit, state.bits(), state.action(), state.gapNanos(), state.operatorLimit(),
                state.digest(), 1L);
    }

    private static String key(final int firm, final BreachLimit limit) {
        return firm + "/" + limit;
    }
}
