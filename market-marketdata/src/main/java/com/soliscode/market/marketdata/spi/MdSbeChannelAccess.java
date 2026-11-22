/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.List;

/// One channel a subscriber is entitled to receive on. Returned by
/// {@link MdSbeControlPlane#channelsFor(String)} as part of the
/// subscribe-accept reply.
///
/// `transportDetails` is plugin-private metadata the subscriber needs
/// to tune in: Aeron multicast endpoint string, TCP host:port, etc.
/// The format is plugin-specific; the control plane just plumbs
/// strings.
///
/// @param formatId       plugin id that owns this channel
/// @param schemaVersion  schema version the channel emits
/// @param channelName    plugin-local channel name
/// @param transportKind  one of {@link MdSbeTransportKind}'s values
/// @param transportDetails plugin-specific endpoint / connection info
public record MdSbeChannelAccess(
        String formatId,
        int schemaVersion,
        String channelName,
        MdSbeTransportKind transportKind,
        List<String> transportDetails) {
}
