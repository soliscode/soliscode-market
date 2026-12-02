/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Verifies `MdFixAcceptorBridge`'s subscribe / dispatch / unsubscribe
/// pipeline end-to-end through the Artio writer pool. Drives subscribes
/// via [MdFixAcceptorBridge#onSubscribeArtio] with a mock Artio
/// [Session] whose `trySend` calls are captured and asserted as wire
/// bytes (parallel to the QFJ-side `CapturingSink` pattern this test
/// previously used).
///
/// T-0121 Step 5/6: ported from the legacy QFJ subscribe path to the
/// Artio shape so the QFJ-side bridge methods (`onSubscribe(SessionID)`,
/// `onUnsubscribe(SessionID, int)`, `onSessionDisconnect(SessionID)`)
/// can retire alongside `MdFixWriter` / `MdFixWriterPool` /
/// `QfjMessageSink` / `MdFixMessageSink`.
final class MdFixAcceptorBridgeTest {

    private static final byte SOH = 0x01;
    private static final byte[] MD_REQ_ID = "MD-A".getBytes(StandardCharsets.US_ASCII);

    private MdFixPluginRegistry pluginRegistry;
    private MdFixSubscriptionRegistry subscriptions;
    private MdFixSubscriber subscriber;
    private MdFixEventDispatcher dispatcher;
    private MdArtioFixWriterPool writerPool;
    private CapturingArtioSession capture;
    private Session artioSession;
    private DepthCacheStore depthCacheStore;
    private MdFixAcceptorBridge bridge;

    @BeforeEach
    void setUp() {
        final Fix44StandardPlugin plugin = new Fix44StandardPlugin();
        pluginRegistry = mock(MdFixPluginRegistry.class);
        when(pluginRegistry.pluginAtIndex(0)).thenReturn(plugin);
        when(pluginRegistry.pluginIndex("fix.4.4.standard")).thenReturn(0);
        final PluginManifest manifest = plugin.manifest();
        when(pluginRegistry.loadedManifests()).thenReturn(List.of(manifest));

        subscriptions = new MdFixSubscriptionRegistry();
        subscriber = new MdFixSubscriber(pluginRegistry, subscriptions,
                senderCompId -> Optional.of("fix.4.4.standard"));

        capture = new CapturingArtioSession("MARKET", "CLIENT-A");
        artioSession = capture.session();

        // Break the dispatcher → writerPool → bridge → dispatcher cycle
        // with a forwarding resolver (mirror of MdArtioProductionWiringIT
        // and Spring's @Lazy approach in MdArtioLibraryConfiguration).
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        final AtomicReference<ArtioSessionResolver> resolverRef = new AtomicReference<>();
        final ArtioSessionResolver lazyResolver = sub -> {
            final ArtioSessionResolver r = resolverRef.get();
            return r != null ? r.resolve(sub) : null;
        };
        writerPool = MdArtioFixWriterPool.create(1, 64, 64, lazyResolver, metrics, 4096,
                TestArtioFrameSenders.UNSERIALISED);
        dispatcher = new MdFixEventDispatcher(pluginRegistry, subscriptions, writerPool);

        depthCacheStore = new DepthCacheStore(8);
        bridge = new MdFixAcceptorBridge(dispatcher, subscriber, depthCacheStore);
        resolverRef.set(bridge.artioSessionResolver());
    }

    @Test
    void drainPendingInitialSnapshotsDeliversInitialSnapshotAndFlipsToActive() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));

        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        final SubscriberSnapshot sub = subscriptions.subscribersFor(42)[0];
        assertThat(sub.stateHolder().state()).isEqualTo(SessionState.PENDING_SNAPSHOT);

        final int drained = bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(drained).isEqualTo(1);
        assertThat(bridge.pendingInitialSnapshotCount()).isZero();
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W");
        assertThat(capture.messages.get(0)).contains("262=MD-A");
        assertThat(capture.messages.get(0)).contains("55=INST-42");
        assertThat(sub.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void drainSkipsPendingWhenDepthCacheIsEmpty() {
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);

        final int drained = bridge.drainPendingInitialSnapshots();

        assertThat(drained).isZero();
        assertThat(capture.messages).isEmpty();
        assertThat(subscriptions.subscribersFor(42)[0].stateHolder().state())
                .isEqualTo(SessionState.PENDING_SNAPSHOT);
    }

    @Test
    void deliverIncrementalRefreshDispatchesViaPluginToActiveSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID, /*incremental=*/ true);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        bridge.onBookDelta(42, newDelta(42, 7L));
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X");
        assertThat(capture.messages.get(0)).contains("262=MD-A");
        assertThat(capture.messages.get(0)).contains("83=7");
    }

    @Test
    void deliverSnapshotFullRefreshDispatchesViaPluginToAllSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        // A real book change advances the depth-cache sequence; the fan-out
        // therefore carries a higher RptSeq than the initial snapshot and
        // passes the T-0140 keep-highest-seq guard (a same-seq re-snapshot
        // would be correctly deduped).
        depthCacheStore.get(42).applyDelta(newDelta(42, 7L));
        bridge.onBookChanged(42, bookChangedFrom(42, depthCacheStore.get(42)));
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W");
    }

    // ------------------------------------------------------------------
    // T-0140 — convergence refresh + keep-highest-seq ordering guard
    // ------------------------------------------------------------------

    @Test
    @DisplayName("converge snapshots resnapshots lagging full refresh subscriber")
    void convergeSnapshotsResnapshotsLaggingFullRefreshSubscriber() {
        // Convergence invariant: a full-refresh subscriber that missed an
        // event-driven fan-out (Race A — the post-rest 35=W dispatched before
        // its subscription was visible) converges to the committed book.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureConvergence(true, /*intervalNanos=*/ 1L); // unthrottled for determinism
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);     // MDUpdateType=0 full-refresh
        bridge.drainPendingInitialSnapshots();                    // initial 35=W
        drainWriters();
        capture.clear();

        // The book advances (a new level rests) but the fan-out is NOT delivered.
        depthCacheStore.get(42).applyDelta(newDelta(42, 7L));

        final int converged = bridge.convergeSnapshots();
        drainWriters();

        assertThat(converged).isEqualTo(1);
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W");

        // Idempotent: with no further book change, a second pass sends nothing.
        capture.clear();
        assertThat(bridge.convergeSnapshots()).isZero();
        drainWriters();
        assertThat(capture.messages).isEmpty();
    }

    @Test
    @DisplayName("converge snapshots skips incremental subscriber")
    void convergeSnapshotsSkipsIncrementalSubscriber() {
        // The convergence refresh must never inject a stray 35=W into an
        // incremental (MDUpdateType=1) subscriber's delta stream.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureConvergence(true, /*intervalNanos=*/ 1L);
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID, /*incremental=*/ true);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        depthCacheStore.get(42).applyDelta(newDelta(42, 7L)); // missed change

        final int converged = bridge.convergeSnapshots();
        drainWriters();

        assertThat(converged).isZero();
        assertThat(capture.messages).isEmpty();
    }

    @Test
    @DisplayName("converge snapshots disabled mode is no op")
    void convergeSnapshotsDisabledModeIsNoOp() {
        // AUTHORITATIVE_ON_SUBSCRIBE mode: no periodic refresh.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureConvergence(false, /*intervalNanos=*/ 1L);
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        depthCacheStore.get(42).applyDelta(newDelta(42, 7L));

        assertThat(bridge.convergeSnapshots()).isZero();
        drainWriters();
        assertThat(capture.messages).isEmpty();
    }

    @Test
    @DisplayName("stale initial snapshot does not supersede fresher fanout")
    void staleInitialSnapshotDoesNotSupersedeFresherFanout() {
        // Race B / keep-highest-seq guard: an event-driven fan-out delivers a
        // snapshot to a still-pending subscriber (transitioning it to ACTIVE)
        // before the queued initial drains; the now-stale initial is dropped.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID); // enqueues a pending initial

        bridge.onBookChanged(42, bookChangedFrom(42, depthCacheStore.get(42)));
        drainWriters();
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W");
        assertThat(subscriptions.subscribersFor(42)[0].stateHolder().state())
                .isEqualTo(SessionState.ACTIVE); // transitioned by the fan-out
        capture.clear();

        // The queued initial drains, but is stale (same seq) → guarded out.
        final int drained = bridge.drainPendingInitialSnapshots();
        drainWriters();
        assertThat(drained).isEqualTo(1);          // dequeued
        assertThat(capture.messages).isEmpty();    // ...but no duplicate/stale 35=W
    }

    // ------------------------------------------------------------------
    // T-0167 — MarketDataProfile delivery models + conflation
    // ------------------------------------------------------------------

    @Test
    @DisplayName("snapshot only suppresses 35=X but still delivers 35=W")
    void snapshotOnlySuppresses35XButStillDelivers35W() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(profileWith(MarketDataProfile.DeliveryModel.SNAPSHOT_ONLY));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        // A delta is suppressed (no 35=X under SNAPSHOT_ONLY)...
        depthCacheStore.get(42).applyDelta(newDelta(42, 7L));
        bridge.onBookDelta(42, newDelta(42, 8L));
        drainWriters();
        assertThat(capture.messages).noneMatch(m -> m.contains("35=X"));

        // ...but a full book change still delivers a 35=W.
        bridge.onBookChanged(42, bookChangedFrom(42, depthCacheStore.get(42)));
        drainWriters();
        assertThat(capture.messages).anyMatch(m -> m.contains("35=W"));
    }

    @Test
    @DisplayName("incremental only suppresses post initial 35=W but delivers 35=X")
    void incrementalOnlySuppressesPostInitial35WButDelivers35X() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(profileWith(MarketDataProfile.DeliveryModel.INCREMENTAL_ONLY));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots(); // initial 35=W is NOT gated
        drainWriters();
        assertThat(capture.messages).anyMatch(m -> m.contains("35=W"));
        capture.clear();

        // Post-initial snapshot fan-out is suppressed...
        depthCacheStore.get(42).applyDelta(newDelta(42, 7L));
        bridge.onBookChanged(42, bookChangedFrom(42, depthCacheStore.get(42)));
        drainWriters();
        assertThat(capture.messages).noneMatch(m -> m.contains("35=W"));

        // ...but the 35=X delta stream flows.
        bridge.onBookDelta(42, newDelta(42, 8L));
        drainWriters();
        assertThat(capture.messages).anyMatch(m -> m.contains("35=X"));
    }

    @Test
    @DisplayName("periodic full broadcasts snapshot each tick even without change")
    void periodicFullBroadcastsSnapshotEachTickEvenWithoutChange() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(profileWith(MarketDataProfile.DeliveryModel.PERIODIC_FULL));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        // No book change, yet the periodic pass broadcasts a full 35=W.
        final int offered = bridge.convergeSnapshots();
        drainWriters();
        assertThat(offered).isEqualTo(1);
        assertThat(capture.messages).anyMatch(m -> m.contains("35=W"));
    }

    @Test
    @DisplayName("conflation suppresses immediate delivery then flushes coalesced snapshot")
    void conflationSuppressesImmediateDeliveryThenFlushesCoalescedSnapshot() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(new MarketDataProfile(
                MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT,
                /*refreshIntervalNanos=*/ 1L, /*conflationIntervalNanos=*/ 1L, /*latencyNanos=*/ 0L,
                /*bookDepth=*/ 0, MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE,
                MarketDataProfile.RecoveryMode.RESUBSCRIBE,
                /*replayRingSlots=*/ 0, MarketDataProfile.ReplayRequestCarrier.AUTO));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        // Immediate fan-out of both 35=X and 35=W is suppressed under conflation.
        depthCacheStore.get(42).applyDelta(newDelta(42, 7L));
        bridge.onBookDelta(42, newDelta(42, 8L));
        bridge.onBookChanged(42, bookChangedFrom(42, depthCacheStore.get(42)));
        drainWriters();
        assertThat(capture.messages).isEmpty();

        // The periodic flush delivers a single coalesced 35=W reflecting the latest book.
        bridge.convergeSnapshots();
        drainWriters();
        assertThat(capture.messages).anyMatch(m -> m.contains("35=W"));
    }

    @Test
    @DisplayName("periodic snapshot recovery broadcasts rejoin snapshot each tick")
    void periodicSnapshotRecoveryBroadcastsRejoinSnapshotEachTick() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(new MarketDataProfile(
                MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT,
                /*refreshIntervalNanos=*/ 1L, /*conflationIntervalNanos=*/ 0L, /*latencyNanos=*/ 0L,
                /*bookDepth=*/ 0, MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE,
                MarketDataProfile.RecoveryMode.PERIODIC_SNAPSHOT,
                /*replayRingSlots=*/ 0, MarketDataProfile.ReplayRequestCarrier.AUTO));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        // PERIODIC_SNAPSHOT recovery broadcasts a full 35=W each tick (the rejoin point).
        assertThat(bridge.convergeSnapshots()).isEqualTo(1);
        drainWriters();
        assertThat(capture.messages).anyMatch(m -> m.contains("35=W"));
    }

    // ------------------------------------------------------------------
    // T-0168 — latency injection (delayed outbound delivery, order preserved)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("latency delays outbound delivery then flushes after the configured delay")
    void latencyDelaysOutboundDeliveryThenFlushesAfterTheConfiguredDelay() {
        final long latencyNanos = 50L * 1_000_000L; // 50 ms
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(new MarketDataProfile(
                MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT,
                /*refreshIntervalNanos=*/ 1L, /*conflationIntervalNanos=*/ 0L, latencyNanos,
                /*bookDepth=*/ 0, MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE,
                MarketDataProfile.RecoveryMode.RESUBSCRIBE,
                /*replayRingSlots=*/ 0, MarketDataProfile.ReplayRequestCarrier.AUTO));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);

        final long t0 = System.nanoTime();
        bridge.drainPendingInitialSnapshots(); // offers the initial 35=W with a not-before deadline
        drainWriters();
        assertThat(capture.messages).as("delivery held under latency").isEmpty();

        // Spin (bounded) until the held frame becomes due and the writer flushes it.
        final long deadline = t0 + 5L * 1_000_000_000L; // 5 s safety cap
        while (capture.messages.isEmpty() && System.nanoTime() < deadline) {
            drainWriters();
        }
        final long elapsed = System.nanoTime() - t0;

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W");
        assertThat(elapsed).as("delivered no sooner than the configured latency")
                .isGreaterThanOrEqualTo(latencyNanos);
    }

    @Test
    @DisplayName("latency zero default delivers with no added hold")
    void latencyZeroDefaultDeliversWithNoAddedHold() {
        // Default profile (latency 0) is unchanged: the initial snapshot drains
        // and delivers on the first writer pass with no head-of-line hold.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W");
    }

    private static MarketDataProfile profileWith(final MarketDataProfile.DeliveryModel model) {
        return new MarketDataProfile(model, /*refreshIntervalNanos=*/ 1L,
                /*conflationIntervalNanos=*/ 0L, /*latencyNanos=*/ 0L, /*bookDepth=*/ 0,
                MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE,
                MarketDataProfile.RecoveryMode.RESUBSCRIBE,
                /*replayRingSlots=*/ 0, MarketDataProfile.ReplayRequestCarrier.AUTO);
    }

    // ------------------------------------------------------------------
    // T-0169 — REPLAY recovery (event ring + range replay + aged-out fallback)
    // ------------------------------------------------------------------

    private MarketDataProfile replayProfile(final int ringSlots) {
        return new MarketDataProfile(
                MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT,
                /*refreshIntervalNanos=*/ 1L, /*conflationIntervalNanos=*/ 0L, /*latencyNanos=*/ 0L,
                /*bookDepth=*/ 0, MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE,
                MarketDataProfile.RecoveryMode.REPLAY, ringSlots,
                MarketDataProfile.ReplayRequestCarrier.AUTO);
    }

    /// Dispatches an incremental for `rptSeq` and drains it to the wire so the
    /// replay ring captures the encoded 35=X body.
    private void publishIncremental(final long rptSeq) {
        bridge.onBookDelta(42, newDelta(42, rptSeq));
        drainWriters();
    }

    @Test
    @DisplayName("replay re streams retained range in rpt seq order")
    void replayReStreamsRetainedRangeInRptSeqOrder() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(replayProfile(/*ringSlots=*/ 64));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID, /*incremental=*/ true);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        // Publish a contiguous incremental stream (RptSeq 5..8); the ring retains each.
        publishIncremental(5L);
        publishIncremental(6L);
        publishIncremental(7L);
        publishIncremental(8L);
        capture.clear();

        // Request replay of [6, 8] — the venue re-streams the retained 35=X in order.
        assertThat(bridge.onReplayRequestArtio(artioSession, 42, 6L, 8L)).isTrue();
        assertThat(bridge.drainPendingReplayRequests()).isEqualTo(1);
        drainWriters();

        final List<String> replayed = capture.messages.stream()
                .filter(m -> m.contains("35=X")).toList();
        assertThat(replayed).hasSize(3);
        assertThat(replayed).allMatch(m -> m.contains("35=X"));
        // RptSeq (tag 83) appears in order 6, 7, 8 — no gaps, no reorder.
        assertThat(replayed.get(0)).contains("83=6");
        assertThat(replayed.get(1)).contains("83=7");
        assertThat(replayed.get(2)).contains("83=8");
        // Replayed frames carry the subscriber's MDReqID (spliced at send time).
        assertThat(replayed).allMatch(m -> m.contains("262=MD-A"));
    }

    @Test
    @DisplayName("replay aged out range falls back to snapshot")
    void replayAgedOutRangeFallsBackToSnapshot() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        // Tiny ring (4 slots): early sequences are overwritten by later wraps.
        bridge.configureProfile(replayProfile(/*ringSlots=*/ 4));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID, /*incremental=*/ true);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        // Publish well past the ring capacity so RptSeq 1..2 age out.
        for (long s = 1L; s <= 10L; s++) {
            publishIncremental(s);
        }
        capture.clear();

        // Request an aged-out range → fresh 35=W snapshot fallback, no 35=X.
        assertThat(bridge.onReplayRequestArtio(artioSession, 42, 1L, 2L)).isTrue();
        assertThat(bridge.drainPendingReplayRequests()).isEqualTo(1);
        drainWriters();

        assertThat(capture.messages).anyMatch(m -> m.contains("35=W"));
        assertThat(capture.messages).noneMatch(m -> m.contains("35=X"));
    }

    @Test
    @DisplayName("replay request with no subscription is rejected")
    void replayRequestWithNoSubscriptionIsRejected() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(replayProfile(/*ringSlots=*/ 64));
        // No subscribe for this session/instrument.
        assertThat(bridge.onReplayRequestArtio(artioSession, 42, 1L, 3L)).isFalse();
        assertThat(bridge.pendingReplayRequestCount()).isZero();
    }

    @Test
    @DisplayName("replay malformed range is rejected")
    void replayMalformedRangeIsRejected() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.configureProfile(replayProfile(/*ringSlots=*/ 64));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID, /*incremental=*/ true);
        // toSeq < fromSeq and fromSeq < 1 are both rejected before queueing.
        assertThat(bridge.onReplayRequestArtio(artioSession, 42, 8L, 5L)).isFalse();
        assertThat(bridge.onReplayRequestArtio(artioSession, 42, 0L, 5L)).isFalse();
        assertThat(bridge.pendingReplayRequestCount()).isZero();
    }

    @Test
    void onSecurityStateDispatchesSecurityStatusToActiveSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.HALTED,
                /*reasonCode=*/0, /*eventTimeNanos=*/123L);
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=f");
        assertThat(capture.messages.get(0)).contains("55=INST-42");
        // T-0035: HALTED maps to FIX 326=2 (TradingHalt) under the
        // widened int-valued vocabulary. Previously '1' (single-byte
        // simplification) under the T-0118 scaffolding.
        assertThat(capture.messages.get(0)).contains("326=2");
    }

    @Test
    void onSecurityStateSkipsPendingSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);

        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.HALTED,
                /*reasonCode=*/0, /*eventTimeNanos=*/0L);
        drainWriters();

        assertThat(capture.messages).isEmpty();
    }

    // ------------------------------------------------------------------
    // T-0215 — trading status for a subscriber that joins later
    // ------------------------------------------------------------------

    @Test
    @DisplayName("subscriber joining a halted instrument is sent the status right after its first snapshot")
    void subscriberJoiningAHaltedInstrumentIsSentTheStatusRightAfterItsFirstSnapshot() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.HALTED,
                /*reasonCode=*/0, /*eventTimeNanos=*/0L);

        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(capture.messages).hasSize(2);
        assertThat(capture.messages.get(0)).contains("35=W").contains("55=INST-42");
        assertThat(capture.messages.get(0)).as("no status row in the snapshot").doesNotContain("326=");
        assertThat(capture.messages.get(1)).contains("35=f").contains("55=INST-42").contains("326=2");
        assertThat(subscriptions.subscribersFor(42)[0].stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    @DisplayName("subscriber joining an instrument in continuous trading is sent the snapshot only")
    void subscriberJoiningAnInstrumentInContinuousTradingIsSentTheSnapshotOnly() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        // Halted, then resumed: the latest state is normal trading.
        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.HALTED, 0, 0L);
        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.CONTINUOUS, 0, 0L);

        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W");
    }

    @Test
    @DisplayName("subscriber joining an instrument with no state change seen is sent the snapshot only")
    void subscriberJoiningAnInstrumentWithNoStateChangeSeenIsSentTheSnapshotOnly() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));

        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(capture.messages).hasSize(1);
    }

    @Test
    @DisplayName("status change while the subscriber is still pending reaches it after the snapshot once")
    void statusChangeWhileTheSubscriberIsStillPendingReachesItAfterTheSnapshotOnce() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        // Skipped for the pending subscriber by the fan-out...
        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.SUSPENDED, 0, 0L);
        drainWriters();
        assertThat(capture.messages).isEmpty();

        // ...and delivered behind its first snapshot instead.
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(capture.messages).hasSize(2);
        assertThat(capture.messages.get(1)).contains("35=f").contains("326=9");
    }

    @Test
    void statusIsRememberedPerInstrument() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        depthCacheStore.register(43, makeEntry(43, "INST-43"));
        bridge.onSecurityState(43, com.soliscode.market.api.TradingState.HALTED, 0, 0L);

        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(capture.messages).as("instrument 42 is trading normally").hasSize(1);
    }

    @Test
    void onSecurityStateNoOpWhenDepthCacheEmpty() {
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);

        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.HALTED,
                /*reasonCode=*/0, /*eventTimeNanos=*/0L);
        drainWriters();

        assertThat(capture.messages).isEmpty();
    }

    @Test
    void onTradeDispatchesIncrementalRefreshToActiveSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        bridge.onTrade(42, /*tradeId=*/777L,
                /*price=*/100_500_000_000L, /*quantity=*/250L,
                /*aggressorIsBuy=*/true, /*executionTimeNanos=*/0L);
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X");
        assertThat(capture.messages.get(0)).contains("55=INST-42");
        assertThat(capture.messages.get(0)).contains("269=2");      // MDEntryType=Trade
        assertThat(capture.messages.get(0)).contains("270=100.5");  // price (FIX 4.4 decimal)
        assertThat(capture.messages.get(0)).contains("271=250");    // quantity
        // T-0215: a new entry, with the venue trade id as MDEntryID and no RptSeq.
        assertThat(capture.messages.get(0)).contains("279=0").contains("278=777");
        assertThat(capture.messages.get(0)).doesNotContain("\u000183=");
    }

    @Test
    @DisplayName("T-0511: a trade print's MDEntryID is its shard's log incarnation and its number, once told")
    void aTradePrintsIdIsItsShardsLogIncarnationAndItsNumber() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();
        long incarnation = 0x00AA_BBCC_DDEE_FF01L;
        long tradeOfShardTwo = (2L << 59) | (40L << 20) | 1L;
        long tradeOfShardZero = (41L << 20) | 1L;

        bridge.onLogIncarnation(2, incarnation);
        bridge.onLogIncarnation(99, 5L); // no such shard: ignored
        bridge.onTrade(42, tradeOfShardTwo, 100_500_000_000L, 250L, true, 0L);
        bridge.onTrade(42, tradeOfShardZero, 100_500_000_000L, 250L, true, 0L);
        bridge.onLogIncarnation(2, incarnation + 1); // the shard's log was forked
        bridge.onTrade(42, tradeOfShardTwo, 100_500_000_000L, 250L, true, 0L);
        drainWriters();

        assertThat(capture.messages).hasSize(3);
        assertThat(capture.messages.get(0)).as("the text the trade's ExecutionReports carry")
                .contains("|278=" + com.soliscode.market.api.VenueIds.tradeId(incarnation, tradeOfShardTwo) + "|");
        assertThat(capture.messages.get(1)).as("a shard whose incarnation was not told: the number alone")
                .contains("|278=" + tradeOfShardZero + "|");
        assertThat(capture.messages.get(2)).as("the same number after a fork is another trade")
                .contains("|278=" + com.soliscode.market.api.VenueIds.tradeId(incarnation + 1,
                        tradeOfShardTwo) + "|");
    }

    @Test
    @DisplayName("on rfq trade dispatches a trade print marked md mkt rfq by default")
    void onRfqTradeDispatchesATradePrintMarkedMdMktRfqByDefault() {
        // T-0307 (ADR 049 §8): the default mark is MDMkt (275) = RFQ, after MDEntrySize.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        bridge.onRfqTrade(42, /*tradeId=*/901L, /*price=*/100_500_000_000L, /*quantity=*/250L,
                /*aggressorIsBuy=*/true, /*executionTimeNanos=*/0L);
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X")
                .contains("|269=2|278=901|55=INST-42|270=100.5|271=250|275=RFQ|");
    }

    @Test
    @DisplayName("on rfq trade carries the configured mark and order book trades none")
    void onRfqTradeCarriesTheConfiguredMarkAndOrderBookTradesNone() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        bridge.setRfqTradeMark(MdFixAcceptorBridge.RFQ_MARK_TRADE_CONDITION, "R");
        bridge.onRfqTrade(42, 901L, 100_000_000_000L, 5L, false, 0L);
        bridge.setRfqTradeMark(MdFixAcceptorBridge.RFQ_MARK_TRADING_SESSION_SUB_ID, "NEG");
        bridge.onRfqTrade(42, 902L, 100_000_000_000L, 5L, false, 0L);
        bridge.setRfqTradeMark(MdFixAcceptorBridge.RFQ_MARK_NONE, "");
        bridge.onRfqTrade(42, 903L, 100_000_000_000L, 5L, false, 0L);
        bridge.setRfqTradeMark(MdFixAcceptorBridge.RFQ_MARK_MD_MKT, "RFQ");
        bridge.onTrade(42, 904L, 100_000_000_000L, 5L, false, 0L);
        drainWriters();

        assertThat(capture.messages).hasSize(4);
        assertThat(capture.messages.get(0)).contains("|271=5|277=R|");
        assertThat(capture.messages.get(1)).contains("|271=5|625=NEG|");
        for (final String m : capture.messages.subList(2, 4)) {
            assertThat(m).contains("|271=5|")
                    .doesNotContain("|275=").doesNotContain("|277=").doesNotContain("|625=");
        }
    }

    @Test
    @DisplayName("on rfq trade is the last trade of snapshots with its mark")
    void onRfqTradeIsTheLastTradeOfSnapshotsWithItsMark() {
        // T-0307: a full-refresh subscriber that asked for the book and trades is sent a snapshot
        // on an RFQ trade (no book change follows one), its trade entry marked.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID, /*incremental=*/ false,
                MdRequestedEntryTypes.BOOK | MdRequestedEntryTypes.TRADE);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        bridge.onRfqTrade(42, 901L, 100_000_000_000L, 7L, true, 0L);
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W")
                .contains("|269=2|270=100|271=7|275=RFQ|");

        // A later order-book trade replaces it: its snapshot entry carries no mark.
        capture.clear();
        bridge.onTrade(42, 902L, 100_000_000_000L, 8L, true, 0L);
        bridge.onRfqTrade(42, 903L, 100_000_000_000L, 9L, true, 0L);
        drainWriters();
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("|271=9|275=RFQ|");
    }

    @Test
    @DisplayName("set rfq trade mark rejects another field or an empty value")
    void setRfqTradeMarkRejectsAnotherFieldOrAnEmptyValue() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> bridge.setRfqTradeMark(58, "RFQ"))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> bridge.setRfqTradeMark(275, ""))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> bridge.setRfqTradeMark(275, "R\u0001Q"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(bridge.rfqTradeMarkTag()).isEqualTo(275);
        assertThat(bridge.rfqTradeMarkValue()).isEqualTo("RFQ");
        bridge.setRfqTradeMark(0, "ignored");
        assertThat(bridge.rfqTradeMarkTag()).isZero();
        assertThat(bridge.rfqTradeMarkValue()).isEmpty();
    }

    @Test
    void onTradeSkipsPendingSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);

        bridge.onTrade(42, 1L, 100_000_000_000L, 10L, true, 0L);
        drainWriters();

        assertThat(capture.messages).isEmpty();
    }

    @Test
    void onTradeNoOpWhenDepthCacheEmpty() {
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);

        bridge.onTrade(42, 1L, 100_000_000_000L, 10L, true, 0L);
        drainWriters();

        assertThat(capture.messages).isEmpty();
    }

    @Test
    void onSystemEventFansToAllActiveSessionsOnce() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        depthCacheStore.register(43, makeEntry(43, "INST-43"));
        bridge.onSubscribeArtio(artioSession, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.onSubscribeArtio(artioSession, 43, "MD-B".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        // SBE eventCode=3 → MARKET_OPEN → FIX 340='2' (Open)
        bridge.onSystemEvent(/*eventCode=*/3, /*eventTimeNanos=*/123L);
        drainWriters();

        // Exactly one 35=h, even though the session has two instrument subs.
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=h");
        assertThat(capture.messages.get(0)).contains("340=2");
    }

    @Test
    void onSystemEventSkipsPendingSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);

        bridge.onSystemEvent(/*eventCode=*/3, /*eventTimeNanos=*/0L);
        drainWriters();

        assertThat(capture.messages).isEmpty();
    }

    @Test
    void onSystemEventMapsAllSbeEventCodes() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        for (final int[] codes : new int[][] {
                {1, '4'}, // SESSION_START      → PreOpen
                {2, '3'}, // SESSION_END        → Closed
                {3, '2'}, // MARKET_OPEN        → Open
                {4, '3'}, // MARKET_CLOSE       → Closed
                {5, '6'}, // MARKET_STATE_CHANGE → RequestRejected
        }) {
            capture.clear();
            bridge.onSystemEvent(codes[0], 0L);
            drainWriters();
            assertThat(capture.messages).hasSize(1);
            assertThat(capture.messages.get(0))
                    .as("SBE eventCode=%d → FIX 340='%s'", codes[0], (char) codes[1])
                    .contains("340=" + (char) codes[1]);
        }
    }

    @Test
    void onUnsubscribeRemovesFromRegistryAndStopsFurtherDelivery() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        capture.clear();

        bridge.onUnsubscribeArtio(artioSession, 42);

        assertThat(subscriptions.subscribersFor(42)).isEmpty();
        assertThat(bridge.trackedSubscriptionCount()).isZero();

        bridge.onBookDelta(42, newDelta(42, 1L));
        drainWriters();
        assertThat(capture.messages).isEmpty();
    }

    @Test
    void onSessionDisconnectClearsAllSessionSubscriptions() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        depthCacheStore.register(43, makeEntry(43, "INST-43"));
        bridge.onSubscribeArtio(artioSession, 42, "MD-A1".getBytes(StandardCharsets.US_ASCII));
        bridge.onSubscribeArtio(artioSession, 43, "MD-A2".getBytes(StandardCharsets.US_ASCII));
        assertThat(bridge.trackedSubscriptionCount()).isEqualTo(2);

        bridge.onSessionDisconnectArtio(artioSession);

        assertThat(bridge.trackedSubscriptionCount()).isZero();
        assertThat(subscriptions.subscribersFor(42)).isEmpty();
        assertThat(subscriptions.subscribersFor(43)).isEmpty();
    }

    @Test
    void onSubscribeReturnsFalseWhenSessionHasNoBoundFormatId() {
        final MdFixSubscriber narrowSubscriber = new MdFixSubscriber(
                pluginRegistry, new MdFixSubscriptionRegistry(),
                senderCompId -> Optional.empty());
        final MdFixAcceptorBridge narrowBridge = new MdFixAcceptorBridge(
                dispatcher, narrowSubscriber, depthCacheStore);

        final boolean ok = narrowBridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);

        assertThat(ok).isFalse();
        assertThat(narrowBridge.pendingInitialSnapshotCount()).isZero();
        assertThat(narrowBridge.trackedSubscriptionCount()).isZero();
    }

    @Test
    void sessionTranslationMapsArtioCompositeKeyToF038TargetCompId() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribeArtio(artioSession, 42, MD_REQ_ID);
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        // The F-038 Session record's targetCompId is the Artio remote
        // compId — i.e. the client side.
        assertThat(subscriptions.subscribersFor(42)).hasSize(1);
        assertThat(subscriptions.subscribersFor(42)[0].session().targetCompId())
                .isEqualTo("CLIENT-A");
        assertThat(subscriptions.subscribersFor(42)[0].session().senderCompId())
                .isEqualTo("MARKET");
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void drainWriters() {
        for (int w = 0; w < writerPool.size(); w++) {
            writerPool.writerAt(w).drainPending();
        }
    }

    private static DepthCacheEntry makeEntry(final int instrumentId, final String symbol) {
        final DepthCacheEntry e = new DepthCacheEntry(8, symbol,
                java.util.EnumSet.allOf(FieldGroup.class));
        e.applyDelta(simpleDelta(instrumentId, 0, 0, 99_500_000_000L, 10L));
        e.applyDelta(simpleDelta(instrumentId, 0, 1, 100_500_000_000L, 8L));
        return e;
    }

    private static BookChanged bookChangedFrom(final int instrumentId, final DepthCacheEntry entry) {
        return new BookChanged() {
            @Override public long sequenceNumber() { return entry.lastSequenceNumber(); }
            @Override public int instrumentId() { return instrumentId; }
            @Override public int bidLevelCount() { return entry.bidCount(); }
            @Override public int askLevelCount() { return entry.askCount(); }
            @Override public long bidPrice(final int level) { return entry.bidPrice(level); }
            @Override public long bidQuantity(final int level) { return entry.bidQty(level); }
            @Override public long askPrice(final int level) { return entry.askPrice(level); }
            @Override public long askQuantity(final int level) { return entry.askQty(level); }
        };
    }

    private static BookDelta simpleDelta(
            final int instrumentId, final int updateAction, final int side,
            final long price, final long qty) {
        return new BookDelta() {
            @Override public long sequenceNumber() { return 1L; }
            @Override public int instrumentId() { return instrumentId; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int i) { return side; }
            @Override public int updateAction(final int i) { return updateAction; }
            @Override public long price(final int i) { return price; }
            @Override public long quantity(final int i) { return qty; }
            @Override public int orderCount(final int i) { return 0; }
        };
    }

    private static BookDelta newDelta(final int instrumentId, final long rptSeq) {
        return new BookDelta() {
            @Override public long sequenceNumber() { return rptSeq; }
            @Override public int instrumentId() { return instrumentId; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int i) { return 0; }
            @Override public int updateAction(final int i) { return 0; }
            @Override public long price(final int i) { return 100_500_000_000L; }
            @Override public long quantity(final int i) { return 50L; }
            @Override public int orderCount(final int i) { return 0; }
        };
    }

    /// Mock Artio [Session] that records every `trySend` call's wire
    /// bytes as a US-ASCII string with `SOH` rendered as `|` for
    /// readable substring assertions.
    private static final class CapturingArtioSession {
        private final List<String> messages = new ArrayList<>();
        private final Session session;
        private int seqOut;

        CapturingArtioSession(final String localCompId, final String remoteCompId) {
            session = mock(Session.class);
            final CompositeKey key = mock(CompositeKey.class);
            when(key.localCompId()).thenReturn(localCompId);
            when(key.remoteCompId()).thenReturn(remoteCompId);
            when(session.compositeKey()).thenReturn(key);
            when(session.id()).thenReturn(1L);
            when(session.isActive()).thenReturn(true);
            when(session.lastSentMsgSeqNum()).thenAnswer(inv -> seqOut);
            doAnswer(inv -> {
                final DirectBuffer buf = inv.getArgument(0);
                final int offset = inv.getArgument(1);
                final int length = inv.getArgument(2);
                final byte[] bytes = new byte[length];
                buf.getBytes(offset, bytes);
                final String wire = new String(bytes, StandardCharsets.US_ASCII)
                        .replace((char) SOH, '|');
                messages.add(wire);
                seqOut++;
                return 1024L;
            }).when(session).trySend(any(DirectBuffer.class),
                    anyInt(), anyInt(), anyInt(), anyLong());
        }

        Session session() { return session; }

        void clear() {
            messages.clear();
        }
    }
}
