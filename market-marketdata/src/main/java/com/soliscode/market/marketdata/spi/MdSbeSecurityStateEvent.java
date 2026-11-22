/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

/// Per-instrument trading-state transition delivered to
/// {@link MdSbeFormatPlugin#onSecurityState}.
///
/// Sources include: admin commands (HALT, SUSPEND, RESUME), auction
/// phase transitions, and trading-state machine events. The M4
/// dispatcher hookup translates internal events into this value type.
///
/// @param instrumentId the affected instrument
/// @param state the new state
/// @param reasonCode operator-supplied or system-derived reason; 0 if
///                   no reason is available
/// @param eventTimeNanos venue-side timestamp of the transition
public record MdSbeSecurityStateEvent(
        int instrumentId,
        MdSbeSecurityState state,
        int reasonCode,
        long eventTimeNanos) {
}
