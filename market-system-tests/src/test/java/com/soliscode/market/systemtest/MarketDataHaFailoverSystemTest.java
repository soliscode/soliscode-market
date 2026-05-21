package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.test.Poller;
import com.soliscode.market.test.TopologyBHaSystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

/// System tests for market-data-layer HA failover (Feature 013).
///
/// Exercises the full Feature 013 HA protocol in a three-context in-JVM setup:
/// 1. Matching primary (`topology-b-ha-primary`) — matching + order-entry
/// 2. Relay / active primary market-data (`topology-b-ha-relay`) — serves FIX
/// 3. Standby market-data (`topology-b-marketdata-standby`) — tails relay
///    channel, defers FIX start until lease acquisition
///
/// Tests:
/// - Phase A: standby tails BookChanged stream and maintains up-to-date DepthCache
/// - Phase B: planned handoff (primary sends Logout, standby promotes and serves)
/// - Phase C: unplanned failover (primary crashes, standby TTL-promotes)
@Tag("system")
class MarketDataHaFailoverSystemTest extends TopologyBHaSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
        // Ensure relay holds its lease at start of each test
        MarketDataLeaseHolder relayLeaseHolder = relayMarketDataLeaseHolder();
        LeaseManager relayLeaseManager = relayMarketDataLeaseManager();
        if (!relayLeaseHolder.isHeld()) {
            relayLeaseManager.tryAcquire();
        }
        // Ensure standby does NOT hold its lease at start of each test.
        // Tests that promote the standby (plannedHandoff, unplannedFailover)
        // leave the standby lease held; release it so subsequent tests that
        // assert isHeld()==false see a clean state.
        MarketDataLeaseHolder standbyLeaseHolder = standbyMarketDataLeaseHolder();
        if (standbyLeaseHolder.isHeld()) {
            standbyLeaseHolder.release();
        }
    }

    // =========================================================================
    // Phase A: Standby tails BookChanged stream and builds DepthCache
    // =========================================================================

    /// AC-MDA-03 / AC-MDA-17: Standby continuously tails the relay channel
    /// (the BookChanged stream) and maintains an up-to-date DepthCacheStore
    /// without publishing snapshots (lease not held).
    ///
    /// Steps:
    /// 1. Place a resting order on AAPL via `orderEntryClient` against the
    ///    primary matching engine.
    /// 2. Await the exec report confirming the order is resting.
    /// 3. Allow the relay channel to propagate (relay publishes SNAPSHOT frame;
    ///    standby applies frame to its DepthCacheStore).
    /// 4. Assert the standby's DepthCacheStore reflects the book change
    ///    (at least 1 bid level for AAPL).
    /// 5. Assert `standbyMarketDataLeaseHolder().isHeld()` is false — the
    ///    standby has not promoted itself.
    @Test
    void standbyTailsBookChangedEventsAndBuildsDepthCache() {
        // 1 & 2. Place a resting bid on AAPL
        String clOrdId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("50")
                .build());
        orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // 3. Confirm the relay (active primary) sees the snapshot
        marketDataClient.subscribe("AAPL");
        marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        // 4. Assert standby DepthCache is in sync — standby may lag slightly
        //    behind; retry for up to TIMEOUT.
        DepthCacheStore standbyStore = standbyDepthCacheStore();
        Poller.awaitConditionCoarse(
                () -> {
                    DepthCacheEntry e = standbyStore.get(1);
                    return e != null && e.bidCount() >= 1;
                },
                TIMEOUT.toMillis());
        DepthCacheEntry aaplEntry = standbyStore.get(1); // instrument id 1 = AAPL
        Assertions.assertThat(aaplEntry)
                .as("standby DepthCacheStore must have an entry for AAPL (id=1)")
                .isNotNull();
        Assertions.assertThat(aaplEntry.bidCount())
                .as("standby DepthCache must reflect at least 1 bid level after relay sync")
                .isGreaterThanOrEqualTo(1);

        // 5. Standby must not hold the lease
        Assertions.assertThat(standbyMarketDataLeaseHolder().isHeld())
                .as("standby must not hold the lease — it is a passive observer")
                .isFalse();
    }

    // =========================================================================
    // Phase B: Planned Handoff
    // =========================================================================

    /// AC-MDA-04 / AC-MDA-08 through AC-MDA-11: Planned handoff protocol.
    ///
    /// Steps:
    /// 1. Subscribe `marketDataClient` to AAPL on the relay (primary, port MD_RELAY).
    /// 2. Place a resting order on AAPL; await exec report.
    /// 3. Await snapshot on the relay — verify 1 bid level.
    /// 4. Trigger handoff: release the relay's lease.
    /// 5. Assert relay lease is no longer held within 2s.
    /// 6. Promote standby: call `standbyMarketDataLeaseManager().tryAcquire()`.
    /// 7. Assert standby lease is held within 2s.
    /// 8. Allow the standby FIX acceptor to start (triggered by `StandbyPromotionWatcher`).
    /// 9. Connect a NEW `marketDataClient` to the standby port; subscribe to AAPL.
    /// 10. Await snapshot — assert same 1 bid level (DepthCache already current).
    @Test
    void plannedHandoff_subscriberReceivesAccurateSnapshotFromStandby() {
        // 1. Subscribe to AAPL on primary relay
        marketDataClient.subscribe("AAPL");

        // 2. Place a resting bid on AAPL
        String clOrdId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("50")
                .build());
        orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // 3. Await snapshot on relay — verify 1 bid level
        marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        // Wait for standby to sync the same book state before handoff
        DepthCacheStore standbyStore = standbyDepthCacheStore();
        Poller.awaitConditionCoarse(
                () -> {
                    DepthCacheEntry entry = standbyStore.get(1);
                    return entry != null && entry.bidCount() >= 1;
                },
                TIMEOUT.toMillis());

        // 4. Trigger planned handoff: release the relay's lease
        relayMarketDataLeaseHolder().release();

        // 5. Assert relay lease is no longer held within 2s
        Poller.awaitCondition(() -> !relayMarketDataLeaseHolder().isHeld(), 2000L);
        Assertions.assertThat(relayMarketDataLeaseHolder().isHeld())
                .as("primary relay lease must be released within 2s")
                .isFalse();

        // 6. Promote the standby by acquiring the lease
        long token = standbyMarketDataLeaseManager().tryAcquire();
        Assertions.assertThat(token)
                .as("standby must acquire lease (token >= 0)")
                .isGreaterThanOrEqualTo(0L);

        // 7. Assert standby lease is held within 2s
        Poller.awaitCondition(() -> standbyMarketDataLeaseHolder().isHeld(), 2000L);
        Assertions.assertThat(standbyMarketDataLeaseHolder().isHeld())
                .as("standby must hold the lease within 2s of tryAcquire")
                .isTrue();

        // 8. Notify the watcher that the lease has been acquired so it starts the acceptor.
        //    (In tests, the poll interval is set to 1 hour to prevent auto-polling; the
        //    watcher's onAcquired callback is driven manually via notifyAcquired().)
        standbyPromotionWatcher().notifyAcquired();
        // Give the acceptor a moment to bind and start accepting connections.
        Poller.parkMs(200L);

        // 9. Connect new client to standby port; subscribe to AAPL
        var standbyClient = buildStandbyMarketDataClient("HAMDCLIENT3");
        try {
            standbyClient.subscribe("AAPL");

            // 10. Await snapshot from standby — assert 1 bid level (same book state)
            standbyClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        } finally {
            standbyClient.stop();
        }
    }

    // =========================================================================
    // Phase C: Unplanned Failover
    // =========================================================================

    /// AC-MDA-13 through AC-MDA-15: Unplanned failover — primary "crashes"
    /// (lease released without FIX Logout) and standby promotes via
    /// `StandbyPromotionWatcher`.
    ///
    /// Steps:
    /// 1. Subscribe `marketDataClient` to AAPL on the relay (primary).
    /// 2. Place a resting order; await exec report and snapshot — verify 1 bid level.
    /// 3. Simulate crash: call `relayMarketDataLeaseHolder().release()` WITHOUT
    ///    sending FIX Logout (simulates abrupt primary failure).
    /// 4. Assert relay lease is released.
    /// 5. Manually trigger the standby's watcher: call `standbyMarketDataLeaseManager().tryAcquire()`
    ///    to simulate what `StandbyPromotionWatcher` does after detecting expiry.
    /// 6. Assert `standbyLeaseHolder.isHeld()` becomes true within 2s.
    /// 7. Allow standby acceptor to start; connect to standby and subscribe.
    /// 8. Await snapshot — assert same 1 bid level.
    @Test
    void unplannedFailover_standbyPromotesAndServesAccurateSnapshot() {
        // 1. Subscribe on primary relay
        marketDataClient.subscribe("AAPL");

        // 2. Place a resting bid; await exec report + snapshot
        String clOrdId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("50")
                .build());
        orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        // Wait for standby to sync the same book state
        DepthCacheStore standbyStore = standbyDepthCacheStore();
        Poller.awaitConditionCoarse(
                () -> {
                    DepthCacheEntry entry = standbyStore.get(1);
                    return entry != null && entry.bidCount() >= 1;
                },
                TIMEOUT.toMillis());

        // 3. Simulate crash: release lease without FIX Logout
        relayMarketDataLeaseHolder().release();

        // 4. Assert relay lease is released
        Assertions.assertThat(relayMarketDataLeaseHolder().isHeld())
                .as("relay lease must be released (simulated crash)")
                .isFalse();

        // 5. The StandbyPromotionWatcher will poll and acquire the lease.
        //    To avoid waiting the full poll interval in the test, we directly
        //    trigger acquisition — this mirrors what the watcher does.
        long token = standbyMarketDataLeaseManager().tryAcquire();
        Assertions.assertThat(token)
                .as("standby must acquire lease after primary crash (token >= 0)")
                .isGreaterThanOrEqualTo(0L);

        // 6. Assert standby lease is held within 2s
        Poller.awaitCondition(() -> standbyMarketDataLeaseHolder().isHeld(), 2000L);
        Assertions.assertThat(standbyMarketDataLeaseHolder().isHeld())
                .as("standby must hold the lease within 2s")
                .isTrue();

        // 7. Notify the watcher to fire the onAcquired callback and start the FIX acceptor.
        //    (In tests, the poll interval is 1 hour; notifyAcquired() drives this manually.)
        standbyPromotionWatcher().notifyAcquired();
        // Give the acceptor a moment to bind.
        Poller.parkMs(200L);

        // 8. Connect new client to standby; subscribe to AAPL; verify snapshot
        var standbyClient = buildStandbyMarketDataClient("HAMDCLIENT4");
        try {
            standbyClient.subscribe("AAPL");
            standbyClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        } finally {
            standbyClient.stop();
        }
    }

    // =========================================================================
    // Existing lease-gate tests (moved from TopologyBSystemTest context)
    // =========================================================================

    /// Verifies that the relay (primary) lease-release/re-acquire cycle is
    /// functional and that the market-data snapshot stream continues after
    /// the cycle.
    ///
    /// Steps:
    /// 1. Subscribe to AAPL and verify an initial snapshot arrives (relay holds lease).
    /// 2. Release the relay lease.
    /// 3. Re-acquire the relay lease.
    /// 4. Place a book-changing order; subscribe again and verify a new snapshot.
    @Test
    void marketDataPrimaryFailover_continuesSnapshotStream() {
        MarketDataLeaseHolder relayLeaseHolder = relayMarketDataLeaseHolder();
        LeaseManager relayLeaseManager = relayMarketDataLeaseManager();

        // 1. Subscribe and receive initial snapshot (relay holds lease)
        marketDataClient.subscribe("AAPL");
        marketDataClient.awaitSnapshot("AAPL", TIMEOUT);

        // 2. Release the relay lease (simulate primary loss)
        relayLeaseHolder.release();
        Assertions.assertThat(relayLeaseHolder.isHeld())
                .as("relay lease must be released")
                .isFalse();

        // 3. Re-acquire the relay lease (simulate promotion back)
        long newToken = relayLeaseManager.tryAcquire();
        Assertions.assertThat(relayLeaseHolder.isHeld())
                .as("relay lease must be held after re-acquire")
                .isTrue();
        Assertions.assertThat(newToken)
                .as("fencing token must be non-negative")
                .isGreaterThanOrEqualTo(0L);

        // 4. Verify the snapshot stream continues after promotion
        marketDataClient.clearCaptured();
        String clOrdId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("50")
                .build());
        orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
    }

    /// Verifies that the lease gate suppresses snapshot delivery while the
    /// relay lease is not held, and resumes once re-acquired.
    @Test
    void snapshotsAreSuppressedWhenLeaseNotHeld() {
        MarketDataLeaseHolder relayLeaseHolder = relayMarketDataLeaseHolder();
        LeaseManager relayLeaseManager = relayMarketDataLeaseManager();

        // 1. Release the relay lease
        relayLeaseHolder.release();
        Assertions.assertThat(relayLeaseHolder.isHeld())
                .as("relay lease must be released")
                .isFalse();

        // 2 & 3. Subscribe and confirm no snapshot arrives (gate is closed)
        marketDataClient.clearCaptured();
        marketDataClient.subscribe("AAPL");
        marketDataClient.assertNoSnapshotWithin("AAPL", Duration.ofMillis(300));

        // 4. Promote back to primary
        relayLeaseManager.tryAcquire();
        Assertions.assertThat(relayLeaseHolder.isHeld())
                .as("relay lease must be held after re-acquire")
                .isTrue();

        // 5. Trigger a BookChanged event
        String clOrdId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("50")
                .build());
        orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // 6. Snapshot must now flow
        marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
