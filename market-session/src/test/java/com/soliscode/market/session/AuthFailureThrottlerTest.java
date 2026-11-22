/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AuthFailureThrottlerTest {

    private static final Duration WINDOW = Duration.ofSeconds(60);
    private static final Duration LOCKOUT = Duration.ofSeconds(300);

    @Test
    @DisplayName("is locked out returns false for unknown comp id")
    void isLockedOutReturnsFalseForUnknownCompId() {
        AuthFailureThrottler throttler = throttler(3);
        assertThat(throttler.isLockedOut("UNKNOWN")).isFalse();
    }

    @Test
    @DisplayName("failure count returns zero for unknown comp id")
    void failureCountReturnsZeroForUnknownCompId() {
        AuthFailureThrottler throttler = throttler(3);
        assertThat(throttler.failureCount("NEW")).isEqualTo(0);
    }

    @Test
    @DisplayName("record failure increments count")
    void recordFailureIncrementsCount() {
        AuthFailureThrottler throttler = throttler(5);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(2);
    }

    @Test
    @DisplayName("is locked out returns false below threshold")
    void isLockedOutReturnsFalseBelowThreshold() {
        AuthFailureThrottler throttler = throttler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isFalse();
    }

    @Test
    @DisplayName("is locked out returns true at threshold")
    void isLockedOutReturnsTrueAtThreshold() {
        AuthFailureThrottler throttler = throttler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isTrue();
    }

    @Test
    @DisplayName("is locked out stays true and failures while locked out are not counted")
    void isLockedOutStaysTrueAndFailuresWhileLockedOutAreNotCounted() {
        AuthFailureThrottler throttler = throttler(2);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isTrue();
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(2);
    }

    @Test
    @DisplayName("record success clearsfailures")
    void recordSuccessClearsfailures() {
        AuthFailureThrottler throttler = throttler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordSuccess("CLIENT1");
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(0);
        assertThat(throttler.isLockedOut("CLIENT1")).isFalse();
    }

    @Test
    @DisplayName("unlock clears lockout")
    void unlockClearsLockout() {
        AuthFailureThrottler throttler = throttler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isTrue();

        throttler.unlock("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isFalse();
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(0);
    }

    @Test
    @DisplayName("multiple comp ids are tracked independently")
    void multipleCompIdsAreTrackedIndependently() {
        AuthFailureThrottler throttler = throttler(2);
        throttler.recordFailure("A");
        throttler.recordFailure("A");
        throttler.recordFailure("B");

        assertThat(throttler.isLockedOut("A")).isTrue();
        assertThat(throttler.isLockedOut("B")).isFalse();
    }

    /// T-0280: failures more than the window apart don't add up.
    @Test
    @DisplayName("failures outside the window start a new count")
    void failuresOutsideTheWindowStartANewCount() {
        AtomicLong now = new AtomicLong();
        AuthFailureThrottler throttler = new AuthFailureThrottler(3, WINDOW, LOCKOUT, now::get);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        now.addAndGet(WINDOW.toNanos());
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(1);
        assertThat(throttler.isLockedOut("CLIENT1")).isFalse();
    }

    /// T-0280: a lockout ends after its duration, and failures while locked out don't extend it.
    @Test
    @DisplayName("a lockout ends after its duration")
    void aLockoutEndsAfterItsDuration() {
        AtomicLong now = new AtomicLong();
        AuthFailureThrottler throttler = new AuthFailureThrottler(2, WINDOW, LOCKOUT, now::get);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isTrue();

        now.addAndGet(LOCKOUT.toNanos() - 1);
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).as("just before the end").isTrue();
        now.addAndGet(1);
        assertThat(throttler.isLockedOut("CLIENT1")).as("at the end").isFalse();
        assertThat(throttler.failureCount("CLIENT1")).isZero();
    }

    private static AuthFailureThrottler throttler(final int threshold) {
        return new AuthFailureThrottler(threshold, WINDOW, LOCKOUT);
    }
}
