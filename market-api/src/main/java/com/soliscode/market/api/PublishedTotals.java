/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0584 (ADR 058, section 4) — a gateway's copy of the **other** gateways' shares of the totals
/// that an aggregation replica publishes, as the pre-trade checks read it.
///
/// The gateway counts its own sessions in its own stores; the checks add these values to them. Each
/// key's two values are one immutable [Pair], so a check never mixes two publications' values of
/// one key.
///
/// Thread safety: implementations are read by the order-entry threads without a lock and with no
/// allocation, while one other thread applies publications.
public interface PublishedTotals {

    /// Two values of one key, taken together.
    ///
    /// @param first the first value
    /// @param second the second value
    record Pair(long first, long second) {
        /// No value.
        public static final Pair ZERO = new Pair(0L, 0L);
    }

    /// No copy: every value is 0 and the age is infinite.
    PublishedTotals NONE = new PublishedTotals() {
        @Override
        public Pair firm(final int firmId) {
            return Pair.ZERO;
        }

        @Override
        public Pair position(final int accountId, final int instrumentId) {
            return Pair.ZERO;
        }

        @Override
        public Pair dailyVolume(final int accountId, final int instrumentId) {
            return Pair.ZERO;
        }

        @Override
        public long ageNanos(final long nowNanos) {
            return Long.MAX_VALUE;
        }
    };

    /// The other gateways' open exposure and resting orders of a firm.
    ///
    /// @param firmId the firm
    /// @return (exposure, resting orders)
    Pair firm(int firmId);

    /// The other gateways' position of an account in an instrument.
    ///
    /// @param accountId the account
    /// @param instrumentId the instrument
    /// @return (quantity bought, quantity sold)
    Pair position(int accountId, int instrumentId);

    /// The other gateways' daily volume of an account in an instrument, over every shard.
    ///
    /// @param accountId the account
    /// @param instrumentId the instrument
    /// @return (quantity, notional)
    Pair dailyVolume(int accountId, int instrumentId);

    /// The copy's age (ADR 058, section 5): the larger of the time since the last accepted
    /// publication and, over the shards, the time since the earliest evidence that the shard was
    /// past the publication's place.
    ///
    /// @param nowNanos the gateway's monotonic clock (`System.nanoTime`)
    /// @return the age in nanoseconds; `Long.MAX_VALUE` with no copy, or one stale for good
    long ageNanos(long nowNanos);
}
