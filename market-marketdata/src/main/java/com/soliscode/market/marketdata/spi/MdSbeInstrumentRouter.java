/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

/// Routes a matching-layer instrument id to the {@link MdSbeChannelBinding}
/// that an {@link MdSbeFormatPlugin} uses for that instrument.
///
/// F-037's in-tree default plugin returns the same channel for every
/// instrument id (one channel carries all instruments — Nasdaq ITCH /
/// LSE MITCH pattern). Sharded plugins (Phase 3, T-0100) return
/// distinct channels per instrument range.
///
/// The router is consulted by the plugin itself in its `on*` callbacks;
/// the MD subsystem does not interpret router results.
public interface MdSbeInstrumentRouter {

    /// Returns the channel name (matching {@link MdSbeChannelBinding#channelName()}
    /// on one of the plugin's channels) that carries the given instrument.
    /// `null` means "do not emit for this instrument on this plugin".
    ///
    /// @param instrumentId the matching-layer instrument id
    /// @return channel name, or null if the plugin does not emit for this instrument
    String channelFor(int instrumentId);
}
