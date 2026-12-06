/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0587 (ADR 059, sections 1 and 2): the lists, their digests, and a firm's list replacing the
/// venue's.
@Tag("unit")
class BreachLevelListTest {

    @Test
    @DisplayName("the digest is stable for the same list and changes with any value of it")
    void theDigestIsStableAndListSensitive() {
        BreachLevelList list = BreachLevelFixtures.eurex();
        assertThat(BreachLevelFixtures.eurex().digest()).isEqualTo(list.digest()).isNotZero();
        assertThat(BreachLevelFixtures.eurex()).isEqualTo(list).hasSameHashCodeAs(list);
        assertThat(BreachLevelList.EMPTY.digest()).isZero();

        List<BreachLevel> levels = new ArrayList<>(list.levels());
        BreachLevel throttle = levels.get(1);
        levels.set(1, new BreachLevel(throttle.at(), throttle.action(), throttle.gapNanos() + 1, throttle.release(),
                throttle.releaseBelow()));
        assertThat(new BreachLevelList(levels).digest()).as("another gap").isNotEqualTo(list.digest());
        levels.set(1, new BreachLevel(throttle.at(), throttle.action(), throttle.gapNanos(), throttle.release(), 84));
        assertThat(new BreachLevelList(levels).digest()).as("another release-below").isNotEqualTo(list.digest());
        assertThat(new BreachLevelList(list.levels().subList(0, 3)).digest()).as("a level fewer")
                .isNotEqualTo(list.digest());
        assertThat(list.toString()).contains("THROTTLE");
    }

    @Test
    @DisplayName("a list has at most eight levels")
    void aListHasAtMostEightLevels() {
        List<BreachLevel> nine = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            nine.add(new BreachLevel(i * 10, BreachAction.ALERT, 0L, BreachLevel.Release.AUTO, i * 10 - 5));
        }
        assertThatThrownBy(() -> new BreachLevelList(nine)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a firm's list replaces the venue's whole, an empty one turns it off, and others keep the venue's")
    void aFirmsListReplacesTheVenues() {
        BreachLevelList venue = BreachLevelFixtures.eurex();
        BreachLevelList own = new BreachLevelList(List.of(
                new BreachLevel(95, BreachAction.HALT, 0L, BreachLevel.Release.OPERATOR, 0)));
        BreachLevelLists lists = new BreachLevelLists(Map.of(BreachLimit.FIRM_OPEN_EXPOSURE, venue),
                Map.of(7, Map.of(BreachLimit.FIRM_OPEN_EXPOSURE, own), 8,
                        Map.of(BreachLimit.FIRM_OPEN_EXPOSURE, BreachLevelList.EMPTY)));

        assertThat(lists.listFor(7, BreachLimit.FIRM_OPEN_EXPOSURE)).isEqualTo(own);
        assertThat(lists.listFor(8, BreachLimit.FIRM_OPEN_EXPOSURE).isEmpty()).isTrue();
        assertThat(lists.listFor(9, BreachLimit.FIRM_OPEN_EXPOSURE)).isEqualTo(venue);
        assertThat(lists.listFor(7, BreachLimit.FIRM_RESTING_ORDERS).isEmpty()).as("no venue list").isTrue();
        assertThat(lists.isOff()).isFalse();
        assertThat(lists.venueHasLevels(BreachLimit.FIRM_OPEN_EXPOSURE)).isTrue();
        assertThat(lists.venueHasLevels(BreachLimit.FIRM_RESTING_ORDERS)).isFalse();
        assertThat(lists.firmsWithOwnLists()).containsExactlyInAnyOrder(7, 8);
        assertThat(lists.toString()).contains("venue");
        assertThat(BreachLevelLists.OFF.isOff()).isTrue();
        assertThat(new BreachLevelLists(Map.of(), Map.of(8, Map.of(BreachLimit.FIRM_OPEN_EXPOSURE,
                BreachLevelList.EMPTY))).isOff()).as("only empty lists").isTrue();
    }
}
