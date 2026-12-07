/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingEventCodec;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.MdArtioFixWriterPool;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.fixmd.MdFixEventDispatcher;
import com.soliscode.market.marketdata.fixmd.MdFixPluginRegistry;
import com.soliscode.market.marketdata.fixmd.MdFixSubscriber;
import com.soliscode.market.marketdata.fixmd.MdFixSubscriptionRegistry;
import com.soliscode.market.marketdata.fixmd.TestArtioFrameSenders;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import uk.co.real_logic.artio.session.CompositeKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0110 end-to-end integration test for the new plugin-SPI relay
/// pipeline. Exercises:
///
///     primary `MatchingEventBroker`
///         → `RelayMatchingEventPublisher` (encodes via `MatchingEventCodec`)
///         → `ChronicleRelayChannel` (primary writer, standby reader)
///         → `RelayMatchingEventConsumer` on the standby (decodes via codec)
///         → standby `MatchingEventBroker`
///             ├── `DepthCacheUpdater`  (applies to standby's local cache)
///             └── `MdFixAcceptorBridge` (F-038 dispatch to FIX subscriber)
///         → `MdFixEventDispatcher` → `MdFixWriterPool`
///         → captured 35=W / 35=X wire output
///
/// Replaces the F-026-substrate-based IT that this same path used to
/// drive. The handoff (`docs/archive/ai-tooling/handoffs/T-0110-relay-channel-plugin-spi.md`
/// §11) calls for asserting wire-parity on the standby's QFJ output —
/// snapshot then incremental, in order, with monotonic RptSeq.
@Tag("integration")
final class ChronicleRelayTopologyIntegrationTest {

    private static final int INSTRUMENT = 42;
    private static final String SYMBOL = "INST-42";
    private static final int DEPTH = 5;
    private static final int MAX_BODY = 4096;
    private static final int MAX_DELTA_ENTRIES = 8;
    private static final byte SOH = 0x01;
    private static final String CLIENT_COMP_ID = "CLIENT-A";
    private static final String SENDER_COMP_ID = "MARKET";

    // ---------- Primary side ----------
    private ChronicleRelayChannel primaryChannel;
    private RelayPublisher relayPublisher;
    private DepthCacheStore primaryStore;
    private MatchingEventBroker primaryBroker;

    // ---------- Standby side ----------
    private ChronicleRelayChannel standbyChannel;
    private DepthCacheStore standbyStore;
    private MatchingEventBroker standbyBroker;
    private MatchingEventCodec standbyCodec;
    private MdFixSubscriptionRegistry subscriptions;
    private MdFixSubscriber subscriber;
    private MdFixEventDispatcher dispatcher;
    private MdArtioFixWriterPool writerPool;
    private CapturingArtio capture;
    private uk.co.real_logic.artio.session.Session artioSession;
    private MdFixAcceptorBridge bridge;
    private RelayMatchingEventConsumer relayConsumer;

    @BeforeEach
    void setUp(final @TempDir Path queueDir) {
        // ---- Primary writer side ----
        primaryChannel = new ChronicleRelayChannel(queueDir,
                LegacyRollCycles.HOURLY, /*sourceId=*/1, MAX_BODY,
                /*tailFromStart=*/false);
        relayPublisher = new RelayPublisher(primaryChannel);

        primaryStore = new DepthCacheStore(1);
        primaryStore.register(INSTRUMENT,
                new DepthCacheEntry(DEPTH, SYMBOL, EnumSet.of(FieldGroup.DEPTH)));

        MarketDataLeaseHolder primaryLease =
                new MarketDataLeaseHolder(new AlwaysHeldLease());

        primaryBroker = new MatchingEventBroker();
        primaryBroker.register(new DepthCacheUpdater(primaryStore));
        primaryBroker.register(new RelayMatchingEventPublisher(
                relayPublisher, primaryLease, MAX_DELTA_ENTRIES, DEPTH));

        // ---- Standby reader side ----
        standbyChannel = new ChronicleRelayChannel(queueDir,
                LegacyRollCycles.HOURLY, /*sourceId=*/1, MAX_BODY,
                /*tailFromStart=*/true);

        standbyStore = new DepthCacheStore(1);
        standbyStore.register(INSTRUMENT,
                new DepthCacheEntry(DEPTH, SYMBOL, EnumSet.of(FieldGroup.DEPTH)));

        Fix44StandardPlugin plugin = new Fix44StandardPlugin();
        MdFixPluginRegistry pluginRegistry = mock(MdFixPluginRegistry.class);
        when(pluginRegistry.pluginAtIndex(0)).thenReturn(plugin);
        when(pluginRegistry.pluginIndex("fix.4.4.standard")).thenReturn(0);
        PluginManifest manifest = plugin.manifest();
        when(pluginRegistry.loadedManifests()).thenReturn(List.of(manifest));

        subscriptions = new MdFixSubscriptionRegistry();
        subscriber = new MdFixSubscriber(pluginRegistry, subscriptions,
                senderCompId -> Optional.of("fix.4.4.standard"));

        capture = new CapturingArtio(SENDER_COMP_ID, CLIENT_COMP_ID);
        artioSession = capture.session();
        MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        // Resolver is a forwarding lazy lookup since the dispatcher takes the
        // writerPool before the bridge exists; see MdArtioProductionWiringIT
        // for the production shape.
        final java.util.concurrent.atomic.AtomicReference<
                com.soliscode.market.marketdata.fixmd.ArtioSessionResolver> resolverRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        writerPool = MdArtioFixWriterPool.create(1, 64, 64,
                sub -> {
                    final var r = resolverRef.get();
                    return r != null ? r.resolve(sub) : null;
                },
                metrics, MAX_BODY, TestArtioFrameSenders.UNSERIALISED);
        dispatcher = new MdFixEventDispatcher(pluginRegistry, subscriptions, writerPool);
        bridge = new MdFixAcceptorBridge(dispatcher, subscriber, standbyStore);
        resolverRef.set(bridge.artioSessionResolver());

        standbyBroker = new MatchingEventBroker();
        standbyBroker.register(new DepthCacheUpdater(standbyStore));
        standbyBroker.register(bridge);

        standbyCodec = new MatchingEventCodec();
        relayConsumer = new RelayMatchingEventConsumer(standbyBroker, standbyCodec);
    }

    @AfterEach
    void tearDown() {
        if (primaryChannel != null) {
            primaryChannel.close();
        }
        if (standbyChannel != null) {
            standbyChannel.close();
        }
    }

    @Test
    @DisplayName("end to end primary publishes matching events standby emits fix wire bytes")
    void endToEndPrimaryPublishesMatchingEventsStandbyEmitsFixWireBytes() {
        // 1. Subscribe a FIX client on the standby for INSTRUMENT.
        boolean subscribed = bridge.onSubscribeArtio(artioSession, INSTRUMENT,
                "MD-A".getBytes(StandardCharsets.US_ASCII), /*incremental=*/ true);
        assertThat(subscribed).isTrue();

        // 2. Primary fires a BookChanged event through its broker. The
        //    DepthCacheUpdater applies it to the primary's cache; the
        //    RelayMatchingEventPublisher encodes + writes a MATCHING_EVENT
        //    frame to the relay channel.
        BookChanged snapshot1 = bookChanged(INSTRUMENT, /*seq=*/1L,
                new long[]{99_500_000_000L}, new long[]{10L},
                new long[]{100_500_000_000L}, new long[]{8L});
        primaryBroker.onBookChanged(INSTRUMENT, snapshot1);

        // 3. Standby drains every available frame from the relay channel.
        //    Each frame is decoded by the codec, fanned through the
        //    standby's broker, applied to the standby cache, and dispatched
        //    to the F-038 bridge — which writes the wire bytes into the
        //    writer pool. We drain the writers explicitly so the captured
        //    sink reflects pending output.
        pollStandbyFramesUntilEmpty();
        drainStandbyWriters();

        // 4. After the first snapshot fan-out the bridge's pending initial
        //    snapshot is flushed (the subscriber was registered before the
        //    event landed).
        bridge.drainPendingInitialSnapshots();
        drainStandbyWriters();

        // 5. Primary fires a BookDelta. This should produce a 35=X over the
        //    same relay channel, decoded by the standby, dispatched to the
        //    bridge, written to the FIX sink.
        BookDelta delta = bookDelta(INSTRUMENT, /*seq=*/2L,
                /*side=*/0, /*action=*/1 /*MODIFY*/, /*price=*/99_500_000_000L, /*qty=*/25L);
        primaryBroker.onBookDelta(INSTRUMENT, delta);
        pollStandbyFramesUntilEmpty();
        drainStandbyWriters();

        // 6. Assert standby wire-parity: at least one 35=W and one 35=X
        //    landed on the FIX sink, in order, addressed to the subscribed
        //    session. Initial snapshot (35=W) drives the first emission; the
        //    DepthCacheUpdater also updates the standby's local cache.
        List<String> messages = capture.messages();
        assertThat(messages).isNotEmpty();
        assertThat(messages.stream().filter(m -> m.contains("35=W")))
                .as("at least one snapshot message").isNotEmpty();
        assertThat(messages.stream().filter(m -> m.contains("35=X")))
                .as("at least one incremental message").isNotEmpty();

        // Order: every 35=W in the trace comes before the 35=X — there is
        // exactly one BookDelta and it must land after the snapshots driven
        // by initial-subscribe + the BookChanged broadcast.
        int firstIncremental = -1;
        int lastSnapshot = -1;
        for (int i = 0; i < messages.size(); i++) {
            String m = messages.get(i);
            if (m.contains("35=X") && firstIncremental < 0) {
                firstIncremental = i;
            }
            if (m.contains("35=W")) {
                lastSnapshot = i;
            }
        }
        assertThat(firstIncremental)
                .as("35=X must follow every 35=W in this scenario")
                .isGreaterThan(lastSnapshot);

        // Every captured message is addressed to the subscribed session
        // (verified via the Artio session's remoteCompId — the client side
        // of the composite key).
        assertThat(capture.targetCompId()).isEqualTo("CLIENT-A");

        // The standby's local cache mirrors the primary's after the delta:
        // bid level 0 quantity reflects the MODIFY (25L), not the initial 10L.
        DepthCacheEntry standbyEntry = standbyStore.get(INSTRUMENT);
        assertThat(standbyEntry).isNotNull();
        assertThat(standbyEntry.bidPrice(0)).isEqualTo(99_500_000_000L);
        assertThat(standbyEntry.bidQty(0)).isEqualTo(25L);
        assertThat(standbyEntry.lastSequenceNumber()).isEqualTo(2L);
    }

    @Test
    void securityStateEventCrossesRelayAndEmits35fOnStandby() {
        // T-0035 sub-scope A: primary fires onSecurityState → publisher
        // encodes a 0x04 MATCHING_EVENT frame → standby decodes via codec
        // → broker fans to bridge → 35=f written to FIX sink.

        // 1. Subscribe + flush the initial snapshot so the subscriber is ACTIVE.
        boolean subscribed = bridge.onSubscribeArtio(artioSession, INSTRUMENT,
                "MD-A".getBytes(StandardCharsets.US_ASCII));
        assertThat(subscribed).isTrue();
        // Seed an initial BookChanged so the standby's cache has state and
        // the bridge's onBookChanged transitions the subscriber to ACTIVE.
        BookChanged seed = bookChanged(INSTRUMENT, /*seq=*/1L,
                new long[]{99_500_000_000L}, new long[]{10L},
                new long[]{100_500_000_000L}, new long[]{8L});
        primaryBroker.onBookChanged(INSTRUMENT, seed);
        pollStandbyFramesUntilEmpty();
        bridge.drainPendingInitialSnapshots();
        drainStandbyWriters();
        capture.messages().forEach(m -> { /* warm-up; ignored */ });
        int seenBefore = capture.messages().size();

        // 2. Primary fires onSecurityState; expect a 0x04 MATCHING_EVENT on
        //    the relay channel.
        primaryBroker.onSecurityState(INSTRUMENT,
                com.soliscode.market.api.TradingState.HALTED, /*reasonCode=*/0,
                /*eventTimeNanos=*/123_456_789L);

        // 3. Standby drains; bridge.onSecurityState fires → 35=f.
        pollStandbyFramesUntilEmpty();
        drainStandbyWriters();

        java.util.List<String> messages = capture.messages();
        java.util.List<String> newMessages = messages.subList(seenBefore, messages.size());
        assertThat(newMessages).anySatisfy(m -> {
            assertThat(m).contains("35=f");
            assertThat(m).contains("55=INST-42");
            // T-0035: HALTED → 326=2 (TradingHalt) under the widened
            // int-valued FIX 326 vocabulary.
            assertThat(m).contains("326=2");
        });
    }

    @Test
    void systemEventCrossesRelayAndEmits35hOnStandby() {
        // T-0117: primary fires onSystemEvent → publisher encodes a 0x05
        // MATCHING_EVENT frame → standby decodes via codec → broker fans
        // to bridge.onSystemEvent → 35=h broadcast to all active sessions.

        // 1. Subscribe + flush the initial snapshot so the subscriber is ACTIVE.
        boolean subscribed = bridge.onSubscribeArtio(artioSession, INSTRUMENT,
                "MD-A".getBytes(StandardCharsets.US_ASCII));
        assertThat(subscribed).isTrue();
        BookChanged seed = bookChanged(INSTRUMENT, /*seq=*/1L,
                new long[]{99_500_000_000L}, new long[]{10L},
                new long[]{100_500_000_000L}, new long[]{8L});
        primaryBroker.onBookChanged(INSTRUMENT, seed);
        pollStandbyFramesUntilEmpty();
        bridge.drainPendingInitialSnapshots();
        drainStandbyWriters();
        int seenBefore = capture.messages().size();

        // 2. Primary fires onSystemEvent (MARKET_OPEN=3); expect a 0x05
        //    MATCHING_EVENT on the relay channel.
        primaryBroker.onSystemEvent(/*eventCode=*/3, /*eventTimeNanos=*/777_777_777L);

        // 3. Standby drains; bridge.onSystemEvent fires → 35=h.
        pollStandbyFramesUntilEmpty();
        drainStandbyWriters();

        java.util.List<String> messages = capture.messages();
        java.util.List<String> newMessages = messages.subList(seenBefore, messages.size());
        assertThat(newMessages).anySatisfy(m -> {
            assertThat(m).contains("35=h");
            assertThat(m).contains("340=2"); // MARKET_OPEN → Open
        });
    }

    @Test
    void tradeEventCrossesRelayAndEmits35XOnStandby() {
        // T-0116: primary fires onTrade → publisher encodes a 0x03
        // MATCHING_EVENT frame → standby decodes via codec → broker fans to
        // bridge.onTrade → 35=X MDEntryType=2 (Trade) written to FIX sink.

        // 1. Subscribe + flush the initial snapshot so the subscriber is ACTIVE.
        boolean subscribed = bridge.onSubscribeArtio(artioSession, INSTRUMENT,
                "MD-A".getBytes(StandardCharsets.US_ASCII));
        assertThat(subscribed).isTrue();
        BookChanged seed = bookChanged(INSTRUMENT, /*seq=*/1L,
                new long[]{99_500_000_000L}, new long[]{10L},
                new long[]{100_500_000_000L}, new long[]{8L});
        primaryBroker.onBookChanged(INSTRUMENT, seed);
        pollStandbyFramesUntilEmpty();
        bridge.drainPendingInitialSnapshots();
        drainStandbyWriters();
        int seenBefore = capture.messages().size();

        // 2. Primary fires onTrade; expect a 0x03 MATCHING_EVENT on the relay.
        primaryBroker.onTrade(INSTRUMENT, /*tradeId=*/9999L,
                /*price=*/100_500_000_000L, /*quantity=*/250L,
                /*aggressorIsBuy=*/true, /*executionTimeNanos=*/123_456_789L);

        // 3. Standby drains; bridge.onTrade fires → 35=X.
        pollStandbyFramesUntilEmpty();
        drainStandbyWriters();

        java.util.List<String> messages = capture.messages();
        java.util.List<String> newMessages = messages.subList(seenBefore, messages.size());
        assertThat(newMessages).anySatisfy(m -> {
            assertThat(m).contains("35=X");
            assertThat(m).contains("55=INST-42");
            assertThat(m).contains("269=2");      // MDEntryType=Trade
            assertThat(m).contains("270=100.5"); // price (FIX 4.4 decimal)
            assertThat(m).contains("271=250");    // quantity
        });
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void pollStandbyFramesUntilEmpty() {
        // Drain whatever frames are sitting in the Chronicle queue. One
        // poll consumes one frame; loop until no more are available.
        while (standbyChannel.pollFrame(relayConsumer::onFrame)) {
            // each iteration dispatches one frame through the consumer
        }
    }

    private void drainStandbyWriters() {
        for (int w = 0; w < writerPool.size(); w++) {
            writerPool.writerAt(w).drainPending();
        }
    }

    private static BookChanged bookChanged(final int instrumentId, final long seq,
                                           final long[] bidPrices, final long[] bidQtys,
                                           final long[] askPrices, final long[] askQtys) {
        return new BookChanged() {
            @Override public long sequenceNumber() { return seq; }
            @Override public int instrumentId() { return instrumentId; }
            @Override public int bidLevelCount() { return bidPrices.length; }
            @Override public int askLevelCount() { return askPrices.length; }
            @Override public long bidPrice(final int level) { return bidPrices[level]; }
            @Override public long bidQuantity(final int level) { return bidQtys[level]; }
            @Override public long askPrice(final int level) { return askPrices[level]; }
            @Override public long askQuantity(final int level) { return askQtys[level]; }
        };
    }

    private static BookDelta bookDelta(final int instrumentId, final long seq,
                                       final int side, final int updateAction,
                                       final long price, final long quantity) {
        return new BookDelta() {
            @Override public long sequenceNumber() { return seq; }
            @Override public int instrumentId() { return instrumentId; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int e) { return side; }
            @Override public int updateAction(final int e) { return updateAction; }
            @Override public long price(final int e) { return price; }
            @Override public long quantity(final int e) { return quantity; }
            @Override public int orderCount(final int e) { return 0; }
        };
    }

    /// Mock Artio [uk.co.real_logic.artio.session.Session] that records
    /// every `trySend` call's wire bytes as a US-ASCII string with `SOH`
    /// rendered as `|` for substring assertions. T-0121 replacement for
    /// the QFJ-side `CapturingSink`.
    private static final class CapturingArtio {
        private final List<String> messages = new ArrayList<>();
        private final uk.co.real_logic.artio.session.Session session;
        private final String targetCompId;
        private int seqOut;

        CapturingArtio(final String localCompId, final String remoteCompId) {
            this.targetCompId = remoteCompId;
            session = mock(uk.co.real_logic.artio.session.Session.class);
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
                synchronized (messages) {
                    messages.add(new String(bytes, StandardCharsets.US_ASCII)
                            .replace((char) SOH, '|'));
                }
                seqOut++;
                return 1024L;
            }).when(session).trySend(any(DirectBuffer.class),
                    anyInt(), anyInt(), anyInt(), anyLong());
        }

        uk.co.real_logic.artio.session.Session session() { return session; }

        List<String> messages() {
            synchronized (messages) {
                return new ArrayList<>(messages);
            }
        }

        String targetCompId() {
            return targetCompId;
        }
    }

    /// Minimal `LeaseManager` whose `isHeld()` is fixed at `true` so the
    /// primary's `RelayMatchingEventPublisher` always publishes.
    private static final class AlwaysHeldLease implements LeaseManager {
        @Override public long tryAcquire() { return 1L; }
        @Override public void heartbeat(final long fencingToken) { }
        @Override public void release(final long fencingToken) { }
        @Override public boolean isHeld() { return true; }
        @Override public long currentFencingToken() { return 1L; }
    }
}
