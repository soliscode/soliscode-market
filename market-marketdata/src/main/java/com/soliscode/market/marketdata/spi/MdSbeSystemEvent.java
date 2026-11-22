/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

/// Venue-wide event delivered to {@link MdSbeFormatPlugin#onSystemEvent}.
///
/// Carries event-code semantics (session start / end, market-state
/// transition). Maps to SBE wire `SystemEventCode` enum.
///
/// @param eventCode see SBE schema `SystemEventCode` enum: 1=SESSION_START,
///                  2=SESSION_END, 3=MARKET_OPEN, 4=MARKET_CLOSE,
///                  5=MARKET_STATE_CHANGE
/// @param eventTimeNanos venue-side timestamp of the event
public record MdSbeSystemEvent(int eventCode, long eventTimeNanos) {

    /// Convention-stable event codes. Match the SBE wire enum.
    public static final int CODE_SESSION_START = 1;
    public static final int CODE_SESSION_END = 2;
    public static final int CODE_MARKET_OPEN = 3;
    public static final int CODE_MARKET_CLOSE = 4;
    public static final int CODE_MARKET_STATE_CHANGE = 5;
}
