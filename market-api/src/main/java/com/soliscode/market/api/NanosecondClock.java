/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Abstraction for nanosecond-precision timestamps. Feature 028 audit timestamps.
///
/// The default implementation delegates to `System.nanoTime()`.
/// A `ControllableNanosecondClock` implementation is provided in test support
/// for deterministic timestamp injection.
public interface NanosecondClock {

    /// Default implementation delegating to `System.nanoTime()`.
    NanosecondClock SYSTEM = System::nanoTime;

    /// Returns the current time in nanoseconds.
    ///
    /// The epoch and monotonicity guarantees match those of the underlying
    /// implementation (typically `System.nanoTime()` which is monotonic
    /// but not epoch-based).
    ///
    /// @return current time in nanoseconds
    long nanoTime();
}
