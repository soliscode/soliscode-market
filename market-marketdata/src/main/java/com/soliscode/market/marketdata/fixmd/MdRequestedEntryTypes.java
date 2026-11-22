/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

/// T-0216 — the `MDEntryType (269)` values a `MarketDataRequest (35=V)` listed, as a bit set,
/// and what a subscription receives for them.
///
/// The venue publishes three entry types: Bid (`0`), Offer (`1`) and Trade (`2`). The book is
/// published whole: a request that lists Bid or Offer receives both sides.
public final class MdRequestedEntryTypes {

    /// The request listed Bid (`269=0`).
    public static final int BID = 1;
    /// The request listed Offer (`269=1`).
    public static final int OFFER = 2;
    /// The request listed Trade (`269=2`).
    public static final int TRADE = 4;
    /// The request listed an entry type the venue does not publish.
    public static final int UNSUPPORTED = 8;
    /// The usual book request: Bid and Offer.
    public static final int BOOK = BID | OFFER;

    private MdRequestedEntryTypes() {
    }

    /// The bit for one `MDEntryType` value.
    ///
    /// @param mdEntryType the `269` value as a character
    /// @return [#BID], [#OFFER], [#TRADE] or [#UNSUPPORTED]
    public static int bitFor(final byte mdEntryType) {
        return switch (mdEntryType) {
            case (byte) '0' -> BID;
            case (byte) '1' -> OFFER;
            case (byte) '2' -> TRADE;
            default -> UNSUPPORTED;
        };
    }

    /// Whether a request with these entry types can be served under the given policy. Under
    /// [MarketDataProfile.EntryTypePolicy#HONOUR_REQUEST] it must list at least one published
    /// type and none that is not published; under `IGNORE_REQUEST` the list is not read.
    ///
    /// @param policy  the venue's entry-type policy
    /// @param entryTypes the requested bit set
    /// @return `true` if the request is acceptable
    public static boolean acceptable(final MarketDataProfile.EntryTypePolicy policy, final int entryTypes) {
        if (policy == MarketDataProfile.EntryTypePolicy.IGNORE_REQUEST) {
            return true;
        }
        return (entryTypes & UNSUPPORTED) == 0 && (entryTypes & (BOOK | TRADE)) != 0;
    }

    /// The [SubscriberSnapshot] `CONTENT_*` bits for a subscription.
    ///
    /// - `IGNORE_REQUEST`: the book and every trade print, whatever was listed.
    /// - `HONOUR_REQUEST`: the book if Bid or Offer was listed. If Trade was listed, the last
    ///   trade as an entry of every snapshot, and, for an incremental subscriber, each trade as
    ///   a trade-print `35=X` (a full-refresh subscriber never receives a `35=X`).
    ///
    /// @param policy      the venue's entry-type policy
    /// @param incremental whether the subscriber is served incrementals
    /// @param entryTypes  the requested bit set (must be [#acceptable])
    /// @return the content bits
    public static int contentFor(final MarketDataProfile.EntryTypePolicy policy,
                                 final boolean incremental, final int entryTypes) {
        if (policy == MarketDataProfile.EntryTypePolicy.IGNORE_REQUEST) {
            return SubscriberSnapshot.CONTENT_LEGACY;
        }
        int content = 0;
        if ((entryTypes & BOOK) != 0) {
            content |= SubscriberSnapshot.CONTENT_BOOK;
        }
        if ((entryTypes & TRADE) != 0) {
            content |= SubscriberSnapshot.CONTENT_TRADE_IN_SNAPSHOT;
            if (incremental) {
                content |= SubscriberSnapshot.CONTENT_TRADE_PRINTS;
            }
        }
        return content;
    }
}
