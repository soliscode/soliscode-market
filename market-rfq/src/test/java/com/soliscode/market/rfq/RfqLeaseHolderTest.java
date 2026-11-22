/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.rfq.RfqEngineTestSupport.AlwaysHeldLeaseManager;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class RfqLeaseHolderTest {

    private static final class CapturingLeaseManager implements LeaseManager {
        long acquireReturn = -1;
        long lastHeartbeatToken = Long.MIN_VALUE;
        long lastReleaseToken = Long.MIN_VALUE;
        boolean held = false;
        long fencingTokenReturn = -1;

        @Override public long tryAcquire() { return acquireReturn; }
        @Override public void heartbeat(final long t) { lastHeartbeatToken = t; }
        @Override public void release(final long t) { lastReleaseToken = t; }
        @Override public boolean isHeld() { return held; }
        @Override public long currentFencingToken() { return fencingTokenReturn; }
    }

    @Test
    @DisplayName("is held delegates to lease manager")
    void isHeldDelegatesToLeaseManager() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        mgr.held = true;
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);
        assertThat(holder.isHeld()).isTrue();
    }

    @Test
    @DisplayName("current fencing token delegates to lease manager")
    void currentFencingTokenDelegatesToLeaseManager() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        mgr.fencingTokenReturn = 42L;
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);
        assertThat(holder.currentFencingToken()).isEqualTo(42L);
    }

    @Test
    @DisplayName("heartbeat calls manager after successful acquire")
    void heartbeatCallsManagerAfterSuccessfulAcquire() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        mgr.acquireReturn = 7L;
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);

        holder.tryAcquire();
        holder.heartbeat();

        assertThat(mgr.lastHeartbeatToken).isEqualTo(7L);
    }

    @Test
    @DisplayName("heartbeat is no op before acquire")
    void heartbeatIsNoOpBeforeAcquire() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);

        holder.heartbeat(); // fencingToken still -1

        assertThat(mgr.lastHeartbeatToken).isEqualTo(Long.MIN_VALUE); // never called
    }

    @Test
    @DisplayName("try acquire stores fencing token on success")
    void tryAcquireStoresFencingTokenOnSuccess() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        mgr.acquireReturn = 5L;
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);

        long token = holder.tryAcquire();

        assertThat(token).isEqualTo(5L);
        // heartbeat should now work
        holder.heartbeat();
        assertThat(mgr.lastHeartbeatToken).isEqualTo(5L);
    }

    @Test
    @DisplayName("try acquire does not store fencing token on failure")
    void tryAcquireDoesNotStoreFencingTokenOnFailure() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        mgr.acquireReturn = -1L;
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);

        long token = holder.tryAcquire();

        assertThat(token).isEqualTo(-1L);
        // heartbeat is still a no-op since fencingToken remains -1
        holder.heartbeat();
        assertThat(mgr.lastHeartbeatToken).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    @DisplayName("release calls manager with stored token")
    void releaseCallsManagerWithStoredToken() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        mgr.acquireReturn = 3L;
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);
        holder.tryAcquire();

        holder.release();

        assertThat(mgr.lastReleaseToken).isEqualTo(3L);
    }

    @Test
    @DisplayName("release is no op when not acquired")
    void releaseIsNoOpWhenNotAcquired() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);

        holder.release(); // no-op: fencingToken = -1

        assertThat(mgr.lastReleaseToken).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    @DisplayName("release resets token so subsequent heartbeat is no op")
    void releaseResetsTokenSoSubsequentHeartbeatIsNoOp() {
        CapturingLeaseManager mgr = new CapturingLeaseManager();
        mgr.acquireReturn = 9L;
        RfqLeaseHolder holder = new RfqLeaseHolder(mgr);
        holder.tryAcquire();
        holder.release();

        mgr.lastHeartbeatToken = Long.MIN_VALUE; // reset capture
        holder.heartbeat(); // token is now -1 again

        assertThat(mgr.lastHeartbeatToken).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void wrapsAlwaysHeldLeaseManager() {
        RfqLeaseHolder holder = new RfqLeaseHolder(new AlwaysHeldLeaseManager());
        assertThat(holder.isHeld()).isTrue();
        assertThat(holder.currentFencingToken()).isEqualTo(1L);
    }
}
