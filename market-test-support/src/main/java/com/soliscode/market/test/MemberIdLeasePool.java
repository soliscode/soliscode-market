package com.soliscode.market.test;

import java.util.concurrent.locks.LockSupport;

/// T-0139 — leases unique FIX member (CompID) *slots* to system tests so that
/// no two live (or recently-closed) sessions ever share a CompID, which is the
/// root cause of the `DUPLICATE_SESSION` flakiness under parallel/`reuseForks`
/// execution.
///
/// **Per-fork partition.** Like {@link SharedPortAllocator} (T-0063), each
/// surefire fork owns a disjoint slot sub-range keyed off `surefire.forkNumber`,
/// so two concurrent fork JVMs never lease the same slot. Slot numbers are
/// 1-based and globally stable: fork F (1-based) owns
/// `[(F-1)*perForkSize + 1 .. F*perForkSize]`. The full registered range a
/// venue must accept is therefore `[1 .. perForkSize * maxForks]` per role.
///
/// **Cooldown before reuse.** A released slot is not handed out again until a
/// cooldown elapses, giving the engine time to fully reap the prior session.
/// Combined with the clean-logout-await already in the test clients' `stop()`,
/// this closes the reuse race. Because the pool round-robins, a small pool means
/// a slot is rarely re-handed-out before its cooldown is up anyway — the cooldown
/// is a backstop, not the common path.
///
/// **Lifetime.** Static per-JVM (per-fork) state, mirroring `SharedPortAllocator`.
/// Slots are acquired per cached-client lifetime (per test class / per bundle)
/// and returned on teardown via the harness base classes. The slot→CompID string
/// mapping is the caller's (topology-specific prefix); the pool owns only the
/// numeric slot + its lease/cooldown state so the CompID stays stable for venue
/// registration.
public final class MemberIdLeasePool {

    /// FIX session roles that lease from independent sub-pools (a test usually
    /// holds one order-entry and one market-data session concurrently).
    public enum Role {
        ORDER_ENTRY,
        MARKET_DATA,
        DROP_COPY
    }

    /// Slots per fork per role. Override with `-Dmarket.test.member.pool.size`.
    /// Sized for the within-fork peak: the live bundle's sessions (OE+MD+a few
    /// `additional*` clients) plus the just-released prior bundle cooling down.
    private static final int PER_FORK_SIZE =
            Integer.getInteger("market.test.member.pool.size", 16);

    /// Cooldown before a released slot may be re-leased. Override with
    /// `-Dmarket.test.member.pool.cooldown.ms`.
    private static final long COOLDOWN_MS =
            Long.getLong("market.test.member.pool.cooldown.ms", 3_000L);

    /// Max time {@link #acquire} will wait for a cooling-down slot before
    /// failing (only hit if the pool is genuinely exhausted under load).
    private static final long ACQUIRE_TIMEOUT_MS = 30_000L;

    private static final int FORK_NUMBER = ForkNumber.read();

    /// Per-slot {@code state[]} sentinels: free / currently held.
    private static final long AVAILABLE = 0L;
    private static final long LEASED = -1L;

    private static final MemberIdLeasePool ORDER_ENTRY_POOL = new MemberIdLeasePool(Role.ORDER_ENTRY);
    private static final MemberIdLeasePool MARKET_DATA_POOL = new MemberIdLeasePool(Role.MARKET_DATA);
    private static final MemberIdLeasePool DROP_COPY_POOL = new MemberIdLeasePool(Role.DROP_COPY);

    private final Role role;
    private final int perForkSize;
    private final long cooldownMs;
    private final int forkSlotBase;
    /// `state[i]` is `AVAILABLE` (free), `LEASED` (currently held), or a
    /// positive release timestamp (in cooldown until timestamp + cooldownMs).
    private final long[] state;

    private MemberIdLeasePool(final Role roleArg) {
        this(roleArg, PER_FORK_SIZE, COOLDOWN_MS, (FORK_NUMBER - 1) * PER_FORK_SIZE + 1);
    }

    /// Package-private constructor for deterministic unit testing (explicit
    /// size / cooldown / fork base).
    MemberIdLeasePool(final Role roleArg, final int perForkSizeArg,
                      final long cooldownMsArg, final int forkSlotBaseArg) {
        this.role = roleArg;
        this.perForkSize = perForkSizeArg;
        this.cooldownMs = cooldownMsArg;
        this.forkSlotBase = forkSlotBaseArg;
        this.state = new long[perForkSizeArg];
    }

    /// Returns the shared per-fork pool for {@code role}.
    public static MemberIdLeasePool forRole(final Role role) {
        return switch (role) {
            case ORDER_ENTRY -> ORDER_ENTRY_POOL;
            case MARKET_DATA -> MARKET_DATA_POOL;
            case DROP_COPY -> DROP_COPY_POOL;
        };
    }

    /// The full inclusive slot range `[low, high]` that a venue must register
    /// for this role to accept any leased member, across all forks. Use when
    /// generating the registered CompID set.
    ///
    /// @param maxForks the configured surefire `forkCount`
    /// @return a two-element array `{lowSlot, highSlot}` (1-based, inclusive)
    public static int[] registeredSlotRange(final int maxForks) {
        return new int[]{1, PER_FORK_SIZE * Math.max(1, maxForks)};
    }

    /// Leases a free slot from this fork's sub-range whose cooldown (if any) has
    /// elapsed. Blocks up to {@link #ACQUIRE_TIMEOUT_MS} for a cooling-down slot
    /// if all are momentarily unavailable.
    ///
    /// @return a {@link Lease}; call {@link Lease#compId(String)} to form the
    ///         topology-specific CompID and {@link #release(Lease)} on teardown
    public synchronized Lease acquire() {
        long deadline = System.currentTimeMillis() + ACQUIRE_TIMEOUT_MS;
        while (true) {
            long now = System.currentTimeMillis();
            // Prefer a never-used (fresh) slot so every slot is exercised once
            // before any is recycled; only then recycle the *longest-idle* slot.
            // Picking the lowest-index free slot instead would re-hand-out a
            // just-released slot the instant its cooldown elapses — racing a
            // still-lingering engine session (the residual DUPLICATE_SESSION).
            int freshIdx = -1;
            int lruIdx = -1;
            long lruReleasedAt = Long.MAX_VALUE;
            long soonestReadyAt = Long.MAX_VALUE;
            for (int i = 0; i < perForkSize; i++) {
                long s = state[i];
                if (s == AVAILABLE) {
                    freshIdx = i;
                    break;
                }
                if (s != LEASED) {
                    long readyAt = s + cooldownMs;
                    if (readyAt <= now) {
                        if (s < lruReleasedAt) {
                            lruReleasedAt = s;
                            lruIdx = i;
                        }
                    } else {
                        soonestReadyAt = Math.min(soonestReadyAt, readyAt);
                    }
                }
            }
            int freeIdx = (freshIdx >= 0) ? freshIdx : lruIdx;
            if (freeIdx >= 0) {
                state[freeIdx] = LEASED;
                return new Lease(role, forkSlotBase + freeIdx, freeIdx);
            }
            if (now >= deadline || soonestReadyAt == Long.MAX_VALUE) {
                throw new IllegalStateException(
                        "Member-ID pool exhausted (role=" + role + ", fork=" + FORK_NUMBER
                                + ", size=" + perForkSize + "). Raise "
                                + "-Dmarket.test.member.pool.size or check for leaked leases.");
            }
            long waitMs = Math.min(soonestReadyAt - now, deadline - now);
            LockSupport.parkNanos(Math.max(1L, waitMs) * 1_000_000L);
        }
    }

    /// Returns a leased slot to the pool, starting its reuse cooldown. The
    /// caller must have already stopped the client (clean logout/disconnect)
    /// so the engine reaps the session during the cooldown.
    public synchronized void release(final Lease lease) {
        if (lease.role() != role) {
            throw new IllegalArgumentException("Lease role " + lease.role()
                    + " returned to " + role + " pool");
        }
        state[lease.index()] = System.currentTimeMillis();
    }

    /// A leased member slot. {@link #slot()} is globally unique per fork and
    /// stable; {@link #compId(String)} forms the registered CompID string.
    public record Lease(Role role, int slot, int index) {

        /// The topology-specific CompID for this lease, e.g.
        /// {@code compId("CPOOLOE")} → {@code "CPOOLOE-7"}.
        public String compId(final String prefix) {
            return prefix + "-" + slot;
        }
    }

    /// Shared `surefire.forkNumber` reader (same semantics as
    /// {@link SharedPortAllocator}): the per-fork number, or 1 outside surefire.
    private static final class ForkNumber {
        private ForkNumber() {
        }

        static int read() {
            for (String key : new String[]{"surefire.forkNumber", "forkNumber"}) {
                String prop = System.getProperty(key);
                if (prop == null || prop.isBlank()) {
                    continue;
                }
                try {
                    int n = Integer.parseInt(prop.trim());
                    if (n >= 1) {
                        return n;
                    }
                } catch (NumberFormatException e) {
                    // not an integer — skip
                }
            }
            return 1;
        }
    }
}
