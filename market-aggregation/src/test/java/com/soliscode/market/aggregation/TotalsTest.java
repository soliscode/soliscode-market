/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.Side;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/// T-0584 (ADR 058, section 2): the rules of each table of a replica's totals.
@Tag("unit")
class TotalsTest {

    private static final int BUY = Side.BUY.wireValue();
    private static final int SELL = Side.SELL.wireValue();

    private final Totals totals = new Totals();

    private static Totals.Filler filler(final int producer, final int side, final NotionalBasis basis) {
        return new Totals.Filler(7, 4, producer, side, basis);
    }

    @Test
    @DisplayName("an open record adds its firm's exposure and resting count under its producer; its close takes "
            + "them away and the row leaves")
    void openAndClose() {
        totals.open(new Totals.Counted(3, 1, 5_000L, 1L));
        totals.open(new Totals.Counted(3, 1, 2_000L, 0L));
        totals.open(new Totals.Counted(3, 2, 700L, 1L));

        assertThat(totals.firms()).containsExactly(
                entry(new Totals.FirmKey(3, 1), new Totals.Values(7_000L, 1L)),
                entry(new Totals.FirmKey(3, 2), new Totals.Values(700L, 1L)));

        totals.close(new Totals.Counted(3, 1, 5_000L, 1L));
        assertThat(totals.firms()).containsEntry(new Totals.FirmKey(3, 1), new Totals.Values(2_000L, 0L));
        totals.close(new Totals.Counted(3, 1, 2_000L, 0L));
        assertThat(totals.firms()).as("a row at 0 is removed").containsOnlyKeys(new Totals.FirmKey(3, 2));
    }

    @Test
    @DisplayName("an order of firm 0, or one that counted nothing, makes no row and no change")
    void nothingCountedMakesNoRow() {
        totals.open(new Totals.Counted(0, 1, 5_000L, 1L));
        totals.open(new Totals.Counted(3, 1, 0L, 0L));
        totals.open(Totals.Counted.NONE);
        totals.close(new Totals.Counted(3, 1, 0L, 0L));

        assertThat(totals.firms()).isEmpty();
        assertThat(totals.changed()).isFalse();
        assertThat(totals.changedFirms()).isEmpty();
    }

    @Test
    @DisplayName("a resting count alone, with no exposure, makes a row")
    void restingAloneCounts() {
        totals.open(new Totals.Counted(3, 1, 0L, 1L));

        assertThat(totals.firms()).containsExactly(entry(new Totals.FirmKey(3, 1), new Totals.Values(0L, 1L)));
    }

    @Test
    @DisplayName("a buy's fill adds to the quantity bought, a sell's to the quantity sold, by account, instrument "
            + "and producer")
    void fillBySide() {
        totals.fill(filler(1, BUY, NotionalBasis.DEFAULT), 0, 10, 1_000L);
        totals.fill(filler(1, BUY, NotionalBasis.DEFAULT), 0, 5, 1_000L);
        totals.fill(filler(1, SELL, NotionalBasis.DEFAULT), 0, 3, 1_000L);
        totals.fill(filler(2, SELL, NotionalBasis.DEFAULT), 0, 4, 1_000L);

        assertThat(totals.positions()).containsExactly(
                entry(new Totals.PositionKey(7, 4, 1), new Totals.Values(15L, 3L)),
                entry(new Totals.PositionKey(7, 4, 2), new Totals.Values(0L, 4L)));
    }

    @Test
    @DisplayName("a fill's daily notional is on the filler's basis: per unit, and percent of par with a multiplier")
    void dailyNotionalOnTheBasis() {
        NotionalBasis perUnit = NotionalBasis.DEFAULT;
        NotionalBasis ofPar = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1_000L);
        totals.fill(filler(1, BUY, perUnit), 0, 10, 2_500_000L);
        totals.fill(filler(1, SELL, perUnit), 0, 4, 2_500_000L);
        totals.fill(filler(1, BUY, ofPar), 1, 10, 990_000L);

        long perUnitNotional = perUnit.notional(10, 2_500_000L) + perUnit.notional(4, 2_500_000L);
        long ofParNotional = ofPar.notional(10, 990_000L);
        assertThat(ofParNotional).as("the bases differ").isNotEqualTo(perUnit.notional(10, 990_000L));
        assertThat(totals.volumes()).containsExactly(
                entry(new Totals.VolumeKey(7, 4, 1, 0), new Totals.Values(14L, perUnitNotional)),
                entry(new Totals.VolumeKey(7, 4, 1, 1), new Totals.Values(10L, ofParNotional)));
    }

    @Test
    @DisplayName("a shard's day end removes only that shard's daily volumes, notes them as changed, and leaves "
            + "positions as they are")
    void dayEndOfOneShard() {
        totals.fill(filler(1, BUY, NotionalBasis.DEFAULT), 0, 10, 1_000L);
        totals.fill(filler(2, BUY, NotionalBasis.DEFAULT), 0, 6, 1_000L);
        totals.fill(filler(1, BUY, NotionalBasis.DEFAULT), 1, 5, 1_000L);
        totals.clearChanges();

        totals.dayEnd(0);

        assertThat(totals.volumes()).containsOnlyKeys(new Totals.VolumeKey(7, 4, 1, 1));
        assertThat(totals.changedVolumes()).containsExactly(new Totals.VolumeKey(7, 4, 1, 0),
                new Totals.VolumeKey(7, 4, 2, 0));
        assertThat(totals.changedPositions()).isEmpty();
        assertThat(totals.positions()).containsEntry(new Totals.PositionKey(7, 4, 1), new Totals.Values(15L, 0L));
    }

    @Test
    @DisplayName("each change notes its key, a row that left too; clearing forgets them; a place's move alone is "
            + "a change")
    void changes() {
        assertThat(totals.changed()).isFalse();
        totals.open(new Totals.Counted(3, 1, 100L, 1L));
        totals.fill(filler(1, BUY, NotionalBasis.DEFAULT), 0, 1, 1_000L);

        assertThat(totals.changed()).isTrue();
        assertThat(totals.changedFirms()).containsExactly(new Totals.FirmKey(3, 1));
        assertThat(totals.changedPositions()).containsExactly(new Totals.PositionKey(7, 4, 1));
        assertThat(totals.changedVolumes()).containsExactly(new Totals.VolumeKey(7, 4, 1, 0));

        totals.clearChanges();
        assertThat(totals.changed()).isFalse();
        assertThat(totals.changedFirms()).isEmpty();

        totals.close(new Totals.Counted(3, 1, 100L, 1L));
        assertThat(totals.firms()).isEmpty();
        assertThat(totals.changedFirms()).as("a removed row is a changed one").containsExactly(
                new Totals.FirmKey(3, 1));
        assertThat(totals.firms().getOrDefault(new Totals.FirmKey(3, 1), Totals.Values.ZERO))
                .isEqualTo(Totals.Values.ZERO);

        totals.clearChanges();
        totals.placeMoved();
        assertThat(totals.changed()).isTrue();
        assertThat(totals.changedFirms()).isEmpty();
        totals.clearChanges();
        assertThat(totals.changed()).isFalse();
    }

    @Test
    @DisplayName("values saturate at Long.MAX_VALUE, as the gateway's do, rather than wrap")
    void saturation() {
        totals.fill(filler(1, BUY, NotionalBasis.DEFAULT), 0, Long.MAX_VALUE - 1, 1L);
        totals.fill(filler(1, BUY, NotionalBasis.DEFAULT), 0, 10, 1L);
        totals.open(new Totals.Counted(3, 1, Long.MAX_VALUE, 0L));
        totals.open(new Totals.Counted(3, 1, 5L, 0L));

        assertThat(totals.positions().get(new Totals.PositionKey(7, 4, 1)).first()).isEqualTo(Long.MAX_VALUE);
        assertThat(totals.volumes().get(new Totals.VolumeKey(7, 4, 1, 0)).first()).isEqualTo(Long.MAX_VALUE);
        assertThat(totals.firms().get(new Totals.FirmKey(3, 1)).first()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("the tables are ordered by their keys, whatever the order rows were made in")
    void keyOrder() {
        totals.open(new Totals.Counted(9, 1, 1L, 0L));
        totals.open(new Totals.Counted(3, 2, 1L, 0L));
        totals.open(new Totals.Counted(3, 1, 1L, 0L));

        assertThat(totals.firms().keySet()).containsExactly(new Totals.FirmKey(3, 1), new Totals.FirmKey(3, 2),
                new Totals.FirmKey(9, 1));
    }
}
