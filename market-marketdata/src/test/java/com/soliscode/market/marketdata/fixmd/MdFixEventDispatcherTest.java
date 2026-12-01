/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.plugin.PluginApiVersion;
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

/// End-to-end fan-out test for `MdFixEventDispatcher` (T-0109 sub-scope E.3 /
/// `substrate-refactor-design.md §4–§5`). Wires a real `Fix44StandardPlugin`,
/// a real `MdFixSubscriptionRegistry`, and the Artio writer pool with a
/// per-subscriber capturing [uk.co.real_logic.artio.session.Session]; asserts
/// that each dispatch method correctly (a) skips empty subscriber lists;
/// (b) encodes once per plugin per event; (c) routes per-subscriber slots
/// through the writer pool with the correct splice metadata, msgType, and
/// initialSnapshot flag; (d) honours `PENDING_SNAPSHOT` ordering —
/// incremental refresh skips PENDING subs; snapshots deliver to PENDING
/// subs as initial snapshots.
///
/// T-0121 Step 5/6: ported from the QFJ `MdFixWriterPool` + `MdFixMessageSink`
/// shape to `MdArtioFixWriterPool` + capturing Artio Session so the QFJ
/// classes can retire.
final class MdFixEventDispatcherTest {

    private static final byte SOH = 0x01;

    private MdFixPluginRegistry registry;
    private MdFixSubscriptionRegistry subscriptions;
    private CaptureRegistry capture;
    private MdArtioFixWriterPool writerPool;
    private MdFixEventDispatcher dispatcher;
    private Fix44StandardPlugin plugin;

    @BeforeEach
    void setUp() {
        plugin = new Fix44StandardPlugin();
        registry = mock(MdFixPluginRegistry.class);
        when(registry.pluginAtIndex(0)).thenReturn(plugin);
        when(registry.pluginIndex("fix.4.4.standard")).thenReturn(0);
        final PluginManifest manifest = plugin.manifest();
        when(registry.loadedManifests()).thenReturn(List.of(manifest));

        subscriptions = new MdFixSubscriptionRegistry();
        capture = new CaptureRegistry();
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        writerPool = MdArtioFixWriterPool.create(1, 64, 64,
                sub -> capture.resolverFor(sub),
                metrics, 4096, TestArtioFrameSenders.UNSERIALISED);
        dispatcher = new MdFixEventDispatcher(registry, subscriptions, writerPool);
    }

    @Test
    void dispatchOnInstrumentWithNoSubscribersIsNoOp() {
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 1L));
        drainAllWriters();
        assertThat(capture.messages).isEmpty();
    }

    @Test
    void incrementalRefreshFansOutToActiveSubscribers() {
        final SubscriberSnapshot subA = addSubscription(42, "CLIENT-A", "MD-A", SessionState.ACTIVE);
        final SubscriberSnapshot subB = addSubscription(42, "CLIENT-B", "MD-B", SessionState.ACTIVE);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 7L));
        drainAllWriters();

        assertThat(capture.messages).hasSize(2);
        final List<String> mdReqIds = capture.messages.stream()
                .map(m -> m.substring(m.indexOf("262=") + 4, m.indexOf('|', m.indexOf("262="))))
                .toList();
        assertThat(mdReqIds).containsExactlyInAnyOrder("MD-A", "MD-B");
        assertThat(capture.messages).allSatisfy(wire -> {
            assertThat(wire).contains("35=X");
            assertThat(wire).contains("83=7");
            assertThat(wire).contains("55=INST-42");
        });
        assertThat(subA.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
        assertThat(subB.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void incrementalRefreshSkipsPendingSnapshotSubscribers() {
        addSubscription(42, "CLIENT-A", "MD-A", SessionState.ACTIVE);
        addSubscription(42, "CLIENT-B", "MD-B", SessionState.PENDING_SNAPSHOT);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 9L));
        drainAllWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("262=MD-A");
        assertThat(capture.messages.get(0)).doesNotContain("262=MD-B");
    }

    @Test
    void snapshotDeliversToAllAndFlipsPendingToActive() {
        final SubscriberSnapshot subActive =
                addSubscription(42, "CLIENT-A", "MD-A", SessionState.ACTIVE);
        final SubscriberSnapshot subPending =
                addSubscription(42, "CLIENT-B", "MD-B", SessionState.PENDING_SNAPSHOT);

        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 100L));
        drainAllWriters();

        assertThat(capture.messages).hasSize(2);
        assertThat(capture.messages).allSatisfy(wire -> assertThat(wire).contains("35=W"));
        assertThat(subPending.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
        assertThat(subActive.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void dispatchInitialSnapshotForDeliversToSingleSubscriberAndFlipsPendingToActive() {
        final SubscriberSnapshot subPending =
                addSubscription(42, "CLIENT-B", "MD-B", SessionState.PENDING_SNAPSHOT);
        addSubscription(42, "CLIENT-A", "MD-A", SessionState.ACTIVE);

        dispatcher.dispatchInitialSnapshotFor(subPending, snapshotEvent(42, "INST-42", 5L));
        drainAllWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("262=MD-B");
        assertThat(capture.messages.get(0)).doesNotContain("262=MD-A");
        assertThat(subPending.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void tradePrintDispatchedToActiveSubscribersAs35X() {
        addSubscription(42, "CLIENT-A", "MD-A", SessionState.ACTIVE);

        final FillEvent fill = new FillEvent(1L, 99L, 11, 42, 0, 100_5000L, 10L, 20260520L);
        dispatcher.dispatchTradePrint(42, tradeEvent(42, "INST-42", 15L, fill));
        drainAllWriters();

        assertThat(capture.messages).hasSize(1);
        final String wire = capture.messages.get(0);
        assertThat(wire).contains("35=X");
        assertThat(wire).contains("262=MD-A");
        assertThat(wire).contains("55=INST-42");
        assertThat(wire).contains("269=2"); // MDEntryType=2 (Trade)
    }

    @Test
    void encodeOncePerPluginAcrossSubscribers() {
        final CountingPlugin counting = new CountingPlugin(plugin);
        when(registry.pluginAtIndex(0)).thenReturn(counting);
        dispatcher = new MdFixEventDispatcher(registry, subscriptions, writerPool);

        addSubscription(42, "CLIENT-A", "MD-A", SessionState.ACTIVE);
        addSubscription(42, "CLIENT-B", "MD-B", SessionState.ACTIVE);
        addSubscription(42, "CLIENT-C", "MD-C", SessionState.ACTIVE);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 1L));
        drainAllWriters();

        assertThat(capture.messages).hasSize(3);
        assertThat(counting.incrementalEncodeCount).isEqualTo(1);
    }

    @Test
    void sliceSafetyPerSubscriberSlotIsIndependentOfDispatcherBuffer() {
        addSubscription(42, "CLIENT-A", "MD-A", SessionState.ACTIVE);
        addSubscription(43, "CLIENT-A", "MD-A2", SessionState.ACTIVE);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 1L));
        dispatcher.dispatchIncrementalRefresh(43, deltaEvent(43, "INST-43", 2L));
        drainAllWriters();

        assertThat(capture.messages).hasSize(2);
        assertThat(capture.messages.get(0)).contains("55=INST-42");
        assertThat(capture.messages.get(0)).contains("83=1");
        assertThat(capture.messages.get(1)).contains("55=INST-43");
        assertThat(capture.messages.get(1)).contains("83=2");
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /// Synchronously drain every writer's queue on the current thread.
    /// T-0259 — per-session conflation: a conflated subscriber is left out of the per-event
    /// fan-out and is sent the latest book at its own interval, only when the book has changed
    /// since the last one it was sent. An unconflated subscriber on the same instrument still
    /// gets every update.
    @Test
    @DisplayName("a conflated subscriber gets the latest book at its interval an unconflated one every update")
    void aConflatedSubscriberGetsTheLatestBookAtItsIntervalAnUnconflatedOneEveryUpdate() {
        addSubscription(42, "CLIENT-A", "MD-A", SessionState.ACTIVE);
        final SubscriberSnapshot conflated = addSubscription(42, "CLIENT-B", "MD-B", SessionState.ACTIVE, false);
        conflated.conflationIntervalNanos(1_000_000_000L);
        final long[] bookSeq = {8L};
        final SnapshotEventSource source = id -> snapshotEvent(42, "INST-42", bookSeq[0]);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 7L));
        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 8L));
        drainAllWriters();
        assertThat(capture.messages).as("each update, to the unconflated subscriber only")
                .hasSize(2).allSatisfy(wire -> assertThat(wire).contains("262=MD-A"));
        capture.messages.clear();

        long now = 5_000_000_000L;
        assertThat(dispatcher.flushConflated(source, now)).isEqualTo(1);
        assertThat(dispatcher.flushConflated(source, now + 500_000_000L)).as("within the interval").isZero();
        assertThat(dispatcher.flushConflated(source, now + 1_100_000_000L)).as("the book has not changed").isZero();
        bookSeq[0] = 9L;
        assertThat(dispatcher.flushConflated(source, now + 1_500_000_000L))
                .as("changed, but the interval since the last check has not passed").isZero();
        assertThat(dispatcher.flushConflated(source, now + 2_200_000_000L)).isEqualTo(1);
        drainAllWriters();

        assertThat(capture.messages).hasSize(2).allSatisfy(wire -> {
            assertThat(wire).contains("35=W");
            assertThat(wire).contains("262=MD-B");
        });
    }

    private void drainAllWriters() {
        for (int w = 0; w < writerPool.size(); w++) {
            writerPool.writerAt(w).drainPending();
        }
    }

    private SubscriberSnapshot addSubscription(
            final int instrumentId, final String targetCompId, final String mdReqId,
            final SessionState initialState) {
        return addSubscription(instrumentId, targetCompId, mdReqId, initialState, true);
    }

    private SubscriberSnapshot addSubscription(
            final int instrumentId, final String targetCompId, final String mdReqId,
            final SessionState initialState, final boolean incremental) {
        final Session session = new Session(targetCompId, "MARKET", 1,
                SessionType.MARKET_DATA, Set.of(), false, false, 0L, 0L);
        final SubscriberSnapshot sub = new SubscriberSnapshot(
                session, 0, new SessionStateHolder(initialState), null,
                mdReqId.getBytes(StandardCharsets.US_ASCII),
                subscriptions.nextEpoch(), incremental);
        subscriptions.subscribe(instrumentId, sub);
        capture.bind(session);
        return sub;
    }

    private static IncrementalRefreshEvent deltaEvent(
            final int instrumentId, final String symbol, final long rptSeq) {
        final int[][] entries = { { 0, 0, 100_5000, 50 } };
        return new IncrementalRefreshEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return symbol; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public BookDelta delta() {
                return new BookDelta() {
                    @Override public long sequenceNumber() { return rptSeq; }
                    @Override public int instrumentId() { return instrumentId; }
                    @Override public int entryCount() { return entries.length; }
                    @Override public int side(final int i) { return entries[i][0]; }
                    @Override public int updateAction(final int i) { return entries[i][1]; }
                    @Override public long price(final int i) { return entries[i][2]; }
                    @Override public long quantity(final int i) { return entries[i][3]; }
                    @Override public int orderCount(final int i) { return 0; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static SnapshotEvent snapshotEvent(
            final int instrumentId, final String symbol, final long rptSeq) {
        final long[][] bids = { { 99_5000, 10 } };
        final long[][] asks = { { 100_5000, 8 } };
        return new SnapshotEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return symbol; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public BookChanged depth() {
                return new BookChanged() {
                    @Override public int instrumentId() { return instrumentId; }
                    @Override public int bidLevelCount() { return bids.length; }
                    @Override public int askLevelCount() { return asks.length; }
                    @Override public long bidPrice(final int level) { return bids[level][0]; }
                    @Override public long bidQuantity(final int level) { return bids[level][1]; }
                    @Override public long askPrice(final int level) { return asks[level][0]; }
                    @Override public long askQuantity(final int level) { return asks[level][1]; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public java.util.OptionalInt haltStatus() { return java.util.OptionalInt.empty(); }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static TradePrintEvent tradeEvent(
            final int instrumentId, final String symbol, final long rptSeq, final FillEvent fill) {
        return new TradePrintEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return symbol; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public FillEvent fill() { return fill; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    /// Maps F-038 [Session] → mock Artio [uk.co.real_logic.artio.session.Session].
    /// The shared `messages` list records every trySend's wire bytes (SOH → '|').
    private static final class CaptureRegistry {
        final List<String> messages = new ArrayList<>();
        private final Map<Session, uk.co.real_logic.artio.session.Session> bound = new HashMap<>();
        private int seqOut;

        void bind(final Session f038) {
            bound.computeIfAbsent(f038, this::mockArtioSession);
        }

        uk.co.real_logic.artio.session.Session resolverFor(final SubscriberSnapshot subscriber) {
            return bound.get(subscriber.session());
        }

        private uk.co.real_logic.artio.session.Session mockArtioSession(final Session f038) {
            final uk.co.real_logic.artio.session.Session s =
                    mock(uk.co.real_logic.artio.session.Session.class);
            final CompositeKey key = mock(CompositeKey.class);
            when(key.localCompId()).thenReturn(f038.senderCompId());
            when(key.remoteCompId()).thenReturn(f038.targetCompId());
            when(s.compositeKey()).thenReturn(key);
            when(s.id()).thenReturn((long) f038.targetCompId().hashCode());
            when(s.isActive()).thenReturn(true);
            when(s.lastSentMsgSeqNum()).thenAnswer(inv -> seqOut);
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
            }).when(s).trySend(any(DirectBuffer.class),
                    anyInt(), anyInt(), anyInt(), anyLong());
            return s;
        }
    }

    /// Plugin wrapper that counts per-method invocations.
    private static final class CountingPlugin implements MdFixFormatPlugin {
        private final MdFixFormatPlugin delegate;
        private int incrementalEncodeCount;

        CountingPlugin(final MdFixFormatPlugin delegateArg) {
            this.delegate = delegateArg;
        }

        @Override
        public String pluginApiVersion() {
            return PluginApiVersion.CURRENT;
        }

        @Override public PluginManifest manifest() { return delegate.manifest(); }
        @Override public java.io.InputStream dictionarySource() throws java.io.IOException {
            return delegate.dictionarySource();
        }
        @Override public void start(final com.soliscode.market.api.fixmd.spi.StartupContext ctx) throws Exception {
            delegate.start(ctx);
        }
        @Override public void stop() throws Exception { delegate.stop(); }

        @Override
        public int encodeIncrementalRefreshBody(
                final IncrementalRefreshEvent event, final byte[] buf, final int offset) {
            incrementalEncodeCount++;
            return delegate.encodeIncrementalRefreshBody(event, buf, offset);
        }
        @Override
        public int encodeSnapshotFullRefreshBody(
                final SnapshotEvent event, final byte[] buf, final int offset) {
            return delegate.encodeSnapshotFullRefreshBody(event, buf, offset);
        }
        @Override
        public int encodeTradePrintBody(
                final TradePrintEvent event, final byte[] buf, final int offset) {
            return delegate.encodeTradePrintBody(event, buf, offset);
        }
        @Override
        public int encodeSecurityStatusBody(
                final com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent event,
                final byte[] buf, final int offset) {
            return delegate.encodeSecurityStatusBody(event, buf, offset);
        }
        @Override
        public int encodeTradingSessionStatusBody(
                final com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent event,
                final byte[] buf, final int offset) {
            return delegate.encodeTradingSessionStatusBody(event, buf, offset);
        }
        @Override
        public Object parseDialectMdReqExtensions(
                final Session session,
                final com.soliscode.market.api.fixmd.spi.MdRequestView request) {
            return delegate.parseDialectMdReqExtensions(session, request);
        }
        @Override
        public int encodeMdRequestReject(
                final Session session,
                final com.soliscode.market.api.fixmd.spi.MdRejectReason reason,
                final CharSequence mdReqId, final byte[] outBuf, final int outOffset) {
            return delegate.encodeMdRequestReject(session, reason, mdReqId, outBuf, outOffset);
        }
        @Override
        public int lastMdReqIdSpliceOffset() {
            return delegate.lastMdReqIdSpliceOffset();
        }
    }

    @SuppressWarnings("unused")
    private static Collection<PluginManifest> singletonManifests(final PluginManifest manifest) {
        return Arrays.asList(manifest);
    }
}
