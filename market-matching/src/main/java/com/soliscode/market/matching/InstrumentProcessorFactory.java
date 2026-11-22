/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

/// Builds the `InstrumentProcessor` for one instrument (T-0202). Wired in `market-app`, where the
/// shared matching dependencies live.
@FunctionalInterface
public interface InstrumentProcessorFactory {

    /// Creates the processor for `instrumentId`.
    ///
    /// @param instrumentId the instrument (≥ 0)
    /// @return a new processor, or `null` if the instrument is not tradable on this venue
    @Nullable InstrumentProcessor create(int instrumentId);
}
