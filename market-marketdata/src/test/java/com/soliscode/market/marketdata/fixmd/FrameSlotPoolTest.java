/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class FrameSlotPoolTest {

    @Test
    void exhaustionReturnsNull() {
        final FrameSlotPool pool = new FrameSlotPool(2, 1024);
        final FrameSlot a = pool.acquire();
        final FrameSlot b = pool.acquire();
        assertThat(a).isNotNull();
        assertThat(b).isNotNull();
        assertThat(a).isNotSameAs(b);
        assertThat(pool.acquire()).isNull();
    }

    @Test
    void releaseResetsSlotAndMakesItAcquirable() {
        final FrameSlotPool pool = new FrameSlotPool(1, 1024);
        final FrameSlot slot = pool.acquire();
        assertThat(slot).isNotNull();
        final SubscriberSnapshot subscriber = new SubscriberSnapshot(
                new Session("C", "M", 1, SessionType.MARKET_DATA, Set.of(),
                        false, false, 0L, 0L),
                0, new SessionStateHolder(SessionState.PENDING_SNAPSHOT), null,
                new byte[] { 'm' }, 1L);
        slot.populate(subscriber, new byte[] { 1 }, 0, 1, true, 0,
                /*spliceOffset=*/ -1, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, /*rptSeq=*/ 0L);
        pool.release(slot);

        final FrameSlot reacquired = pool.acquire();
        assertThat(reacquired).isSameAs(slot);
        // bodyBuf is owned by the slot and never null after the refactor;
        // empty state is signalled by bodyLength == 0.
        assertThat(reacquired.bodyBuf()).isNotNull();
        assertThat(reacquired.bodyLength()).isZero();
        assertThat(reacquired.initialSnapshot()).isFalse();
    }

    @Test
    void inUseCountTracksOutstanding() {
        final FrameSlotPool pool = new FrameSlotPool(3, 1024);
        assertThat(pool.inUseCount()).isZero();
        final FrameSlot a = pool.acquire();
        assertThat(pool.inUseCount()).isEqualTo(1);
        final FrameSlot b = pool.acquire();
        assertThat(pool.inUseCount()).isEqualTo(2);
        pool.release(a);
        assertThat(pool.inUseCount()).isEqualTo(1);
        pool.release(b);
        assertThat(pool.inUseCount()).isZero();
    }

    @Test
    void releaseRejectsForeignSlot() {
        final FrameSlotPool pool = new FrameSlotPool(1, 1024);
        assertThatThrownBy(() -> pool.release(new FrameSlot(1024)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
