package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AuthFailureThrottlerTest {

    @Test
    void isLockedOut_returnsFalse_forUnknownCompId() {
        AuthFailureThrottler throttler = new AuthFailureThrottler(3);
        assertThat(throttler.isLockedOut("UNKNOWN")).isFalse();
    }

    @Test
    void failureCount_returnsZero_forUnknownCompId() {
        AuthFailureThrottler throttler = new AuthFailureThrottler(3);
        assertThat(throttler.failureCount("NEW")).isEqualTo(0);
    }

    @Test
    void recordFailure_incrementsCount() {
        AuthFailureThrottler throttler = new AuthFailureThrottler(5);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(2);
    }

    @Test
    void isLockedOut_returnsFalse_belowThreshold() {
        AuthFailureThrottler throttler = new AuthFailureThrottler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isFalse();
    }

    @Test
    void isLockedOut_returnsTrue_atThreshold() {
        AuthFailureThrottler throttler = new AuthFailureThrottler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isTrue();
    }

    @Test
    void isLockedOut_returnsTrue_aboveThreshold() {
        AuthFailureThrottler throttler = new AuthFailureThrottler(2);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        assertThat(throttler.isLockedOut("CLIENT1")).isTrue();
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(3);
    }

    @Test
    void recordSuccess_clearsfailures() {
        AuthFailureThrottler throttler = new AuthFailureThrottler(3);
        throttler.recordFailure("CLIENT1");
        throttler.recordFailure("CLIENT1");
        throttler.recordSuccess("CLIENT1");
        assertThat(throttler.failureCount("CLIENT1")).isEqualTo(0);
        assertThat(throttler.isLockedOut("CLIENT1")).isFalse();
    }

    @Test
    void unlock_clearsLockout() {
        AuthFailureThrottler throttler = new AuthFailureThrottler(3);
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
        AuthFailureThrottler throttler = new AuthFailureThrottler(2);
        throttler.recordFailure("A");
        throttler.recordFailure("A");
        throttler.recordFailure("B");

        assertThat(throttler.isLockedOut("A")).isTrue();
        assertThat(throttler.isLockedOut("B")).isFalse();
    }
}
