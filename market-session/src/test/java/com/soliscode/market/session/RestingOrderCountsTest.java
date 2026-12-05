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

    // --- T-0584 (ADR 058, sections 1 and 4) ---

    @Test
    @DisplayName("T-0584: the other gateways' resting orders of a firm count toward its limit only")
    void othersOfTheFirmCountTowardItsLimitOnly() {
        RestingOrderCounts counts = new RestingOrderCounts(0, 3, 0);
        assertThat(counts.tryAdd(1L, SESSION_A, FIRM_X, 1L)).isNull();

        assertThat(counts.tryAdd(2L, SESSION_A, FIRM_X, 2L)).as("1 own + 2 others: at the limit")
                .isEqualTo(RestingOrderCounts.Layer.FIRM);
        assertThat(counts.tryAdd(2L, SESSION_A, FIRM_X, 1L)).isNull();
        assertThat(counts.countOfFirm(FIRM_X)).as("the others are not stored").isEqualTo(2);
        assertThat(counts.tryAdd(3L, SESSION_B, FIRM_Y, 2L)).as("another firm's own count is 0").isNull();
        assertThat(counts.tryAdd(4L, SESSION_C, 0, 100L)).as("no firm: no firm limit").isNull();
        assertThat(counts.tryAdd(1L, SESSION_A, FIRM_X, 100L)).as("an order counted already is never refused")
                .isNull();
        assertThat(counts.total()).isEqualTo(4);
    }

    @Test
    @DisplayName("T-0584: others do not count without a firm limit, nor toward a session's")
    void othersDoNotCountWithoutAFirmLimit() {
        RestingOrderCounts counts = new RestingOrderCounts(2, 0, 0);

        assertThat(counts.tryAdd(1L, SESSION_A, FIRM_X, 1_000L)).isNull();
        assertThat(counts.tryAdd(2L, SESSION_A, FIRM_X, 1_000L)).isNull();
        assertThat(counts.tryAdd(3L, SESSION_A, FIRM_X, 0L)).isEqualTo(RestingOrderCounts.Layer.SESSION);
    }

    @Test
    @DisplayName("T-0584: countedForFirm says whether an order is counted with a firm")
    void countedForFirmSaysWhetherAnOrderIsCountedWithAFirm() {
        RestingOrderCounts counts = new RestingOrderCounts(0, 0, 0);
        counts.tryAdd(1L, SESSION_A, FIRM_X);
        counts.tryAdd(2L, SESSION_A, 0);
        counts.install(3L, SESSION_B, FIRM_Y);

        assertThat(counts.countedForFirm(1L)).isTrue();
        assertThat(counts.countedForFirm(2L)).as("counted, but with no firm").isFalse();
        assertThat(counts.countedForFirm(3L)).as("installed by a read-back").isTrue();
        assertThat(counts.countedForFirm(9L)).as("not counted").isFalse();
        counts.remove(1L);
        assertThat(counts.countedForFirm(1L)).isFalse();
    }

    @Test
    @DisplayName("T-0584: limitsFirms is whether a firm limit above 0 is set")
    void limitsFirmsIsWhetherAFirmLimitIsSet() {
        assertThat(new RestingOrderCounts(5, 1, 5).limitsFirms()).isTrue();
        assertThat(new RestingOrderCounts(5, 0, 5).limitsFirms()).isFalse();
        assertThat(new RestingOrderCounts(5, -1, 5).limitsFirms()).isFalse();
    }
}
