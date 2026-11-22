/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0260 (Feature 004 Rule R-2): open orders counted per session, per firm and for the venue,
/// each with its own optional limit.
@Tag("unit")
class RestingOrderCountsTest {

    private static final int SESSION_A = 1;
    private static final int SESSION_B = 2;
    private static final int SESSION_C = 3;
    private static final int FIRM_X = 10;
    private static final int FIRM_Y = 20;

    @Test
    @DisplayName("two sessions each under their limit are both accepted when their total is over it")
    void twoSessionsEachUnderTheirLimitAreBothAcceptedWhenTheirTotalIsOverIt() {
        RestingOrderCounts counts = new RestingOrderCounts(2, 0, 0);

        assertThat(counts.tryAdd(1L, SESSION_A, FIRM_X)).isNull();
        assertThat(counts.tryAdd(2L, SESSION_A, FIRM_X)).isNull();
        assertThat(counts.tryAdd(3L, SESSION_B, FIRM_Y)).isNull();
        assertThat(counts.tryAdd(4L, SESSION_B, FIRM_Y)).isNull();

        assertThat(counts.tryAdd(5L, SESSION_A, FIRM_X)).isEqualTo(RestingOrderCounts.Layer.SESSION);
        assertThat(counts.total()).isEqualTo(4);
    }

    @Test
    @DisplayName("a firm is limited across its sessions")
    void aFirmIsLimitedAcrossItsSessions() {
        RestingOrderCounts counts = new RestingOrderCounts(0, 2, 0);

        assertThat(counts.tryAdd(1L, SESSION_A, FIRM_X)).isNull();
        assertThat(counts.tryAdd(2L, SESSION_B, FIRM_X)).isNull();

        assertThat(counts.tryAdd(3L, SESSION_C, FIRM_X)).isEqualTo(RestingOrderCounts.Layer.FIRM);
        assertThat(counts.tryAdd(4L, SESSION_C, FIRM_Y)).as("another firm").isNull();
        assertThat(counts.tryAdd(5L, SESSION_C, 0)).as("no firm: not counted per firm").isNull();
        assertThat(counts.countOfFirm(FIRM_X)).isEqualTo(2);
    }

    @Test
    @DisplayName("the venue is limited across every session")
    void theVenueIsLimitedAcrossEverySession() {
        RestingOrderCounts counts = new RestingOrderCounts(10, 10, 3);
        counts.tryAdd(1L, SESSION_A, FIRM_X);
        counts.tryAdd(2L, SESSION_B, FIRM_Y);
        counts.tryAdd(3L, SESSION_C, FIRM_Y);

        assertThat(counts.tryAdd(4L, SESSION_A, FIRM_X)).isEqualTo(RestingOrderCounts.Layer.VENUE);
    }

    @Test
    @DisplayName("each refusal names its limit")
    void eachRefusalNamesItsLimit() {
        assertThat(RestingOrderCounts.Layer.SESSION.refusal())
                .isEqualTo("Maximum resting order count exceeded: session");
        assertThat(RestingOrderCounts.Layer.FIRM.refusal()).isEqualTo("Maximum resting order count exceeded: firm");
        assertThat(RestingOrderCounts.Layer.VENUE.refusal()).isEqualTo("Maximum resting order count exceeded: venue");
    }

    @Test
    @DisplayName("an order counted already is not counted again nor refused")
    void anOrderCountedAlreadyIsNotCountedAgainNorRefused() {
        RestingOrderCounts counts = new RestingOrderCounts(1, 1, 1);
        counts.tryAdd(1L, SESSION_A, FIRM_X);

        assertThat(counts.tryAdd(1L, SESSION_A, FIRM_X)).as("a cancel/replace of it").isNull();
        assertThat(counts.total()).isEqualTo(1);
    }

    @Test
    @DisplayName("an order that ends is no longer counted in any layer")
    void anOrderThatEndsIsNoLongerCountedInAnyLayer() {
        RestingOrderCounts counts = new RestingOrderCounts(1, 1, 1);
        counts.tryAdd(1L, SESSION_A, FIRM_X);

        counts.remove(1L);
        counts.remove(1L);

        assertThat(counts.countOfSession(SESSION_A)).isZero();
        assertThat(counts.countOfFirm(FIRM_X)).isZero();
        assertThat(counts.total()).isZero();
        assertThat(counts.tryAdd(2L, SESSION_A, FIRM_X)).isNull();
    }

    @Test
    @DisplayName("no limits set counts without refusing")
    void noLimitsSetCountsWithoutRefusing() {
        RestingOrderCounts counts = new RestingOrderCounts(0, 0, 0);
        for (long id = 1; id <= 5000; id++) {
            assertThat(counts.tryAdd(id, SESSION_A, FIRM_X)).isNull();
        }
        assertThat(counts.total()).isEqualTo(5000);

        counts.reset();
        assertThat(counts.total()).isZero();
    }

    @Test
    @DisplayName("orders counted and released on two threads leave the counts exact")
    void ordersCountedAndReleasedOnTwoThreadsLeaveTheCountsExact() throws InterruptedException {
        RestingOrderCounts counts = new RestingOrderCounts(0, 0, 0);
        Thread adder = new Thread(() -> {
            for (long id = 1; id <= 20_000; id++) {
                counts.tryAdd(id, (int) (id % 7), (int) (id % 3));
            }
        });
        Thread remover = new Thread(() -> {
            for (long id = 1; id <= 20_000; id++) {
                counts.remove(id);
            }
        });
        adder.start();
        adder.join();
        remover.start();
        Thread late = new Thread(() -> {
            for (long id = 20_001; id <= 30_000; id++) {
                counts.tryAdd(id, 1, 1);
            }
        });
        late.start();
        remover.join();
        late.join();

        assertThat(counts.total()).isEqualTo(10_000);
        assertThat(counts.countOfSession(1)).isEqualTo(10_000);
        assertThat(counts.countOfFirm(1)).isEqualTo(10_000);
    }
}
