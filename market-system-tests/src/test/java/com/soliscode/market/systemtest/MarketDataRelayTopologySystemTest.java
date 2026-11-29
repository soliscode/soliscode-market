/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.fixmd.MdFixPluginRegistry;
import com.soliscode.market.test.TopologyBRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.DirectoryOnlyMdPlugin;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatIncremental;
import static org.assertj.core.api.Assertions.assertThat;

/// Feature 026 Phase E2a end-to-end system test for the real two-process
/// Topology B split.
///
/// Spins up two Spring Boot application contexts in one JVM:
///
/// - **Primary** (`MarketApplication` / `topology-b-primary`): matching +
///   session + order-entry FIX acceptor + `BookChangeConsumer` publishing
///   `SNAPSHOT` / `EMPTY_SNAPSHOT` / `DELTA` frames to a shared Chronicle
///   Queue `RelayChannel`. No market-data acceptor.
///
/// - **Relay** (`MarketDataRelayApplication` / `topology-b-relay`): tails
///   the same Chronicle Queue, routes inbound frames through
///   `RelayFrameDispatcher.onFrame`, serves the market-data FIX acceptor.
///
/// The FIX clients connect to different ports on different contexts —
/// order-entry to the primary, market-data to the relay — so the
/// end-to-end path is real matching → off-path queue → primary consumer
/// → Chronicle → relay dispatcher → IoDispatcher → FIX subscriber.
///
/// AC-IMD-24 (empty-depth broadcast) and AC-IMD-26 (relay-side
/// coalesce) are covered at unit level by
/// `ChronicleRelayTopologyIntegrationTest` in `market-marketdata`.
/// Extending their coverage at system level needs trading-scheduler
/// halts (for AC-IMD-24) or `ToggleableWritabilityProbe` injection into
/// the relay context (for AC-IMD-26); deferred to a follow-up.
///
/// T-0131 — transport migrated to Artio. Uses `artioOrderEntryClient` +
/// `artioMarketDataClient` from `TopologyBRelaySystemTest` (each connects
/// via its respective context's embedded Artio MediaDriver).
class MarketDataRelayTopologySystemTest extends TopologyBRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// AC-IMD-23 (end-to-end): a `BookDelta` emitted by the primary's
    /// matching engine flows through the primary's `BookChangeConsumer`,
    /// is published as a `DELTA (0x05)` frame on the shared Chronicle
    /// Queue, is polled and decoded by the relay's `RelayFramePollLoop`,
    /// and is fanned out to the incremental subscriber connected to the
    /// relay's FIX market-data acceptor.
    @Test
    @DisplayName("the relay discovers a market-data plugin in its plugin directory")
    void theRelayDiscoversAMarketDataPluginInItsPluginDirectory() {
        // T-0413: only the jar in the relay's market.plugins.directory declares this plugin.
        assertThat(relayContext().getBean(MdFixPluginRegistry.class).knownFormatIds())
                .contains(DirectoryOnlyMdPlugin.FORMAT_ID);
    }

    @Test
    @DisplayName("incremental subscribe receives initial snapshot then delta across relay split")
    void incrementalSubscribeReceivesInitialSnapshotThenDeltaAcrossRelaySplit()
            throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");

        // Rule IMD-04: initial 35=W baseline from the relay's
        // DepthCacheStore (populated by earlier DELTA frames, if any).
        FixView snap = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(snap.msgType()).isEqualTo("W");
        assertThat(snap.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        long baselineSeq = snap.isSetField(FixTags.RPT_SEQ)
                ? snap.getInt(FixTags.RPT_SEQ) : 0L;

        // Drive a book change at the primary — submits a limit order that
        // rests on the book and produces a BookDelta(ADD bid 96.0 / 75).
        String orderId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("96").build(), orderId);
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        // AC-IMD-23: 35=X arrives at the relay subscriber, RptSeq advanced.
        FixView inc = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.msgType()).isEqualTo("X");
        assertThat(inc.getInt(FixTags.RPT_SEQ)).isGreaterThan((int) baselineSeq);
        assertThatIncremental(inc).hasAddBidAt(new BigDecimal("96"), new BigDecimal("75"));
    }
}
