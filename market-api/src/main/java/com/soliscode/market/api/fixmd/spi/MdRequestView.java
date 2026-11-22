/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi;

import org.jspecify.annotations.Nullable;

/// JDK-only typed read view over an inbound `MarketDataRequest (35=V)` message.
///
/// Handed to [MdFixFormatPlugin#parseDialectMdReqExtensions]. The view is read-only by
/// contract and may be a flyweight; plugins MUST NOT retain a reference past the SPI
/// call return. The platform's QFJ-backed adapter ([com.soliscode.market.api.fixmd.spi]
/// is the public surface; the adapter lives in `market-session`) wraps a parsed
/// QuickFIX/J message.
///
/// Group-iteration helpers (e.g. walking `NoMDEntryTypes (267)` or
/// `NoRelatedSym (146)` entries) are reserved for a future SPI schema version.
public interface MdRequestView {

    /// Returns the `MDReqID (262)` value as a non-null `CharSequence`.
    ///
    /// @return the request identifier
    CharSequence mdReqId();

    /// Returns the `SubscriptionRequestType (263)` value.
    ///
    /// @return `'0'` (Snapshot), `'1'` (Subscribe), or `'2'` (Unsubscribe)
    char subscriptionRequestType();

    /// Returns the `MarketDepth (264)` value, or `0` for full book.
    ///
    /// @return the requested book depth
    int marketDepth();

    /// Returns the `MDUpdateType (265)` value, or `-1` if absent.
    ///
    /// @return `0` (FullRefresh), `1` (IncrementalRefresh), or `-1` if not set
    int mdUpdateType();

    /// Returns `true` if the given FIX tag is set on this message.
    ///
    /// @param tag the FIX tag number
    /// @return `true` if the tag is present
    boolean hasField(int tag);

    /// Returns the value of the given tag as a `CharSequence`, or `null` if absent.
    /// Plugins may pass any tag number, including dialect-extended tags.
    ///
    /// @param tag the FIX tag number
    /// @return the tag value, or `null` if not set
    @Nullable CharSequence getString(int tag);

    /// Returns the value of the given tag parsed as an `int`, or `Integer.MIN_VALUE`
    /// if absent or unparseable.
    ///
    /// @param tag the FIX tag number
    /// @return the tag value, or `Integer.MIN_VALUE` if not set / unparseable
    int getInt(int tag);

    /// Returns the value of the given tag as a single `char`, or `(char) 0` if absent.
    ///
    /// @param tag the FIX tag number
    /// @return the tag value, or `(char) 0` if not set
    char getChar(int tag);
}
