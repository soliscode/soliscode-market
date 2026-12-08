/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.market.api.RfqEvent;

/// T-0614 (ADR 066, section 9): at a gateway's start, the positions and daily volumes of the RFQ trades its journal
/// holds up to where its poller starts, which the start-up's catch-up does not read again: a gateway joining RFQ's
/// cluster (its copy begun at the log's start), or one restarting on a durable journal. Each leg counts in its
/// account's position; a leg after the journal's last end-of-day cut counts in the daily volume as well. The legs
/// after the poller's start are counted by [RfqTradeDownstream] as the catch-up reads them, so none counts twice.
///
/// Thread safety: confined to the poller's start.
public final class RfqTotalsRebuild {

    private final PositionFillHandler totals;
    private final long upTo;
    /// The legs since the last end-of-day cut, counted at [#finish].
    private final List<Leg> today = new ArrayList<>();
    private long legs;

    /// Creates the rebuild.
    ///
    /// @param totalsArg the positions and daily volumes
    /// @param upToArg the poller's start: the journal position up to which (inclusive) legs are counted here
    public RfqTotalsRebuild(final PositionFillHandler totalsArg, final long upToArg) {
        this.totals = totalsArg;
        this.upTo = upToArg;
    }

    /// One record of the journal read from its start, in order.
    ///
    /// @param event the record
    /// @param position its position
    public void onJournaled(final RfqEvent event, final long position) {
        if (position > upTo) {
            return;
        }
        int type = event.eventType();
        if (type == RfqEvent.EOD_CUT) {
            // The day's legs stay in the positions; the daily volume starts again.
            for (final Leg leg : today) {
                totals.onRfqPosition(leg.account(), leg.instrument(), leg.side(), leg.quantity());
            }
            today.clear();
        } else if (type == RfqEvent.TRADE_EXECUTED) {
            today.add(new Leg(event.accountId(), event.instrumentId(), event.side(), event.quantity(),
                    event.price()));
            legs++;
        }
    }

    /// Counts the legs since the last end-of-day cut, positions and daily volume.
    ///
    /// @return the number of legs counted in all
    public long finish() {
        for (final Leg leg : today) {
            totals.onRfqTrade(leg.account(), leg.instrument(), leg.side(), leg.quantity(), leg.price());
        }
        today.clear();
        return legs;
    }

    /// A trade's leg, as counted.
    private record Leg(int account, int instrument, int side, long quantity, long price) {
    }
}
