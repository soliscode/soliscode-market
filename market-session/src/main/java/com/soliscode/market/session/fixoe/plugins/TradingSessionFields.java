/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import uk.co.real_logic.artio.util.AsciiBuffer;

/// The `NoTradingSessions (386)` group of an order as the FIX dialects read it (T-0485, Feature 040 §6.6):
/// each field as it comes, without the group's structure, so that the platform can check its shape. For each
/// of 386, `TradingSessionID (336)` and `TradingSessionSubID (625)` it keeps how many times it came and the
/// first value as sent, and it notes whether the fields came in place: each 336 and 625 straight after the
/// 386 or after the entry's field before it, a 336 first in its entry, and no other field between (Codex's
/// design review). A value longer than its capacity is cut, never to a value the platform takes: every value
/// it takes is one character.
///
/// Thread safety: not thread-safe; owned by one decoder on the Artio library poll thread.
public final class TradingSessionFields {

    /// `NoTradingSessions (386)`.
    public static final int TAG_NO_TRADING_SESSIONS = 386;
    /// `TradingSessionID (336)`.
    public static final int TAG_TRADING_SESSION_ID = 336;
    /// `TradingSessionSubID (625)`.
    public static final int TAG_TRADING_SESSION_SUB_ID = 625;

    private static final int NUM_IN_GROUP_CAPACITY = 4;
    private static final int SESSION_CAPACITY = 16;

    private final AsciiField noTradingSessions = new AsciiField(NUM_IN_GROUP_CAPACITY);
    private final AsciiField tradingSessionId = new AsciiField(SESSION_CAPACITY);
    private final AsciiField tradingSessionSubId = new AsciiField(SESSION_CAPACITY);
    private int noTradingSessionsCount;
    private int tradingSessionIdCount;
    private int tradingSessionSubIdCount;
    private boolean inPlace;
    private int last; // the group field read just before this one, 0 when the field before was not one

    /// Forgets the last message's fields.
    public void reset() {
        noTradingSessions.reset();
        tradingSessionId.reset();
        tradingSessionSubId.reset();
        noTradingSessionsCount = 0;
        tradingSessionIdCount = 0;
        tradingSessionSubIdCount = 0;
        inPlace = true;
        last = 0;
    }

    /// Reads a field if it is one of the group's.
    ///
    /// @param tag the field's tag
    /// @param buffer the message
    /// @param offset where the value starts
    /// @param length the value's length
    /// @return whether the field is one of the group's
    public boolean read(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
        boolean placed = switch (tag) {
            case TAG_TRADING_SESSION_ID -> last == TAG_NO_TRADING_SESSIONS || last == TAG_TRADING_SESSION_ID;
            case TAG_TRADING_SESSION_SUB_ID -> last != 0;
            default -> true;
        };
        inPlace &= placed;
        last = tag == TAG_NO_TRADING_SESSIONS || tag == TAG_TRADING_SESSION_ID || tag == TAG_TRADING_SESSION_SUB_ID
                ? tag : 0;
        switch (tag) {
            case TAG_NO_TRADING_SESSIONS -> {
                if (noTradingSessionsCount++ == 0) {
                    noTradingSessions.set(buffer, offset, length);
                }
            }
            case TAG_TRADING_SESSION_ID -> {
                if (tradingSessionIdCount++ == 0) {
                    tradingSessionId.set(buffer, offset, length);
                }
            }
            case TAG_TRADING_SESSION_SUB_ID -> {
                if (tradingSessionSubIdCount++ == 0) {
                    tradingSessionSubId.set(buffer, offset, length);
                }
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    /// Notes a field that the dialect did not pass to [#read]: a malformed one, or one it refuses. It ends
    /// the group, as any other field does (Codex's MR review).
    public void onOtherField() {
        last = 0;
    }

    /// {@return whether every 336 and 625 came in place (see the class's doc); `true` when none came}
    public boolean inPlace() {
        return inPlace;
    }

    /// {@return how many times 386 came}
    public int noTradingSessionsCount() {
        return noTradingSessionsCount;
    }

    /// {@return the first 386 as sent, empty if absent}
    public CharSequence rawNoTradingSessions() {
        return noTradingSessions;
    }

    /// {@return how many times 336 came}
    public int tradingSessionIdCount() {
        return tradingSessionIdCount;
    }

    /// {@return the first 336 as sent, empty if absent}
    public CharSequence rawTradingSessionId() {
        return tradingSessionId;
    }

    /// {@return how many times 625 came}
    public int tradingSessionSubIdCount() {
        return tradingSessionSubIdCount;
    }

    /// {@return the first 625 as sent, empty if absent}
    public CharSequence rawTradingSessionSubId() {
        return tradingSessionSubId;
    }
}
