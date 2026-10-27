package com.soliscode.market.session;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AuthFailureThrottlerTest {

    private static final Duration WINDOW = Duration.ofSeconds(60);
    private static final Duration LOCKOUT = Duration.ofSeconds(300);

    @Test
    void isLockedOut_returnsFalse_forUnknownCompId() {
        AuthFailureThrottler throttler = throttler(3);
        assertThat(throttler.isLockedOut("UNKNOWN")).isFalse();
    }

    @Test
    void failureCount_returnsZero_forUnknownCompId() {
        AuthFailureThrottler throttler = throttler(3);
        assertThat(throttler.failureCount("NEW")).isEqualTo(0);
    }

    @Test
    void recordFailure_incrementsCount() {
        AuthFailureThrottler throttler = throttler(5);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(2);
    }

    @Test
    void isLockedOut_returnsFalse_belowThreshold() {
        AuthFailureThrottler throttler = throttler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isFalse();
    }

    @Test
    void isLockedOut_returnsTrue_atThreshold() {
        AuthFailureThrottler throttler = throttler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isTrue();
    }

    @Test
    void isLockedOut_staysTrue_andFailuresWhileLockedOutAreNotCounted() {
        AuthFailureThrottler throttler = throttler(2);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isTrue();
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(2);
    }

    @Test
    void recordSuccess_clearsfailures() {
        AuthFailureThrottler throttler = throttler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordSuccess("CLIENT1");
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(0);
        assertThat(throttler.isLockedOut("CLIENT1")).isFalse();
    }

    @Test
    void unlock_clearsLockout() {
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
    void multipleCompIds_areTrackedIndependently() {
        AuthFailureThrottler throttler = throttler(2);
        throttler.recordFailure("A");
        throttler.recordFailure("A");
        throttler.recordFailure("B");

        assertThat(throttler.isLockedOut("A")).isTrue();
        assertThat(throttler.isLockedOut("B")).isFalse();
    }

    /// T-0280: failures more than the window apart don't add up.
    @Test
    void failures_outsideTheWindow_startANewCount() {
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
    void aLockout_endsAfterItsDuration() {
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
