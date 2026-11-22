/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.util.concurrent.atomic.AtomicInteger;

/// T-0139 — hands out **unique, never-reused** FIX member (CompID) slots to
/// system tests so that no two sessions ever share a CompID, which is the root
/// cause of the `DUPLICATE_SESSION` flakiness under parallel / `reuseForks`
/// execution.
///
/// **Monotonic, not recycled.** An earlier design leased a small pool and
/// recycled slots with a cooldown. Validation showed recycling still produced
/// residual `DUPLICATE_SESSION`: when a CompID is re-handed-out, its prior
/// engine/Aeron session can still linger across the shared-MediaDriver context
/// reboots (longer than any practical cooldown). Because the venue learns about
/// members at *runtime* (see the harness registrars — no bounded static
/// registration set), there is no need to recycle at all. Handing out a fresh
/// CompID every time makes a same-CompID collision **structurally impossible**.
///
/// **Per-fork partition.** Like {@link SharedPortAllocator} (T-0063), each
/// surefire fork owns a disjoint slot sub-range keyed off `surefire.forkNumber`,
/// so two concurrent fork JVMs never produce the same slot. Fork F (1-based)
/// hands out slots starting at `(F-1)*FORK_STRIDE + 1`. The stride is far larger
/// than the per-fork leases of any realistic run (~hundreds), so forks never
/// overlap and a single fork never wraps.
///
/// **Lifetime.** Static per-JVM (per-fork) state. {@link #release} is a no-op
/// kept for call-site symmetry (clients are still stopped cleanly on teardown);
/// nothing is ever reused, so there is nothing to reclaim.
public final class MemberIdLeasePool {

    /// FIX session roles that draw from independent slot streams (a test usually
    /// holds one order-entry and one market-data session concurrently).
    public enum Role {
        /// Order-entry (order-routing) FIX session.
        ORDER_ENTRY,
        /// Market-data subscription FIX session.
        MARKET_DATA,
        /// Drop-copy FIX session.
        DROP_COPY
    }

    /// Slot stride per fork. Each fork's slots are
    /// `[(fork-1)*FORK_STRIDE + 1 .. fork*FORK_STRIDE]`. One million is vastly
    /// more than any run leases per fork, so a fork never wraps into another's
    /// range. Roles are kept disjoint by offsetting each role's base within the
    /// fork range (see {@link #roleBase}).
    private static final int FORK_STRIDE = 1_000_000;
    private static final int ROLE_STRIDE = 100_000;

    private static final int FORK_NUMBER = ForkNumber.read();

    private static final MemberIdLeasePool ORDER_ENTRY_POOL = new MemberIdLeasePool(Role.ORDER_ENTRY);
    private static final MemberIdLeasePool MARKET_DATA_POOL = new MemberIdLeasePool(Role.MARKET_DATA);
    private static final MemberIdLeasePool DROP_COPY_POOL = new MemberIdLeasePool(Role.DROP_COPY);

    private final Role role;
    private final AtomicInteger next;

    private MemberIdLeasePool(final Role roleArg) {
        this(roleArg, roleBase(FORK_NUMBER, roleArg));
    }

    /// Package-private constructor for deterministic unit testing (explicit base).
    MemberIdLeasePool(final Role roleArg, final int baseArg) {
        this.role = roleArg;
        this.next = new AtomicInteger(baseArg);
    }

    // The role's ordinal is its slot within a fork's range: the three roles' ranges, in declaration
    // order, never stored or sent.
    @SuppressWarnings("EnumOrdinal")
    private static int roleBase(final int forkNumber, final Role role) {
        return (forkNumber - 1) * FORK_STRIDE + role.ordinal() * ROLE_STRIDE + 1;
    }

    /// Returns the shared per-fork pool for {@code role}.
    ///
    /// @param role the FIX session role to obtain a pool for
    /// @return the shared per-fork lease pool for that role
    public static MemberIdLeasePool forRole(final Role role) {
        return switch (role) {
            case ORDER_ENTRY -> ORDER_ENTRY_POOL;
            case MARKET_DATA -> MARKET_DATA_POOL;
            case DROP_COPY -> DROP_COPY_POOL;
        };
    }

    /// Hands out a fresh, never-before-used slot for this fork + role.
    ///
    /// @return a {@link Lease}; call {@link Lease#compId(String)} to form the
    ///         topology-specific CompID
    public Lease acquire() {
        return new Lease(role, next.getAndIncrement());
    }

    /// No-op (nothing is recycled). Kept for call-site symmetry with the test
    /// harness's lease/return pattern.
    ///
    /// @param lease the lease being released (ignored — slots are never reused)
    @SuppressWarnings("PMD.UnusedFormalParameter")
    public void release(final Lease lease) {
        // intentionally empty — monotonic allocation never reuses a slot
    }

    /// A handed-out member slot. {@link #slot()} is globally unique across forks
    /// and never reused; {@link #compId(String)} forms the registered CompID.
    ///
    /// @param role the member role this lease was allocated for
    /// @param slot the globally unique, never-reused slot number
    public record Lease(Role role, int slot) {

        /// The topology-specific CompID for this lease, e.g.
        /// {@code compId("CPOOLOE")} → {@code "CPOOLOE-7"}.
        ///
        /// @param prefix the topology-specific CompID prefix
        /// @return the registered CompID `prefix + "-" + slot`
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
            for (final String key : new String[]{"surefire.forkNumber", "forkNumber"}) {
                String prop = System.getProperty(key);
                if (prop == null || prop.isBlank()) {
                    continue;
                }
                try {
                    int n = Integer.parseInt(prop.trim());
                    if (n >= 1) {
                        return n;
                    }
                } catch (final NumberFormatException e) {
                    // not an integer — skip
                }
            }
            return 1;
        }
    }
}
