/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Typed EOD cut event surfaced by EodEventSource. Feature 029.
///
/// @param seqNo sequence number of this EOD cut event
/// @param businessDateYYYYMMDD business date as a long in `YYYYMMDD` format
/// @param cutTimestampNanos wall-clock timestamp of the cut in nanoseconds since epoch
public record EodCutEvent(
        long seqNo,
        long businessDateYYYYMMDD,
        long cutTimestampNanos
) {}
