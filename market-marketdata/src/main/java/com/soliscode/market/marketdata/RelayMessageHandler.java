/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

/// Callback invoked by `RelayChannel.poll()` when a relay snapshot is available.
@FunctionalInterface
public interface RelayMessageHandler {

    /// Handles a relayed snapshot message.
    ///
    /// @param instrumentId the instrument identity
    /// @param body the encoded snapshot bytes
    /// @param offset start offset within body
    /// @param length number of valid bytes
    void onMessage(int instrumentId, byte[] body, int offset, int length);
}
