/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.MemberIdLeasePool.Lease;
import com.soliscode.market.test.MemberIdLeasePool.Role;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0139 — unit tests for the monotonic, never-reused member-ID allocator,
/// using the package-private deterministic constructor (explicit base) so the
/// slot numbers are independent of `surefire.forkNumber`.
class MemberIdLeasePoolTest {

    @Test
    @DisplayName("acquire hands out distinct monotonic slots")
    void acquireHandsOutDistinctMonotonicSlots() {
        MemberIdLeasePool pool = new MemberIdLeasePool(Role.ORDER_ENTRY, /*base=*/ 100);
        Set<Integer> slots = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            slots.add(pool.acquire().slot());
        }
        assertThat(slots).containsExactly(100, 101, 102, 103, 104);
    }

    @Test
    @DisplayName("acquire never reuses even after release")
    void acquireNeverReusesEvenAfterRelease() {
        MemberIdLeasePool pool = new MemberIdLeasePool(Role.MARKET_DATA, /*base=*/ 1);
        Lease first = pool.acquire();
        pool.release(first);                 // no-op
        Lease second = pool.acquire();
        assertThat(second.slot())
                .as("a released slot is never handed out again")
                .isNotEqualTo(first.slot());
        assertThat(second.slot()).isEqualTo(first.slot() + 1);
    }

    @Test
    @DisplayName("for role returns disjoint slot streams per role")
    void forRoleReturnsDisjointSlotStreamsPerRole() {
        // Production singletons: OE / MD / DC must never collide on a slot.
        int oe = MemberIdLeasePool.forRole(Role.ORDER_ENTRY).acquire().slot();
        int md = MemberIdLeasePool.forRole(Role.MARKET_DATA).acquire().slot();
        int dc = MemberIdLeasePool.forRole(Role.DROP_COPY).acquire().slot();
        assertThat(Set.of(oe, md, dc)).hasSize(3);
        // Roles are offset by ROLE_STRIDE (100k), so they are far apart.
        assertThat(Math.abs(md - oe)).isGreaterThanOrEqualTo(1_000);
        assertThat(Math.abs(dc - md)).isGreaterThanOrEqualTo(1_000);
    }

    @Test
    @DisplayName("lease formats topology specific comp id")
    void leaseFormatsTopologySpecificCompId() {
        Lease lease = new Lease(Role.ORDER_ENTRY, 7);
        assertThat(lease.compId("CPOOLOE")).isEqualTo("CPOOLOE-7");
        assertThat(lease.compId("ARTIOCMDPOOL")).isEqualTo("ARTIOCMDPOOL-7");
    }
}
