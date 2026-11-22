/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.List;

/// Pluggable matching engine contract.
///
/// Called by `InstrumentProcessor` after `OrderManager` has validated
/// the command and updated order state. The engine operates on a single instrument's
/// order book. Each `MatchingEngine` instance is owned by exactly one
/// `InstrumentProcessor` thread -- no locking is required.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by
/// the owning `InstrumentProcessor`.
public interface MatchingEngine {

    /// Submits a command to the matching engine and returns the resulting events.
    ///
    /// The returned list is a pre-allocated, reusable internal field. It is cleared
    /// at the start of each `submit()` call and populated during the matching sweep.
    /// The caller must consume the list contents before the next `submit()` call --
    /// references into the list are invalidated on the next call.
    ///
    /// After every `submit()` call, the engine verifies the order book is not
    /// crossed (best bid < best ask). If a crossed state is detected, the engine
    /// throws `IllegalStateException` immediately -- this is a programming error.
    ///
    /// @param command the matching command (NewOrder, Cancel, CancelReplace, CancelAll)
    ///
    /// @return the list of resulting events (fills, acknowledgements, rejections);
    ///         never null; may be empty
    /// @throws IllegalStateException if the book is crossed after processing
    List<MatchingEvent> submit(MatchingCommand command);
}
