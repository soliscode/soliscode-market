package com.soliscode.market.test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.MemberIdLeasePool.Lease;
import com.soliscode.market.test.MemberIdLeasePool.Role;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0139 — unit tests for the member-ID lease pool's leasing + cooldown logic,
/// using the package-private deterministic constructor (explicit size / cooldown
/// / fork base) so timing is controlled and not dependent on `surefire.forkNumber`.
class MemberIdLeasePoolTest {

    @Test
    void acquire_handsOutDistinctSlotsInForkSubRange() {
        MemberIdLeasePool pool = new MemberIdLeasePool(Role.ORDER_ENTRY, 4, 1_000L, /*forkSlotBase=*/ 5);
        Set<Integer> slots = new HashSet<>();
        for (int i = 0; i < 4; i++) {
            slots.add(pool.acquire().slot());
        }
        assertThat(slots).containsExactlyInAnyOrder(5, 6, 7, 8);
    }

    @Test
    void acquire_throwsWhenPoolExhausted() {
        MemberIdLeasePool pool = new MemberIdLeasePool(Role.ORDER_ENTRY, 2, 60_000L, 1);
        pool.acquire();
        pool.acquire();
        assertThatThrownBy(pool::acquire)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exhausted");
    }

    @Test
    void release_putsSlotInCooldownBeforeReuse() {
        long cooldownMs = 150L;
        MemberIdLeasePool pool = new MemberIdLeasePool(Role.MARKET_DATA, 1, cooldownMs, /*forkSlotBase=*/ 1);
        Lease first = pool.acquire();
        assertThat(first.slot()).isEqualTo(1);

        long releaseAt = System.nanoTime();
        pool.release(first);

        // Only one slot, just released → re-acquire must wait out the cooldown.
        Lease second = pool.acquire();
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseAt);
        assertThat(second.slot()).isEqualTo(1);
        assertThat(waitedMs)
                .as("re-acquire of a just-released slot waits ~cooldown")
                .isGreaterThanOrEqualTo(cooldownMs - 30L);
    }

    @Test
    void release_letsOtherSlotsBeTakenImmediately() {
        MemberIdLeasePool pool = new MemberIdLeasePool(Role.ORDER_ENTRY, 3, 60_000L, 1);
        Lease a = pool.acquire();
        pool.release(a);
        // With a long cooldown, slot `a` is parked; the next acquire should
        // immediately take a *different* free slot rather than block.
        long start = System.nanoTime();
        Lease b = pool.acquire();
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(b.slot()).isNotEqualTo(a.slot());
        assertThat(waitedMs).as("a free slot is taken without blocking").isLessThan(100L);
    }

    @Test
    void release_rejectsWrongRole() {
        MemberIdLeasePool oe = new MemberIdLeasePool(Role.ORDER_ENTRY, 2, 1_000L, 1);
        Lease mdLease = new Lease(Role.MARKET_DATA, 1, 0);
        assertThatThrownBy(() -> oe.release(mdLease))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lease_formatsTopologySpecificCompId() {
        Lease lease = new Lease(Role.ORDER_ENTRY, 7, 6);
        assertThat(lease.compId("CPOOLOE")).isEqualTo("CPOOLOE-7");
        assertThat(lease.compId("AMDPOOL")).isEqualTo("AMDPOOL-7");
    }

    @Test
    void registeredSlotRange_coversAllForks() {
        // Default PER_FORK_SIZE is 16 (or -Dmarket.test.member.pool.size).
        int[] range = MemberIdLeasePool.registeredSlotRange(2);
        assertThat(range[0]).isEqualTo(1);
        assertThat(range[1]).isGreaterThanOrEqualTo(range[0]);
    }
}
