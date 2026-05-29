package com.soliscode.market.test.assertion;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.test.driver.InProcessMatchingDriver;
import com.soliscode.market.test.fix.FixView;

import quickfix.Message;

/// Entry point for custom AssertJ assertions used in market system and integration tests.
///
/// Usage:
/// ```
/// import static com.soliscode.market.test.assertion.MarketAssertions.*;
///
/// assertThat(execReport).isNew().hasClOrdId("ORD-001");
/// assertThatSnapshot(snapshot).hasBidLevels(1).hasAskLevels(0);
/// assertThatEvent(event).isFill().hasFillPrice(10000L);
/// ```
public final class MarketAssertions {

    private MarketAssertions() {}

    /// Creates an assertion for an ExecutionReport FIX message.
    ///
    /// @param execReport the FIX ExecutionReport message to assert on
    /// @return a new assertion instance
    public static ExecutionReportAssert assertThat(final Message execReport) {
        return new ExecutionReportAssert(execReport);
    }

    /// Creates an assertion for an ExecutionReport captured as a [FixView] —
    /// the Artio-side overload used by tests migrated off `quickfix.Message`
    /// onto `ArtioFixTestClient.awaitExecReport` (T-0131 test-harness
    /// migration). Behaviour matches the `Message`-taking overload tag-for-tag.
    ///
    /// @param execReport the FIX ExecutionReport captured as a view
    /// @return a new assertion instance
    public static FixViewExecutionReportAssert assertThat(final FixView execReport) {
        return new FixViewExecutionReportAssert(execReport);
    }

    /// Creates an assertion for a MarketDataSnapshotFullRefresh FIX message.
    ///
    /// @param snapshot the FIX MarketDataSnapshotFullRefresh message
    /// @return a new assertion instance
    public static MarketDataSnapshotAssert assertThatSnapshot(final Message snapshot) {
        return new MarketDataSnapshotAssert(snapshot);
    }

    /// Creates an assertion for a MarketDataSnapshotFullRefresh captured as a
    /// [FixView] — the Artio-side overload used by tests migrated onto
    /// `ArtioMarketDataTestClient.awaitSnapshot*` (T-0131 MD-client foundation).
    /// Behaviour matches the `Message`-taking overload tag-for-tag.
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
