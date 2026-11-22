/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.assertion;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.test.driver.InProcessMatchingDriver;
import com.soliscode.market.test.fix.FixView;

/// Entry point for custom AssertJ assertions used in market system and integration tests.
///
/// Usage:
/// ```
/// import static com.soliscode.market.test.assertion.MarketAssertions.*;
///
/// assertThat(execReport).isNew().hasClOrdId("ORD-001");
/// assertThatSnapshot(snapshot).hasBidLevels(1).hasAskLevels(0);
/// assertThatEvent(event).isFill().hasFillPrice(PriceScale.UNIT); // 1.0 at the venue's price scale
/// ```
public final class MarketAssertions {

    private MarketAssertions() {}

    /// Creates an assertion for an ExecutionReport captured as a [FixView]
    /// (the only inbound shape after the T-0131 QFJ retirement).
    ///
    /// @param execReport the FIX ExecutionReport captured as a view
    /// @return a new assertion instance
    public static FixViewExecutionReportAssert assertThat(final FixView execReport) {
        return new FixViewExecutionReportAssert(execReport);
    }

    /// Creates an assertion for a `MarketDataSnapshotFullRefresh` captured
    /// as a [FixView].
    ///
    /// @param snapshot the snapshot captured as a [FixView]
    /// @return a new assertion instance
    public static FixViewMarketDataSnapshotAssert assertThatSnapshot(final FixView snapshot) {
        return new FixViewMarketDataSnapshotAssert(snapshot);
    }

    /// Creates an assertion for a MarketDataIncrementalRefresh (35=X) captured
    /// as a [FixView] — exposes `hasAddBidAt` / `hasAddAskAt` / `hasEntry`
    /// shortcuts that walk the `NoMDEntries` group's per-entry
    /// `MDUpdateAction`/`MDEntryType`/`MDEntryPx`/`MDEntrySize` fields without
    /// requiring the test to instantiate QFJ `MarketDataIncrementalRefresh
    /// .NoMDEntries` group objects (T-0131 incremental MD migration).
    ///
    /// @param refresh the incremental refresh captured as a [FixView]
    /// @return a new assertion instance
    public static FixViewMarketDataIncrementalAssert assertThatIncremental(final FixView refresh) {
        return new FixViewMarketDataIncrementalAssert(refresh);
    }

    /// Creates an assertion for a MatchingEvent domain object.
    ///
    /// @param event the matching event to assert on
    /// @return a new assertion instance
    public static MatchingEventAssert assertThatEvent(final MatchingEvent event) {
        return new MatchingEventAssert(event);
    }

    /// Creates an assertion for order book state via the matching driver.
    ///
    /// @param driver the in-process matching driver
    /// @param instrumentId the instrument identifier
    /// @return a new assertion instance
    public static OrderBookStateAssert assertThatBook(final InProcessMatchingDriver driver,
                                                       final int instrumentId) {
        return new OrderBookStateAssert(driver, instrumentId);
    }
}
