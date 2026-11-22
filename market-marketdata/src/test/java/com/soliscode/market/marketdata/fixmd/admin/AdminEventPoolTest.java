/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.admin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

final class AdminEventPoolTest {

    @Test
    void acquireAndReleaseRoundTrip() {
        final AdminEventPool pool = new AdminEventPool(2);
        final AdminEvent a = pool.acquire();
        final AdminEvent b = pool.acquire();
        assertThat(a).isNotNull();
        assertThat(b).isNotNull();
        assertThat(a).isNotSameAs(b);
        assertThat(pool.acquire()).isNull();

        pool.release(a);
        assertThat(pool.acquire()).isSameAs(a);
    }

    @Test
    void resetsEventOnRelease() {
        final AdminEventPool pool = new AdminEventPool(1);
        final AdminEvent ev = pool.acquire();
        assertThat(ev).isNotNull();
        ev.populate("fix.4.4.standard", 1, 5L, "RuntimeException",
                new byte[] { 'b', 'o', 'o', 'm' }, 4,
                "encodeIncrementalRefreshBody", 42, 1_000_000L);
        pool.release(ev);
        final AdminEvent reacquired = pool.acquire();
        assertThat(reacquired).isSameAs(ev);
        assertThat(reacquired.formatId()).isEmpty();
        assertThat(reacquired.errorCount()).isZero();
        assertThat(reacquired.messageLength()).isZero();
    }
}
