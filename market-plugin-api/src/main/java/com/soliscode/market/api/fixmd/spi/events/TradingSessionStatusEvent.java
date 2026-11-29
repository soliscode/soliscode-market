/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi.events;

/// Read-only view handed to
/// [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin#encodeTradingSessionStatusBody]
/// for each venue-wide trading-session-status change.
///
/// System events are not instrument-scoped; the plugin emits one body that the platform
/// fans out to every active subscription.
public interface TradingSessionStatusEvent {

    /// Returns the event-emit time in nanoseconds since the Unix epoch.
    ///
    /// @return the sending-time timestamp
    long sendingTimeNanos();

    /// Returns the FIX `TradSesStatus (340)` value.
    ///
    /// @return the trading-session-status character
    char tradSesStatus();

    /// Returns the FIX `TradingSessionID (336)` the status applies to. The venue runs one
    /// trading session, identified as `"1"` (T-0215: the field is required on `35=h`).
    ///
    /// @return the trading session identifier; never empty
    default CharSequence tradingSessionId() {
        return "1";
    }

    /// Returns the plugin-local subscription state packed as a `long` (for
    /// allocation-free hand-off), or `0` if no state is bound.
    ///
    /// @return the per-subscription plugin state
    long pluginLocalState();
}
