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

import com.soliscode.market.api.BreachLimit;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0588 (ADR 060, section 4): on a matching cluster the decider is the deciding replica's, which
/// applies an operator's release that shard 0 recorded once, answers it with a state sent to shard 0
/// even when the state did not change, and names in every state it sends the last release it applied.
@Tag("unit")
class BreachDeciderReleaseTest {

    private static final int FIRM = 7;
    private static final long RESEND = 1_000_000_000L;
    private static final BreachLimit EXPOSURE = BreachLimit.FIRM_OPEN_EXPOSURE;
    private static final BreachLevelList LIST = BreachLevelFixtures.eurex();
    private static final long RELEASE = 77L;

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final Map<BreachLimit, Long> totals = new HashMap<>();
    private final List<Sent> sent = new ArrayList<>();
    private final LogBlocks blocks = new LogBlocks();
    /// The release each shard's last record names, as a replica's tables keep it.
    private final Map<Integer, Long> named = new HashMap<>();
    private final BreachReports reports = new BreachReports() {
        @Override
        public List<LogBlocks.ShardBreach> breaches() {
            return blocks.breaches();
        }

        @Override
        public LogBlocks.Breach breachOf(final int shard, final int firm, final BreachLimit limit) {
            return blocks.breachOf(shard, firm, limit);
        }

        @Override
        public long breachRecords(final int shard, final int firm, final BreachLimit limit) {
            return blocks.breachRecords(shard, firm, limit);
        }

        @Override
        public long releaseReflected(final int shard, final int firm, final BreachLimit limit) {
            return named.getOrDefault(shard, 0L);
        }
    };
    private boolean refuse;
    private boolean refuseShardZero;
    private long records;

    private record Sent(int shard, BreachLimit limit, BreachState state, long release) {
    }

    @BeforeEach
    void setUp() {
        totals.put(EXPOSURE, 0L);
    }

    @Test
    @DisplayName("a release is applied once for its record, and only once the decider has started")
    void aReleaseIsAppliedOnceForItsRecord() {
        BreachDecider decider = decider();
        assertThat(decider.applyRelease(FIRM, EXPOSURE, RELEASE)).as("not started: applied later").isFalse();
        assertThat(decider.releaseApplied(FIRM, EXPOSURE)).isZero();
        decider.start();
        held(decider, 1_150L); // above 110 %: every level, two of them operator's
        totals.put(EXPOSURE, 600L);
        evaluate(decider);
        BreachState operatorOnly = lastTo(0).state();
        assertThat(operatorOnly.bits()).as("the auto levels end, the operator levels stay").isEqualTo(0b1100L);
        reportAll(operatorOnly);
        decider.tick(0L);
        sent.clear();

        assertThat(decider.applyRelease(FIRM, EXPOSURE, RELEASE)).isTrue();

        assertThat(sent).as("the released state, to both shards, naming the release")
                .containsExactlyInAnyOrder(new Sent(0, EXPOSURE, BreachState.NONE, RELEASE),
                        new Sent(1, EXPOSURE, BreachState.NONE, RELEASE));
        assertThat(decider.releaseApplied(FIRM, EXPOSURE)).isEqualTo(RELEASE);
        sent.clear();
        assertThat(decider.applyRelease(FIRM, EXPOSURE, RELEASE)).as("the same record again").isTrue();
        assertThat(decider.applyRelease(FIRM, EXPOSURE, RELEASE - 1)).as("an earlier one").isTrue();
        assertThat(sent).as("changes nothing").isEmpty();
    }

    @Test
    @DisplayName("a release whose levels are set again at once is still answered to shard 0, which states it already")
    void aReleaseThatChangesNothingIsStillAnsweredToShardZero() {
        BreachDecider decider = decider();
        decider.start();
        BreachState all = held(decider, 1_150L);
        reportAll(all);
        decider.tick(0L);
        sent.clear();

        decider.applyRelease(FIRM, EXPOSURE, RELEASE);

        assertThat(sent).as("the same state, to shard 0 alone, naming the release")
                .containsExactly(new Sent(0, EXPOSURE, all, RELEASE));
        sent.clear();
        later(RESEND);
        decider.tick(0L);
        assertThat(sent).as("sent again until shard 0 records an answer after the send")
                .containsExactly(new Sent(0, EXPOSURE, all, RELEASE));
        report(0, all); // an older identical state, still on its way: it names no release
        sent.clear();
        later(RESEND);
        decider.tick(0L);
        assertThat(sent).as("not the release's answer: sent again")
                .containsExactly(new Sent(0, EXPOSURE, all, RELEASE));
        report(0, all, RELEASE);
        sent.clear();
        later(RESEND);
        decider.tick(0L);
        assertThat(sent).isEmpty();
        assertThat(decider.pending(FIRM, EXPOSURE)).isFalse();
    }

    @Test
    @DisplayName("a release whose new state shard 0 already states (the old one never reached it) is still sent "
            + "to shard 0, naming the release")
    void aReleaseIsAnsweredToShardZeroThatNeverHadTheOldState() {
        BreachDecider decider = decider();
        decider.start();
        refuseShardZero = true; // back pressure: the operator level reaches shard 1 only
        totals.put(EXPOSURE, 1_150L);
        evaluate(decider);
        BreachState all = lastTo(1).state();
        report(1, all);
        totals.put(EXPOSURE, 0L);
        evaluate(decider);
        refuseShardZero = false;
        sent.clear();

        decider.applyRelease(FIRM, EXPOSURE, RELEASE);

        assertThat(sent).as("shard 0 states \"none\" already, and is sent it anyway, as the release's answer")
                .contains(new Sent(0, EXPOSURE, BreachState.NONE, RELEASE));
    }

    @Test
    @DisplayName("a release with nothing to release is answered with the state the firm has, \"none\"")
    void aReleaseWithNothingToReleaseIsAnswered() {
        BreachDecider decider = decider();
        decider.start();

        decider.applyRelease(FIRM, EXPOSURE, RELEASE);

        assertThat(sent).containsExactly(new Sent(0, EXPOSURE, BreachState.NONE, RELEASE));
    }

    @Test
    @DisplayName("a state that replaces an answer not yet sent is sent to shard 0, and every later state names the "
            + "release")
    void aStateThatReplacesAnUnsentAnswerCarriesIt() {
        BreachDecider decider = decider();
        decider.start();
        BreachState all = held(decider, 1_150L);
        reportAll(all);
        decider.tick(0L);
        sent.clear();

        refuse = true;
        decider.applyRelease(FIRM, EXPOSURE, RELEASE);
        assertThat(sent).as("the answer could not be sent").isEmpty();
        refuse = false;
        totals.put(EXPOSURE, 860L); // below the throttle's release: a new state replaces the answer
        evaluate(decider);

        assertThat(sent).as("shard 0 is sent the newer state, though no answer went; it names the release")
                .anySatisfy(s -> {
                    assertThat(s.shard()).isZero();
                    assertThat(s.release()).isEqualTo(RELEASE);
                });
        assertThat(sent).allSatisfy(s -> assertThat(s.release()).isEqualTo(RELEASE));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private BreachDecider decider() {
        return new BreachDecider(new BreachLevelLists(Map.of(EXPOSURE, LIST), Map.of()), reports, 2,
                new BreachDecider.Sender() {
                    @Override
                    public boolean send(final int shard, final int firm, final BreachLimit limit,
                            final BreachState state) {
                        return send(shard, firm, limit, state, 0L);
                    }

                    @Override
                    public boolean send(final int shard, final int firm, final BreachLimit limit,
                            final BreachState state, final long release) {
                        if (refuse || (refuseShardZero && shard == 0)) {
                            return false;
                        }
                        sent.add(new Sent(shard, limit, state, release));
                        return true;
                    }
                }, new BreachDecider.Totals() {
                    @Override
                    public long total(final int firm, final BreachLimit limit) {
                        return totals.getOrDefault(limit, 0L);
                    }

                    @Override
                    public long limit(final int firm, final BreachLimit limit) {
                        return limit == EXPOSURE ? 1_000L : 0L;
                    }
                }, () -> new int[] {FIRM}, clock::get, RESEND);
    }

    /// Takes the firm's total to a value and evaluates; the state sent.
    private BreachState held(final BreachDecider decider, final long total) {
        totals.put(EXPOSURE, total);
        evaluate(decider);
        return lastTo(0).state();
    }

    private Sent lastTo(final int shard) {
        Sent last = null;
        for (final Sent s : sent) {
            if (s.shard() == shard) {
                last = s;
            }
        }
        assertThat(last).as("a state sent to shard " + shard).isNotNull();
        return last;
    }

    private void evaluate(final BreachDecider decider) {
        later(BreachDecider.EVALUATE_NANOS);
        decider.tick(0L);
    }

    private void later(final long nanos) {
        clock.addAndGet(nanos);
    }

    private void reportAll(final BreachState state) {
        report(0, state);
        report(1, state);
        later(BreachDecider.EVALUATE_NANOS);
    }

    private void report(final int shard, final BreachState state) {
        report(shard, state, 0L);
    }

    private void report(final int shard, final BreachState state, final long release) {
        blocks.breach(shard, FIRM, EXPOSURE, state.bits(), state.action(), state.gapNanos(), state.operatorLimit(),
                state.digest(), ++records);
        named.put(shard, release);
    }
}
