/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Real (system) time of day, for the few places that must not follow the venue clock (T-0218).
///
/// The venue acts by its [VenueClock], which a test or a driving system may start at another
/// time and run at another speed. Reading the system clock directly is therefore a build error
/// in venue code (checkstyle `NoDirectWallClock`). What legitimately needs real time says so by
/// calling this class:
///
///   - FIX `SendingTime (52)`: the peer's FIX engine checks it against its own system clock.
///   - Measuring how long something took, and rate windows counted in real seconds.
///   - Seeding identifiers that only need to differ between process starts.
///
/// Anything that decides or records *when in the trading day* something happens — schedules,
/// expiry, business dates, `TransactTime` — reads the venue clock instead.
public final class RealTime {

    private RealTime() {
    }

    /// The system clock in milliseconds since the epoch.
    ///
    /// @return real time now
    public static long millis() {
        return System.currentTimeMillis();
    }
}
