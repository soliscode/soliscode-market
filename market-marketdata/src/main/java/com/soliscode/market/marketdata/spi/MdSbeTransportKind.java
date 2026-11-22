/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

/// Transport binding kind for an {@link MdSbeChannelBinding}. The MD subsystem
/// dispatches plugin callbacks identically regardless of transport — only
/// the plugin's publish path is transport-aware.
///
/// F-037 Phase 1 ships {@link #AERON_MULTICAST}; Phase 3 adds
/// {@link #TCP} for the fallback plugin. {@link #IPC} and {@link #FILE}
/// are reserved for third-party plugins.
public enum MdSbeTransportKind {
    /// Aeron UDP multicast (default plugin's live + snapshot channels).
    AERON_MULTICAST,
    /// Aeron IPC (in-process / inter-process on the same host).
    AERON_IPC,
    /// TCP-per-subscriber framed bytes (F-037 Phase 3 fallback plugin).
    TCP,
    /// Direct IPC (Unix domain socket, shared memory).
    IPC,
    /// Write to a file (test/audit captures).
    FILE
}
