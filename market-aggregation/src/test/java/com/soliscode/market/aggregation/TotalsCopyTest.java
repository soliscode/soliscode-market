/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PublishedTotals.Pair;
import com.soliscode.market.cluster.ShardFreshness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0584 (ADR 058, sections 4 and 5): a gateway's copy of the other gateways' shares, and its age.
@Tag("unit")
class TotalsCopyTest {

    private static final long MILLI = 1_000_000L;

    private final ShardFreshness first = new ShardFreshness();
    private final ShardFreshness second = new ShardFreshness();
    private final TotalsCopy copy = new TotalsCopy(List.of(first, second));

    private static long ms(final long milli) {
        return milli * MILLI;
    }

    private static TotalsProtocol.FirmRow firm(final int firm, final int producer, final long exposure,
            final long resting) {
        return new TotalsProtocol.FirmRow(new Totals.FirmKey(firm, producer), new Totals.Values(exposure, resting));
    }

    private static TotalsProtocol.PositionRow position(final int account, final int instrument, final int producer,
            final long bought, final long sold) {
        return new TotalsProtocol.PositionRow(new Totals.PositionKey(account, instrument, producer),
                new Totals.Values(bought, sold));
    }

    private static TotalsProtocol.VolumeRow volume(final int account, final int instrument, final int producer,
            final int shard, final long quantity, final long notional) {
        return new TotalsProtocol.VolumeRow(new Totals.VolumeKey(account, instrument, producer, shard),
                new Totals.Values(quantity, notional));
    }

    private static TotalsProtocol.Body body(final long[] places, final List<TotalsProtocol.FirmRow> firms,
            final List<TotalsProtocol.PositionRow> positions, final List<TotalsProtocol.VolumeRow> volumes) {
        return new TotalsProtocol.Body(false, places, new long[places.length], firms, positions, volumes);
    }

    private static TotalsProtocol.Body whole() {
        return body(new long[] {40L, 17L},
                List.of(firm(3, 1, 5_000L, 1L), firm(3, 2, 700L, 2L), firm(4, 2, 100L, 0L)),
                List.of(position(7, 4, 1, 10L, 0L), position(7, 4, 2, 5L, 3L), position(7, 5, 2, 1L, 0L)),
                List.of(volume(7, 4, 1, 0, 10L, 1_000L), volume(7, 4, 1, 1, 2L, 300L), volume(7, 4, 2, 0, 8L, 900L)));
    }

    @Test
    @DisplayName("before any whole publication the copy holds nothing and its age is infinite")
    void noCopyYet() {
        assertThat(copy.held()).isFalse();
        assertThat(copy.ageNanos(ms(1))).isEqualTo(Long.MAX_VALUE);
        assertThat(copy.firm(3)).isEqualTo(Pair.ZERO);
        assertThat(copy.position(7, 4)).isEqualTo(Pair.ZERO);
        assertThat(copy.dailyVolume(7, 4)).isEqualTo(Pair.ZERO);
    }

    @Test
    @DisplayName("a whole publication's rows are summed per firm, and per account and instrument over the "
            + "producers and the shards")
    void aWholePublicationIsSummed() {
        copy.applyWhole(whole(), ms(100));

        assertThat(copy.held()).isTrue();
        assertThat(copy.firm(3)).isEqualTo(new Pair(5_700L, 3L));
        assertThat(copy.firm(4)).isEqualTo(new Pair(100L, 0L));
        assertThat(copy.firm(5)).isEqualTo(Pair.ZERO);
        assertThat(copy.position(7, 4)).isEqualTo(new Pair(15L, 3L));
        assertThat(copy.position(7, 5)).isEqualTo(new Pair(1L, 0L));
        assertThat(copy.dailyVolume(7, 4)).isEqualTo(new Pair(20L, 2_200L));
        assertThat(copy.dailyVolume(4, 7)).as("account and instrument are not swapped").isEqualTo(Pair.ZERO);
    }

    @Test
    @DisplayName("changes replace their rows' values, a row at 0 takes its share away, and a later whole "
            + "publication replaces everything")
    void changesThenWhole() {
        copy.applyWhole(whole(), ms(100));

        copy.applyChanges(body(new long[] {41L, 17L}, List.of(firm(3, 1, 6_000L, 2L), firm(3, 2, 0L, 0L)),
                List.of(position(7, 4, 2, 0L, 0L)), List.of(volume(7, 4, 1, 1, 0L, 0L), volume(7, 4, 3, 1, 4L, 40L))),
                ms(110));

        assertThat(copy.firm(3)).isEqualTo(new Pair(6_000L, 2L));
        assertThat(copy.firm(4)).as("untouched").isEqualTo(new Pair(100L, 0L));
        assertThat(copy.position(7, 4)).isEqualTo(new Pair(10L, 0L));
        assertThat(copy.dailyVolume(7, 4)).isEqualTo(new Pair(22L, 1_940L));

        copy.applyWhole(body(new long[] {50L, 20L}, List.of(firm(4, 2, 1L, 1L)), List.of(), List.of()), ms(120));

        assertThat(copy.firm(3)).as("not in the new whole").isEqualTo(Pair.ZERO);
        assertThat(copy.firm(4)).isEqualTo(new Pair(1L, 1L));
        assertThat(copy.position(7, 4)).isEqualTo(Pair.ZERO);
        assertThat(copy.dailyVolume(7, 4)).isEqualTo(Pair.ZERO);
    }

    @Test
    @DisplayName("a dropped copy has an infinite age until the next whole publication")
    void dropMakesTheAgeInfinite() {
        copy.applyWhole(whole(), ms(100));
        assertThat(copy.ageNanos(ms(100))).isZero();

        copy.drop();

        assertThat(copy.held()).isFalse();
        assertThat(copy.ageNanos(ms(101))).isEqualTo(Long.MAX_VALUE);
        copy.applyWhole(whole(), ms(200));
        assertThat(copy.ageNanos(ms(203))).isEqualTo(ms(3));
    }

    @Test
    @DisplayName("with no evidence past the places, the age is the silence since the last accepted publication")
    void silenceAges() {
        copy.applyWhole(whole(), ms(100));
        assertThat(copy.ageNanos(ms(150))).isEqualTo(ms(50));

        copy.applyChanges(body(new long[] {40L, 17L}, List.of(), List.of(), List.of()), ms(160));
        assertThat(copy.ageNanos(ms(165))).as("an empty publication of changes is accepted too").isEqualTo(ms(5));
        assertThat(copy.ageNanos(ms(1_165))).isEqualTo(ms(1_005));
    }

    @Test
    @DisplayName("a record past a shard's place ages the copy from its arrival's slot, though it arrived before "
            + "the publication; a later publication that covers it makes it fresh")
    void evidenceAges() {
        second.arrived(18L, ms(95) + 300_000L); // past the place 17 of shard 1
        copy.applyWhole(whole(), ms(100));
        assertThat(copy.ageNanos(ms(100))).isEqualTo(ms(5));

        second.arrived(30L, ms(104));
        copy.refreshEvidence(ms(105));
        assertThat(copy.ageNanos(ms(110))).as("from the first slot past the place, larger than the silence")
                .isEqualTo(ms(15));

        copy.applyChanges(body(new long[] {40L, 30L}, List.of(), List.of(), List.of()), ms(111));
        assertThat(copy.ageNanos(ms(112))).isEqualTo(ms(1));
    }

    @Test
    @DisplayName("a shard whose evidence has left the window makes the copy's age infinite")
    void aStaleShard() {
        first.arrived(45L, ms(10_000));
        first.arrived(46L, ms(10_000 + ShardFreshness.SLOTS)); // the same slot, one window later: 45 departs
        long now = ms(10_000 + ShardFreshness.SLOTS + 1);

        copy.applyWhole(whole(), now); // shard 0 at 40, before the departed 45

        assertThat(copy.held()).isTrue();
        assertThat(copy.ageNanos(now)).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("a publication of another shard count is refused and leaves the copy as it was")
    void anotherShardCount() {
        copy.applyWhole(whole(), ms(100));

        assertThatThrownBy(() -> copy.applyChanges(body(new long[] {1L}, List.of(firm(3, 1, 1L, 1L)), List.of(),
                List.of()), ms(101))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("1 shards");
        assertThatThrownBy(() -> copy.applyWhole(body(new long[] {1L, 2L, 3L}, List.of(), List.of(), List.of()),
                ms(101))).isInstanceOf(IllegalArgumentException.class);
        assertThat(copy.firm(3)).isEqualTo(new Pair(5_700L, 3L));
    }

    @Test
    @DisplayName("a dropped copy reads as none until the next whole publication")
    void aDroppedCopyReadsAsNone() {
        TotalsCopy held = new TotalsCopy(List.of(new ShardFreshness()));
        held.applyWhole(new TotalsProtocol.Body(false, new long[] {1L}, new long[] {1L},
                List.of(new TotalsProtocol.FirmRow(new Totals.FirmKey(3, 2), new Totals.Values(500L, 1L))),
                List.of(new TotalsProtocol.PositionRow(new Totals.PositionKey(7, 4, 2), new Totals.Values(9L, 0L))),
                List.of(new TotalsProtocol.VolumeRow(new Totals.VolumeKey(7, 4, 2, 0), new Totals.Values(9L, 90L)))),
                1L);
        assertThat(held.firm(3)).isEqualTo(new Pair(500L, 1L));
        held.drop();
        assertThat(held.firm(3)).isEqualTo(Pair.ZERO);
        assertThat(held.position(7, 4)).isEqualTo(Pair.ZERO);
        assertThat(held.dailyVolume(7, 4)).isEqualTo(Pair.ZERO);
    }

    @Test
    @DisplayName("changes that move a firm's exposure from one producer to another leave its sum as it was")
    void aMoveBetweenProducersKeepsTheSum() {
        TotalsCopy held = new TotalsCopy(List.of(new ShardFreshness()));
        held.applyWhole(new TotalsProtocol.Body(false, new long[] {1L}, new long[] {1L},
                List.of(new TotalsProtocol.FirmRow(new Totals.FirmKey(3, 2), new Totals.Values(100L, 1L))),
                List.of(), List.of()), 1L);
        long writes = held.firmTable().writes();
        held.applyChanges(new TotalsProtocol.Body(false, new long[] {2L}, new long[] {1L},
                List.of(new TotalsProtocol.FirmRow(new Totals.FirmKey(3, 2), Totals.Values.ZERO),
                        new TotalsProtocol.FirmRow(new Totals.FirmKey(3, 3), new Totals.Values(100L, 1L))),
                List.of(), List.of()), 2L);
        assertThat(held.firm(3)).isEqualTo(new Pair(100L, 1L));
        assertThat(held.firmTable().writes() - writes).as("the firm's sum written once: never read halfway")
                .isEqualTo(1L);
    }

}
