package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import quickfix.Message;
import quickfix.SessionID;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Verifies `MdFixAcceptorBridge` translates QFJ session identifiers to F-038
/// [com.soliscode.market.api.Session] records, wires the subscribe-time
/// initial-snapshot enqueue per design.md §4.4.2, delegates delivery to the
/// dispatcher with flyweight SPI events, and cleans up on disconnect.
final class MdFixAcceptorBridgeTest {

    private static final SessionID QFJ_SID =
            new SessionID("FIX.4.4", "MARKET", "CLIENT-A");

    private MdFixPluginRegistry pluginRegistry;
    private MdFixSubscriptionRegistry subscriptions;
    private MdFixSubscriber subscriber;
    private MdFixEventDispatcher dispatcher;
    private MdFixWriterPool writerPool;
    private CapturingSink sink;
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

        sink = new CapturingSink();
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        writerPool = MdFixWriterPool.create(1, 64, 64, pluginRegistry, sink, metrics, 8192);
        dispatcher = new MdFixEventDispatcher(pluginRegistry, subscriptions, writerPool);

        depthCacheStore = new DepthCacheStore(8);
        bridge = new MdFixAcceptorBridge(dispatcher, subscriber, depthCacheStore);
    }

    @Test
    void onSubscribeRegistersInF038RegistryAndEnqueuesInitialSnapshot() {
        final boolean ok = bridge.onSubscribe(QFJ_SID, 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII));

        assertThat(ok).isTrue();
        assertThat(subscriptions.subscribersFor(42)).hasSize(1);
        assertThat(subscriptions.subscribersFor(42)[0].pluginIndex()).isEqualTo(0);
        assertThat(bridge.pendingInitialSnapshotCount()).isEqualTo(1);
        assertThat(bridge.trackedSubscriptionCount()).isEqualTo(1);
    }

    @Test
    void drainPendingInitialSnapshotsDeliversInitialSnapshotAndFlipsToActive() {
        // Seed the depth cache so the drain has book state to encode.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));

        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        final SubscriberSnapshot sub = subscriptions.subscribersFor(42)[0];
        assertThat(sub.stateHolder().state()).isEqualTo(SessionState.PENDING_SNAPSHOT);

        final int drained = bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(drained).isEqualTo(1);
        assertThat(bridge.pendingInitialSnapshotCount()).isZero();
        assertThat(sink.messages).hasSize(1);
        assertThat(sink.messages.get(0)).contains("35=W");
        assertThat(sink.messages.get(0)).contains("262=MD-A");
        assertThat(sink.messages.get(0)).contains("55=INST-42");
        assertThat(sub.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void drainSkipsPendingWhenDepthCacheIsEmpty() {
        // No depth-cache entry for instrument 42.
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));

        final int drained = bridge.drainPendingInitialSnapshots();

        // Drain dequeued but skipped — no entry to encode from. Returned count
        // is 0 (skipped, not delivered). The subscriber stays PENDING.
        assertThat(drained).isZero();
        assertThat(sink.messages).isEmpty();
        assertThat(subscriptions.subscribersFor(42)[0].stateHolder().state())
                .isEqualTo(SessionState.PENDING_SNAPSHOT);
    }

    @Test
    void deliverIncrementalRefreshDispatchesViaPluginToActiveSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        sink.messages.clear();
        sink.sessionIds.clear();

        bridge.onBookDelta(42, newDelta(42, 7L));
        drainWriters();

        assertThat(sink.messages).hasSize(1);
        assertThat(sink.messages.get(0)).contains("35=X");
        assertThat(sink.messages.get(0)).contains("262=MD-A");
        assertThat(sink.messages.get(0)).contains("83=7");
    }

    @Test
    void deliverSnapshotFullRefreshDispatchesViaPluginToAllSubscribers() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        sink.messages.clear();
        sink.sessionIds.clear();

        bridge.onBookChanged(42, bookChangedFrom(42, depthCacheStore.get(42)));
        drainWriters();

        assertThat(sink.messages).hasSize(1);
        assertThat(sink.messages.get(0)).contains("35=W");
    }

    @Test
    void onSecurityStateDispatchesSecurityStatusToActiveSubscribers() {
        // T-0035 sub-scope A: HALTED → 35=f to ACTIVE subscribers.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        sink.messages.clear();
        sink.sessionIds.clear();

        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.HALTED,
                /*reasonCode=*/0, /*eventTimeNanos=*/123L);
        drainWriters();

        assertThat(sink.messages).hasSize(1);
        assertThat(sink.messages.get(0)).contains("35=f");
        assertThat(sink.messages.get(0)).contains("55=INST-42");
        // T-0035: HALTED maps to FIX 326=2 (TradingHalt) under the
        // widened int-valued vocabulary. Previously '1' (single-byte
        // simplification) under the T-0118 scaffolding.
        assertThat(sink.messages.get(0)).contains("326=2");
    }

    @Test
    void onSecurityStateSkipsPendingSubscribers() {
        // T-0035 sub-scope A: PENDING_SNAPSHOT subs do not receive 35=f
        // (they get halt status inline via the initial snapshot).
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        // Do NOT drain pending; subscriber stays in PENDING_SNAPSHOT.

        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.HALTED,
                /*reasonCode=*/0, /*eventTimeNanos=*/0L);
        drainWriters();

        assertThat(sink.messages).isEmpty();
    }

    @Test
    void onSecurityStateNoOpWhenDepthCacheEmpty() {
        // Bridge skips dispatch entirely when no cache entry is registered.
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));

        bridge.onSecurityState(42, com.soliscode.market.api.TradingState.HALTED,
                /*reasonCode=*/0, /*eventTimeNanos=*/0L);
        drainWriters();

        assertThat(sink.messages).isEmpty();
    }

    @Test
    void onTradeDispatchesIncrementalRefreshToActiveSubscribers() {
        // T-0116: onTrade → 35=X MDEntryType=2 (Trade) for ACTIVE subscribers.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        sink.messages.clear();
        sink.sessionIds.clear();

        bridge.onTrade(42, /*tradeId=*/777L,
                /*price=*/100_5000L, /*quantity=*/250L,
                /*aggressorIsBuy=*/true, /*executionTimeNanos=*/0L);
        drainWriters();

        assertThat(sink.messages).hasSize(1);
        assertThat(sink.messages.get(0)).contains("35=X");
        assertThat(sink.messages.get(0)).contains("55=INST-42");
        assertThat(sink.messages.get(0)).contains("269=2");      // MDEntryType=Trade
        assertThat(sink.messages.get(0)).contains("270=1005000"); // price (raw fixed-point)
        assertThat(sink.messages.get(0)).contains("271=250");    // quantity
    }

    @Test
    void onTradeSkipsPendingSubscribers() {
        // T-0116: PENDING_SNAPSHOT subs do not receive incremental trades —
        // they get the initial snapshot first.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        // Do NOT drain pending; subscriber stays in PENDING_SNAPSHOT.

        bridge.onTrade(42, 1L, 100_0000L, 10L, true, 0L);
        drainWriters();

        assertThat(sink.messages).isEmpty();
    }

    @Test
    void onTradeNoOpWhenDepthCacheEmpty() {
        // Bridge skips dispatch when no cache entry registered for the instrument.
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));

        bridge.onTrade(42, 1L, 100_0000L, 10L, true, 0L);
        drainWriters();

        assertThat(sink.messages).isEmpty();
    }

    @Test
    void onSystemEventFansToAllActiveSessionsOnce() {
        // T-0117: venue-wide fan-out — one 35=h per logged-in session
        // regardless of how many instruments it subscribes to.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        depthCacheStore.register(43, makeEntry(43, "INST-43"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.onSubscribe(QFJ_SID, 43, "MD-B".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        sink.messages.clear();
        sink.sessionIds.clear();

        // SBE eventCode=3 → MARKET_OPEN → FIX 340='2' (Open)
        bridge.onSystemEvent(/*eventCode=*/3, /*eventTimeNanos=*/123L);
        drainWriters();

        // Exactly one 35=h, even though the session has two instrument subs.
        assertThat(sink.messages).hasSize(1);
        assertThat(sink.messages.get(0)).contains("35=h");
        assertThat(sink.messages.get(0)).contains("340=2");
    }

    @Test
    void onSystemEventSkipsPendingSubscribers() {
        // T-0117: PENDING_SNAPSHOT subscribers do not receive 35=h until
        // they transition to ACTIVE via the initial-snapshot drain.
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        // Do NOT drain pending — subscriber stays in PENDING_SNAPSHOT.

        bridge.onSystemEvent(/*eventCode=*/3, /*eventTimeNanos=*/0L);
        drainWriters();

        assertThat(sink.messages).isEmpty();
    }

    @Test
    void onSystemEventMapsAllSbeEventCodes() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        sink.messages.clear();

        // Map each SBE code to its FIX 340 char per locked design.
        for (int[] codes : new int[][] {
                {1, '4'}, // SESSION_START      → PreOpen
                {2, '3'}, // SESSION_END        → Closed
                {3, '2'}, // MARKET_OPEN        → Open
                {4, '3'}, // MARKET_CLOSE       → Closed
                {5, '6'}, // MARKET_STATE_CHANGE → RequestRejected
        }) {
            sink.messages.clear();
            bridge.onSystemEvent(codes[0], 0L);
            drainWriters();
            assertThat(sink.messages).hasSize(1);
            assertThat(sink.messages.get(0))
                    .as("SBE eventCode=%d → FIX 340='%s'", codes[0], (char) codes[1])
                    .contains("340=" + (char) codes[1]);
        }
    }

    @Test
    void onUnsubscribeRemovesFromRegistryAndStopsFurtherDelivery() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();
        sink.messages.clear();

        bridge.onUnsubscribe(QFJ_SID, 42);

        assertThat(subscriptions.subscribersFor(42)).isEmpty();
        assertThat(bridge.trackedSubscriptionCount()).isZero();

        bridge.onBookDelta(42, newDelta(42, 1L));
        drainWriters();
        assertThat(sink.messages).isEmpty();
    }

    @Test
    void onSessionDisconnectClearsAllSessionSubscriptions() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        depthCacheStore.register(43, makeEntry(43, "INST-43"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A1".getBytes(StandardCharsets.US_ASCII));
        bridge.onSubscribe(QFJ_SID, 43, "MD-A2".getBytes(StandardCharsets.US_ASCII));
        assertThat(bridge.trackedSubscriptionCount()).isEqualTo(2);

        bridge.onSessionDisconnect(QFJ_SID);

        assertThat(bridge.trackedSubscriptionCount()).isZero();
        assertThat(subscriptions.subscribersFor(42)).isEmpty();
        assertThat(subscriptions.subscribersFor(43)).isEmpty();
        // Pending initial-snapshot entries from before disconnect remain in the
        // queue (no synthetic cancel mechanism). Drain attempts will skip them
        // because depth-cache entries may still exist but the subscriber is no
        // longer in the registry — the dispatcher's per-subscriber
        // `dispatchInitialSnapshotFor` still encodes, but the writer's
        // `Session.sendToTarget` will fail with `SessionNotFound`. Capture but
        // do not assert wire output for this scenario.
    }

    @Test
    void onSubscribeReturnsFalseWhenSessionHasNoBoundFormatId() {
        final MdFixSubscriber narrowSubscriber = new MdFixSubscriber(
                pluginRegistry, new MdFixSubscriptionRegistry(),
                senderCompId -> Optional.empty());
        final MdFixAcceptorBridge narrowBridge = new MdFixAcceptorBridge(
                dispatcher, narrowSubscriber, depthCacheStore);

        final boolean ok = narrowBridge.onSubscribe(QFJ_SID, 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII));

        assertThat(ok).isFalse();
        assertThat(narrowBridge.pendingInitialSnapshotCount()).isZero();
        assertThat(narrowBridge.trackedSubscriptionCount()).isZero();
    }

    @Test
    void sessionIdTranslationMapsQfjTargetToF038TargetCompId() {
        depthCacheStore.register(42, makeEntry(42, "INST-42"));
        bridge.onSubscribe(QFJ_SID, 42, "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.drainPendingInitialSnapshots();
        drainWriters();

        assertThat(sink.sessionIds).hasSize(1);
        assertThat(sink.sessionIds.get(0).getBeginString()).isEqualTo("FIX.4.4");
        assertThat(sink.sessionIds.get(0).getSenderCompID()).isEqualTo("MARKET");
        assertThat(sink.sessionIds.get(0).getTargetCompID()).isEqualTo("CLIENT-A");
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
        final DepthCacheEntry e = new DepthCacheEntry(8, symbol, java.util.EnumSet.allOf(FieldGroup.class));
        // Seed with one bid + one ask so the encoded snapshot has body content.
        e.applyDelta(simpleDelta(instrumentId, 0, 0, 99_5000L, 10L));
        e.applyDelta(simpleDelta(instrumentId, 0, 1, 100_5000L, 8L));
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
            @Override public long price(final int i) { return 100_5000L; }
            @Override public long quantity(final int i) { return 50L; }
            @Override public int orderCount(final int i) { return 0; }
        };
    }

    private static final class CapturingSink implements MdFixMessageSink {
        private final List<String> messages = new ArrayList<>();
        private final List<SessionID> sessionIds = new ArrayList<>();

        @Override
        public void send(final Message message, final SessionID sessionId) {
            messages.add(message.toString());
            sessionIds.add(sessionId);
        }
    }
}
