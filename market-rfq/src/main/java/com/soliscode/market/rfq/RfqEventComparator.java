/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;

/// ADR 065 (T-0310, section 5): how a start's replay compares an event it makes with the journal's event at
/// the same place. The venue wires one that encodes both and compares the bytes (market-app, with the
/// journal's codec); [#FIELDS] compares every field an event carries, for a journal that keeps events as
/// objects.
@FunctionalInterface
public interface RfqEventComparator {

    /// Every field of [RfqEvent] compared (the best-execution record by value), but the schema version, which
    /// only a decoded event carries.
    RfqEventComparator FIELDS = RfqEventComparator::sameFields;

    /// Whether the event the replay made is the journal's.
    ///
    /// @param made the event the replay made
    /// @param journaled the journal's event at the same place
    /// @return `true` when they are the same
    boolean same(RfqEvent made, RfqEvent journaled);

    /// [#FIELDS]'s comparison.
    ///
    /// @param a one event
    /// @param b the other
    /// @return `true` when every field is equal
    static boolean sameFields(final RfqEvent a, final RfqEvent b) {
        return sameCore(a, b) && sameQuote(a, b) && sameRouting(a, b) && sameReplayFields(a, b) && sameBasis(a, b)
            && Objects.equals(copy(a.bestExecution()), copy(b.bestExecution()));
    }

    /// ADR 067 (T-0617): a fill's notional basis.
    private static boolean sameBasis(final RfqEvent a, final RfqEvent b) {
        return a.priceBasis() == b.priceBasis() && a.multiplier() == b.multiplier();
    }

    private static boolean sameCore(final RfqEvent a, final RfqEvent b) {
        return a.eventType() == b.eventType() && a.targetSessionId() == b.targetSessionId()
            && a.status() == b.status() && a.rfqId() == b.rfqId() && a.quoteId() == b.quoteId()
            && a.instrumentId() == b.instrumentId() && a.side() == b.side() && a.text().equals(b.text());
    }

    private static boolean sameQuote(final RfqEvent a, final RfqEvent b) {
        return a.price() == b.price() && a.quantity() == b.quantity() && a.offerPrice() == b.offerPrice()
            && a.bidSize() == b.bidSize() && a.offerSize() == b.offerSize() && a.expireTimeMs() == b.expireTimeMs()
            && a.quoteType() == b.quoteType() && a.counterPrice() == b.counterPrice();
    }

    private static boolean sameRouting(final RfqEvent a, final RfqEvent b) {
        return a.requestRef() == b.requestRef() && a.participantId() == b.participantId()
            && a.tradeId() == b.tradeId() && a.accountId() == b.accountId()
            && a.transactTimeMs() == b.transactTimeMs() && a.groupIndex() == b.groupIndex()
            && a.groupSize() == b.groupSize() && a.counterpartyId() == b.counterpartyId();
    }

    private static boolean sameReplayFields(final RfqEvent a, final RfqEvent b) {
        return a.checkId() == b.checkId() && a.commandSeqNo() == b.commandSeqNo() && a.venueId() == b.venueId()
            && a.clientIdKind() == b.clientIdKind() && a.firmId() == b.firmId()
            && a.counterpartySide() == b.counterpartySide() && a.counterpartyPrice() == b.counterpartyPrice()
            && a.counterpartyQuantity() == b.counterpartyQuantity()
            && a.counterpartyFirmId() == b.counterpartyFirmId()
            && a.counterpartyAccountId() == b.counterpartyAccountId();
    }

    private static @Nullable RfqBestExecution copy(final @Nullable RfqBestExecutionView view) {
        return view != null ? RfqBestExecution.copyOf(view) : null;
    }
}
