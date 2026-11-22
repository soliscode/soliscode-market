/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import com.soliscode.market.app.config.EodResetScheduler;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatIncremental;
import static org.assertj.core.api.Assertions.assertThat;

/// Feature 026 Phase F end-to-end system test for the real two-process
/// Topology C split.
///
/// Spins up an embedded Aeron `MediaDriver` and two Spring Boot application
/// contexts in one JVM:
///
/// - **Primary** (`MarketApplication` / `topology-c-primary`): matching +
///   session + order-entry FIX acceptor + `BookChangeConsumer` publishing
///   `SNAPSHOT` / `EMPTY_SNAPSHOT` / `DELTA` frames to an `AeronRelayChannel`
///   (Aeron IPC). No market-data acceptor.
///
/// - **Relay** (`MarketDataRelayApplication` / `topology-c-relay`):
///   subscribes to the same Aeron IPC channel, routes inbound frames through
///   `RelayFrameDispatcher.onFrame`, serves the market-data FIX acceptor.
///
/// AC-IMD-23 (end-to-end): a `BookDelta` emitted by the primary's matching
/// engine flows through the primary's `BookChangeConsumer`, is published as a
/// `DELTA (0x05)` frame on the Aeron IPC channel, is polled and decoded by
/// the relay's `RelayFramePollLoop`, and is fanned out to the incremental
/// subscriber connected to the relay's FIX market-data acceptor.
///
/// AC-IMD-24 (end-to-end): a halt / EOD-cancel event produces an
/// `EMPTY_SNAPSHOT (0x06)` frame through the Aeron relay channel and the
/// relay dispatches it to all FIX subscribers as a full-depth-clear `35=W`.
///
/// T-0131 — transport migrated to Artio. OE traffic uses
/// `artioOrderEntryClient`; MD traffic uses `artioMarketDataClient`.
/// Incremental refresh group assertions go through
/// `MarketAssertions.assertThatIncremental(FixView).hasAddBidAt(...)`,
/// which traverses the repeating MDEntries group on the captured wire form.
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MarketDataRelayTopologyCSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    @Order(1)
    @DisplayName("incremental subscribe receives initial snapshot then delta across aeron relay split")
    void incrementalSubscribeReceivesInitialSnapshotThenDeltaAcrossAeronRelaySplit()
            throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");

        FixView snap = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(snap.msgType()).isEqualTo("W");
        assertThat(snap.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        long baselineSeq = snap.isSetField(FixTags.RPT_SEQ)
                ? snap.getInt(FixTags.RPT_SEQ) : 0L;

        String orderId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("96").build(), orderId);
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        FixView inc = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.msgType()).isEqualTo("X");
        assertThat(inc.getInt(FixTags.RPT_SEQ)).isGreaterThan((int) baselineSeq);

        // AC-IMD-23: the relay routed a DELTA frame back to the FIX subscriber.
        // The repeating MDEntries group must carry exactly one added bid at
        // 96.00 × 75 (the just-placed order).
        assertThatIncremental(inc).hasAddBidAt(new BigDecimal("96"), new BigDecimal("75"));
    }

    /// AC-IMD-24 end-to-end: a halt / EOD-cancel event produces an
    /// `EMPTY_SNAPSHOT (0x06)` frame on the Aeron relay channel that the
    /// relay dispatches to all FIX subscribers as a full-depth-clear `35=W`.
    ///
    /// Flow: `EodResetScheduler.runEndOfDayReset()` sends `CANCEL_ALL_DAY`
    /// through the matching transport. The matching engine cancels the
    /// resting DAY order and emits `BookChanged(0 bids, 0 asks)`.
    /// `BookChangeConsumer` detects the empty `DepthCacheEntry` and calls
    /// `relayPublisher.publishEmptySnapshot`, writing an `EMPTY_SNAPSHOT`
    /// frame on the Aeron IPC channel. The relay's `RelayFrameDispatcher`
    /// routes it to every subscriber regardless of their `incremental` flag
    /// (Rule IMD-09). The FIX client receives a `35=W` with `NoMDEntries=0`.
    @Test
    @Order(2)
    @DisplayName("halt broadcasts empty snapshot through aeron relay")
    void haltBroadcastsEmptySnapshotThroughAeronRelay() throws Exception {
        // Subscribe full-refresh: initial baseline arrives via IMD-04 snapshot.
        artioMarketDataClient.subscribe("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);

        // Place a resting DAY limit buy so the book is non-empty before EOD.
        String orderId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("94").build(), orderId);
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        // EOD reset: CANCEL_ALL_DAY cancels the resting order and emits
        // BookChanged(0, 0) → EMPTY_SNAPSHOT frame on the Aeron channel.
        primaryContext().getBean(EodResetScheduler.class).runEndOfDayReset();

        // AC-IMD-24: relay dispatches EMPTY_SNAPSHOT to all subscribers;
        // the FIX client receives a 35=W with NoMDEntries=0.
        FixView emptySnap = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThat(emptySnap.msgType()).isEqualTo("W");
        assertThat(emptySnap.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        assertThat(emptySnap.getInt(FixTags.NO_MD_ENTRIES)).isZero();
    }

    /// AC-IMD-26 end-to-end: the `EMPTY_SNAPSHOT (0x06)` frame bypasses the
    /// incremental flag — an incremental subscriber receives the full-depth-clear
    /// `35=W` just as a snapshot subscriber does (Rule IMD-09).
    ///
    /// Flow: an incremental FIX subscriber receives the initial `35=W` baseline
    /// and then a normal `35=X` delta when a DAY order arrives. When
    /// `EodResetScheduler.runEndOfDayReset()` fires, the relay's
    /// `RelayFrameDispatcher` clears the depth cache and dispatches the
    /// `EMPTY_SNAPSHOT` frame to every subscriber regardless of the
    /// `incremental` flag. The incremental-only subscriber receives a `35=W`
    /// with `NoMDEntries=0`, not a `35=X`.
    @Test
    @Order(3)
    @DisplayName("halt broadcasts empty snapshot to incremental subscriber through aeron relay")
    void haltBroadcastsEmptySnapshotToIncrementalSubscriberThroughAeronRelay()
            throws Exception {
        // Subscribe only as incremental — this client will normally receive 35=X
        // incremental refreshes, never 35=W snapshots for book updates.
        artioMarketDataClient.subscribeIncremental("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);  // initial 35=W baseline

        // Place a resting DAY buy so the book is non-empty and the incremental
        // subscriber receives at least one 35=X before halt.
        String orderId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build(), orderId);
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);  // 35=X: bid added to book

        // EOD reset: CANCEL_ALL_DAY cancels the resting order and emits
        // BookChanged(0, 0) → EMPTY_SNAPSHOT frame on the Aeron channel.
        primaryContext().getBean(EodResetScheduler.class).runEndOfDayReset();

        // AC-IMD-26: relay dispatches EMPTY_SNAPSHOT to ALL subscribers regardless
        // of incremental flag; the FIX client receives a 35=W with NoMDEntries=0
        // even though it subscribed as incremental.
        FixView emptySnap = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThat(emptySnap.msgType()).isEqualTo("W");
        assertThat(emptySnap.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        assertThat(emptySnap.getInt(FixTags.NO_MD_ENTRIES)).isZero();
    }
}
