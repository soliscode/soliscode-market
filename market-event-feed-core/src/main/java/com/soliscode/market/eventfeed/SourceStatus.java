/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

/// Point-in-time status of one feed source (part of [FeedStatus]).
///
/// @param name the source name
/// @param open whether the venue queue has been opened
/// @param position the last consumed index, or `FeedSource.NO_POSITION`
/// @param lag records after `position` up to the queue tail, or
///        `FeedSource.UNKNOWN_LAG`
/// @param gap whether a checkpoint gap has been detected on this source since
///        the feed started (sticky for the process lifetime)
public record SourceStatus(String name, boolean open, long position, long lag, boolean gap) {
}
