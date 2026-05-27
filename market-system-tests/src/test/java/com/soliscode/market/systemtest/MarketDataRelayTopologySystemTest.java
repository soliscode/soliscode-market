package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyBRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.MDEntryPx;
import quickfix.field.MDEntrySize;
import quickfix.field.MDEntryType;
import quickfix.field.MDUpdateAction;
import quickfix.field.MsgType;
import quickfix.field.NoMDEntries;
import quickfix.field.RptSeq;
import quickfix.field.Symbol;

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
/// → Chronicle → relay dispatcher → IoDispatcher → QFJ subscriber.
///
/// AC-IMD-24 (empty-depth broadcast) and AC-IMD-26 (relay-side
/// coalesce) are covered at unit level by
/// `ChronicleRelayTopologyIntegrationTest` in `market-marketdata`.
/// Extending their coverage at system level needs trading-scheduler
/// halts (for AC-IMD-24) or `ToggleableWritabilityProbe` injection into
/// the relay context (for AC-IMD-26); deferred to a follow-up.
class MarketDataRelayTopologySystemTest extends TopologyBRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// AC-IMD-23 (end-to-end): a `BookDelta` emitted by the primary's
    /// matching engine flows through the primary's `BookChangeConsumer`,
    /// is published as a `DELTA (0x05)` frame on the shared Chronicle
    /// Queue, is polled and decoded by the relay's `RelayFramePollLoop`,
    /// and is fanned out to the incremental subscriber connected to the
    /// relay's FIX market-data acceptor.
    @Test
    void incrementalSubscribe_receivesInitialSnapshot_thenDelta_acrossRelaySplit()
            throws Exception {
        marketDataClient.subscribeIncremental("AAPL");

        // Rule IMD-04: initial 35=W baseline from the relay's
        // DepthCacheStore (populated by earlier DELTA frames, if any).
        Message snap = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(snap.getHeader().getString(MsgType.FIELD)).isEqualTo("W");
        assertThat(snap.getString(Symbol.FIELD)).isEqualTo("AAPL");
        long baselineSeq = snap.isSetField(RptSeq.FIELD)
                ? snap.getInt(RptSeq.FIELD) : 0L;

        // Drive a book change at the primary — submits a limit order that
        // rests on the book and produces a BookDelta(ADD bid 96.0 / 75).
        String orderId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("96").build());
        orderEntryClient.awaitExecReport(orderId, TIMEOUT);

        // AC-IMD-23: 35=X arrives at the relay subscriber, RptSeq advanced.
        Message inc = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.getHeader().getString(MsgType.FIELD)).isEqualTo("X");
        assertThat(inc.getInt(RptSeq.FIELD)).isGreaterThan((int) baselineSeq);
        assertThat(inc.getInt(NoMDEntries.FIELD)).isGreaterThanOrEqualTo(1);

        quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries entry =
                new quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries();
        inc.getGroup(1, entry);
        assertThat(entry.getChar(MDUpdateAction.FIELD)).isEqualTo('0'); // ADD
        assertThat(entry.getChar(MDEntryType.FIELD)).isEqualTo(MDEntryType.BID);
        assertThat(entry.getDouble(MDEntryPx.FIELD)).isEqualTo(96.0);
        assertThat(entry.getDouble(MDEntrySize.FIELD)).isEqualTo(75.0);
    }
}
