package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixmd.spi.events.HaltContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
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

/// T-0216 — what each kind of market-data subscriber receives, and what happens after a frame
/// addressed to it is dropped.
///
/// - Book change published as a delta: an incremental subscriber gets a `35=X`, a full-refresh
///   subscriber gets a `35=W` and never a book `35=X`.
/// - Trade: a trade-print `35=X` only for a subscriber that receives prints; a full-refresh
///   subscriber that asked for trades sees the last trade as an entry of its snapshots.
/// - Halt: a `35=f` for every active subscriber.
/// - Slow consumer: no snapshot is sent in place of a delta merely because frames are queued;
///   after a real drop the venue's policy applies (resync snapshot, disconnect, or nothing).
@Tag("integration")
final class MdFixDeliveryContractTest {

    private static final byte SOH = 0x01;
    private static final int BOOK = SubscriberSnapshot.CONTENT_BOOK;
    private static final int PRINTS = SubscriberSnapshot.CONTENT_TRADE_PRINTS;
    private static final int TRADE_IN_SNAPSHOT = SubscriberSnapshot.CONTENT_TRADE_IN_SNAPSHOT;

    private MdFixPluginRegistry registry;
    private MdFixSubscriptionRegistry subscriptions;
    private MdArtioFixWriterPool writerPool;
    private CaptureRegistry capture;
    private MdFixEventDispatcher dispatcher;
    private Fix44StandardPlugin plugin;
    private StubSnapshotSource snapshotSource;

    @BeforeEach
    void setUp() {
        plugin = new Fix44StandardPlugin();
        registry = mock(MdFixPluginRegistry.class);
        when(registry.pluginAtIndex(0)).thenReturn(plugin);
        when(registry.pluginIndex("fix.4.4.standard")).thenReturn(0);
        when(registry.loadedManifests()).thenReturn(List.of((PluginManifest) plugin.manifest()));

        subscriptions = new MdFixSubscriptionRegistry();
        capture = new CaptureRegistry();
        useWriterQueueOf(64);
        snapshotSource = new StubSnapshotSource();
        snapshotSource.set(42, "INST-42", 200L);
    }

    private void useWriterQueueOf(final int capacity) {
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        writerPool = MdArtioFixWriterPool.create(1, capacity, 64,
                sub -> capture.resolverFor(sub), metrics, 4096, TestArtioFrameSenders.UNSERIALISED);
        dispatcher = new MdFixEventDispatcher(registry, subscriptions, writerPool);
        if (snapshotSource != null) {
            dispatcher.setSnapshotEventSource(snapshotSource);
        }
    }

    // ---------------------------------------------------------------- book change

    @Test
    @DisplayName("book delta incremental subscriber gets x full refresh subscriber gets w")
    void bookDeltaIncrementalSubscriberGetsXFullRefreshSubscriberGetsW() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        addSubscription(42, "CLIENT-B", "MD-B", false, BOOK);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 9L));
        drainWriters();

        assertThat(capture.messages).hasSize(2);
        assertThat(messageFor("MD-A")).contains("35=X").contains("83=9");
        assertThat(messageFor("MD-B")).contains("35=W").contains("83=200").doesNotContain("35=X");
    }

    @Test
    @DisplayName("book delta full refresh subscribers share one snapshot read and get no repeat at the same sequence")
    void bookDeltaFullRefreshSubscribersShareOneSnapshotReadAndGetNoRepeatAtTheSameSequence() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        addSubscription(42, "CLIENT-A", "MD-A", false, BOOK);
        addSubscription(42, "CLIENT-B", "MD-B", false, BOOK);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 9L));
        drainWriters();
        assertThat(capture.messages).hasSize(2).allMatch(m -> m.contains("35=W"));
        assertThat(snapshotSource.callCount.get()).as("book read once per dispatch").isEqualTo(1);

        // The book's sequence has not moved: nothing new to send.
        capture.messages.clear();
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 10L));
        drainWriters();
        assertThat(capture.messages).isEmpty();
    }

    @Test
    @DisplayName("book delta without a snapshot source incremental still flows full refresh gets nothing")
    void bookDeltaWithoutASnapshotSourceIncrementalStillFlowsFullRefreshGetsNothing() {
        dispatcher = new MdFixEventDispatcher(registry, subscriptions, writerPool);
        addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        addSubscription(42, "CLIENT-B", "MD-B", false, BOOK);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 5L));
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X").contains("262=MD-A");
    }

    @Test
    @DisplayName("full book event reaches incremental subscribers too as their new baseline")
    void fullBookEventReachesIncrementalSubscribersTooAsTheirNewBaseline() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        addSubscription(42, "CLIENT-B", "MD-B", false, BOOK);

        dispatcher.dispatchSnapshotFullRefresh(42, snapshotSource.event(42, "INST-42", 300L));
        drainWriters();

        assertThat(capture.messages).hasSize(2).allMatch(m -> m.contains("35=W") && m.contains("83=300"));
    }

    @Test
    @DisplayName("incremental subscriber with frames still queued keeps receiving deltas")
    void incrementalSubscriberWithFramesStillQueuedKeepsReceivingDeltas() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);

        // Three changes arrive before the writer runs. Nothing was lost, so no snapshot.
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 1L));
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 2L));
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 3L));
        assertThat(sub.pendingFrames().get()).isEqualTo(3);
        drainWriters();

        assertThat(capture.messages).hasSize(3).allMatch(m -> m.contains("35=X"));
        assertThat(capture.messages.get(2)).contains("83=3");
        assertThat(sub.pendingFrames().get()).isZero();
        assertThat(dispatcher.resyncSnapshotCount()).isZero();
    }

    @Test
    @DisplayName("initial snapshots are encoded afresh not reused from an earlier dispatch")
    void initialSnapshotsAreEncodedAfreshNotReusedFromAnEarlierDispatch() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        final SubscriberSnapshot first = addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        final SubscriberSnapshot second = addSubscription(43, "CLIENT-B", "MD-B", true, BOOK);

        dispatcher.dispatchInitialSnapshotFor(first, snapshotSource.event(42, "INST-42", 5L));
        dispatcher.dispatchInitialSnapshotFor(second, snapshotSource.event(43, "INST-43", 9L));
        drainWriters();

        assertThat(messageFor("MD-A")).contains("55=INST-42").contains("83=5");
        assertThat(messageFor("MD-B")).contains("55=INST-43").contains("83=9");
    }

    // ---------------------------------------------------------------- trades

    @Test
    @DisplayName("trade print goes only to subscribers that receive prints")
    void tradePrintGoesOnlyToSubscribersThatReceivePrints() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        addSubscription(42, "CLIENT-A", "MD-A", true, BOOK | PRINTS | TRADE_IN_SNAPSHOT);
        addSubscription(42, "CLIENT-B", "MD-B", true, BOOK);
        addSubscription(42, "CLIENT-C", "MD-C", false, BOOK | TRADE_IN_SNAPSHOT);

        dispatcher.dispatchTradePrint(42, tradeEvent(42, "INST-42", 777L));
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X").contains("262=MD-A").contains("269=2").contains("278=777");
    }

    @Test
    @DisplayName("trade full refresh subscriber sees the last trade in its next snapshot")
    void tradeFullRefreshSubscriberSeesTheLastTradeInItsNextSnapshot() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        snapshotSource.lastTrade(777L, 100_500_000_000L, 10L);
        addSubscription(42, "CLIENT-B", "MD-B", false, BOOK);
        addSubscription(42, "CLIENT-C", "MD-C", false, BOOK | TRADE_IN_SNAPSHOT);

        // The book change that accompanies the trade.
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 9L));
        drainWriters();

        assertThat(messageFor("MD-B")).contains("35=W").contains("268=2").doesNotContain("269=2");
        assertThat(messageFor("MD-C")).contains("35=W").contains("268=3")
                .contains("|271=8|269=2|270=100.5|271=10|10=");
    }

    @Test
    @DisplayName("trade trades only full refresh subscriber is sent a snapshot with the trade and no levels")
    void tradeTradesOnlyFullRefreshSubscriberIsSentASnapshotWithTheTradeAndNoLevels() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        snapshotSource.lastTrade(777L, 100_500_000_000L, 10L);
        addSubscription(42, "CLIENT-T", "MD-T", false, TRADE_IN_SNAPSHOT);

        dispatcher.dispatchTradePrint(42, tradeEvent(42, "INST-42", 777L));
        drainWriters();
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W").contains("268=1").contains("269=2")
                .doesNotContain("269=0").doesNotContain("269=1");

        // A book change is none of its business.
        capture.messages.clear();
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 9L));
        drainWriters();
        assertThat(capture.messages).isEmpty();
    }

    // ---------------------------------------------------------------- halt

    @Test
    @DisplayName("halt status goes to every active subscriber")
    void haltStatusGoesToEveryActiveSubscriber() {
        addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        addSubscription(42, "CLIENT-B", "MD-B", false, BOOK);

        dispatcher.dispatchSecurityStatus(42, statusEvent(42, "INST-42", 2));
        drainWriters();

        assertThat(capture.messages).hasSize(2).allMatch(m -> m.contains("35=f") && m.contains("326=2"));
    }

    // ---------------------------------------------------------------- slow consumer

    @Test
    @DisplayName("resync after drop one snapshot then deltas again")
    void resyncAfterDropOneSnapshotThenDeltasAgain() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        // A writer thread could not send a delta (connection pushed back).
        sub.recordDroppedFrame(FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 7L));
        drainWriters();
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).as("resync snapshot in place of the delta")
                .contains("35=W").contains("83=200");
        assertThat(sub.hasDroppedFrames()).isFalse();
        assertThat(dispatcher.resyncSnapshotCount()).isEqualTo(1);

        capture.messages.clear();
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 201L));
        drainWriters();
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X").contains("83=201");
    }

    @Test
    @DisplayName("resync after drop a full writer queue is a drop and a quiet instrument is still resynchronised")
    void resyncAfterDropAFullWriterQueueIsADropAndAQuietInstrumentIsStillResynchronised() {
        useWriterQueueOf(2);
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 1L));
        assertThat(sub.hasDroppedFrames()).isFalse();
        // Keep publishing without the writer running until its queue is full.
        long seq = 2L;
        while (!sub.hasDroppedFrames() && seq < 64L) {
            dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", seq++));
        }
        assertThat(sub.hasDroppedFrames()).as("a full writer queue drops the frame").isTrue();

        drainWriters();
        capture.messages.clear();
        // No further book change arrives; the service pass resynchronises the subscriber.
        assertThat(dispatcher.serviceDroppedFrames()).isEqualTo(1);
        drainWriters();
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=W").contains("83=200");
        assertThat(dispatcher.serviceDroppedFrames()).as("nothing left to do").isZero();
    }

    @Test
    @DisplayName("resync after drop a lost status message is replaced by the current status")
    void resyncAfterDropALostStatusMessageIsReplacedByTheCurrentStatus() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        dispatcher.setInitialStatusSource(instrumentId -> statusEvent(instrumentId, "INST-42", 17));
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        sub.recordDroppedFrame(FrameSlot.MSG_TYPE_SECURITY_STATUS);

        assertThat(dispatcher.serviceDroppedFrames()).isEqualTo(1);
        drainWriters();

        assertThat(capture.messages).hasSize(2);
        assertThat(capture.messages.get(0)).contains("35=W");
        assertThat(capture.messages.get(1)).contains("35=f").contains("326=17");
    }

    @Test
    @DisplayName("disconnect policy names the session once and sends no snapshot")
    void disconnectPolicyNamesTheSessionOnceAndSendsNoSnapshot() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        dispatcher.setSlowConsumerPolicy(MarketDataProfile.SlowConsumerPolicy.DISCONNECT);
        final List<SubscriberSnapshot> disconnected = new ArrayList<>();
        dispatcher.setSlowConsumerDisconnector(disconnected::add);
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        sub.recordDroppedFrame(FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 7L));
        drainWriters();

        assertThat(disconnected).containsExactly(sub);
        assertThat(capture.messages).isEmpty();
        assertThat(dispatcher.slowConsumerDisconnectCount()).isEqualTo(1);
        assertThat(dispatcher.serviceDroppedFrames()).isZero();
    }

    @Test
    @DisplayName("client recovers policy the stream continues with a hole")
    void clientRecoversPolicyTheStreamContinuesWithAHole() {
        dispatcher.setSnapshotEventSource(snapshotSource);
        dispatcher.setSlowConsumerPolicy(MarketDataProfile.SlowConsumerPolicy.CLIENT_RECOVERS);
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A", true, BOOK);
        sub.recordDroppedFrame(FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 7L));
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X").contains("83=7");
        assertThat(sub.hasDroppedFrames()).isFalse();
        assertThat(dispatcher.resyncSnapshotCount()).isZero();
    }

    private String messageFor(final String mdReqId) {
        return capture.messages.stream().filter(m -> m.contains("262=" + mdReqId)).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void drainWriters() {
        for (int w = 0; w < writerPool.size(); w++) {
            writerPool.writerAt(w).drainPending();
        }
    }

    private SubscriberSnapshot addSubscription(
            final int instrumentId, final String targetCompId, final String mdReqId,
            final boolean incremental, final int content) {
        final Session session = new Session(targetCompId, "MARKET", 1,
                SessionType.MARKET_DATA, Set.of(), false, false, 0L, 0L);
        final SubscriberSnapshot sub = new SubscriberSnapshot(
                session, 0,
                new SessionStateHolder(SessionState.ACTIVE),
                null, mdReqId.getBytes(StandardCharsets.US_ASCII),
                subscriptions.nextEpoch(), incremental,
                "8=FIX.4.4".getBytes(StandardCharsets.US_ASCII), new byte[0], content);
        subscriptions.subscribe(instrumentId, sub);
        capture.bind(session);
        return sub;
    }

    private static IncrementalRefreshEvent deltaEvent(
            final int instrumentId, final String symbol, final long rptSeq) {
        final long[][] entries = { { 0, 0, 100_500_000_000L, 50 } };
        return new IncrementalRefreshEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return symbol; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public BookDelta delta() {
                return new BookDelta() {
                    @Override public long sequenceNumber() { return rptSeq; }
                    @Override public int instrumentId() { return instrumentId; }
                    @Override public int entryCount() { return entries.length; }
                    @Override public int side(final int i) { return (int) entries[i][0]; }
                    @Override public int updateAction(final int i) { return (int) entries[i][1]; }
                    @Override public long price(final int i) { return entries[i][2]; }
                    @Override public long quantity(final int i) { return entries[i][3]; }
                    @Override public int orderCount(final int i) { return 0; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static TradePrintEvent tradeEvent(final int instrumentId, final String symbol, final long tradeId) {
        return new TradePrintEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return symbol; }
            @Override public long rptSeq() { return tradeId; }
            @Override public FillEvent fill() { return new FillEvent(0L, 0L, 0, 0, 0, 0L, 0L, 0L); }
            @Override public long price() { return 100_500_000_000L; }
            @Override public long quantity() { return 10L; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static SecurityStatusEvent statusEvent(final int instrumentId, final String symbol, final int status) {
        return new SecurityStatusEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return symbol; }
            @Override public long rptSeq() { return 0L; }
            @Override public int tradingStatus() { return status; }
            @Override public int haltReason() { return 0; }
            @Override public HaltContext halt() { return null; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    /// Stub snapshot source — returns a fixed event for one instrument, null
    /// for others. Counts callsites so tests can assert encode-once semantics.
    private static final class StubSnapshotSource implements SnapshotEventSource {
        final AtomicInteger callCount = new AtomicInteger();
        private int armedInstrumentId = -1;
        private String armedSymbol = "";
        private long armedRptSeq;
        private long tradeId;
        private long tradePrice;
        private long tradeQuantity;

        void set(final int instrumentId, final String symbol, final long rptSeq) {
            this.armedInstrumentId = instrumentId;
            this.armedSymbol = symbol;
            this.armedRptSeq = rptSeq;
        }

        void lastTrade(final long id, final long price, final long quantity) {
            this.tradeId = id;
            this.tradePrice = price;
            this.tradeQuantity = quantity;
        }

        SnapshotEvent event(final int instrumentId, final String symbol, final long rptSeq) {
            set(instrumentId, symbol, rptSeq);
            callCount.decrementAndGet();
            return java.util.Objects.requireNonNull(snapshotFor(instrumentId));
        }

        @Override
        public @Nullable SnapshotEvent snapshotFor(final int instrumentId) {
            callCount.incrementAndGet();
            if (instrumentId != armedInstrumentId) {
                return null;
            }
            final int instId = instrumentId;
            final String sym = armedSymbol;
            final long seq = armedRptSeq;
            return new SnapshotEvent() {
                @Override public int instrumentId() { return instId; }
                @Override public CharSequence symbol() { return sym; }
                @Override public long rptSeq() { return seq; }
                @Override public BookChanged depth() {
                    return new BookChanged() {
                        @Override public int instrumentId() { return instId; }
                        @Override public int bidLevelCount() { return 1; }
                        @Override public int askLevelCount() { return 1; }
                        @Override public long bidPrice(final int level) { return 99_500_000_000L; }
                        @Override public long bidQuantity(final int level) { return 10L; }
                        @Override public long askPrice(final int level) { return 100_500_000_000L; }
                        @Override public long askQuantity(final int level) { return 8L; }
                    };
                }
                @Override public long sendingTimeNanos() { return 0L; }
                @Override public OptionalInt haltStatus() { return OptionalInt.empty(); }
                @Override public Object pluginLocalState() { return null; }
                @Override public long lastTradeId() { return tradeId; }
                @Override public long lastTradePrice() { return tradePrice; }
                @Override public long lastTradeQuantity() { return tradeQuantity; }
            };
        }
    }

    /// Maps F-038 [Session] → mock Artio Session. Captures every
    /// `trySend`'s wire bytes (SOH → '|').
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
                messages.add(new String(bytes, StandardCharsets.US_ASCII)
                        .replace((char) SOH, '|'));
                seqOut++;
                return 1024L;
            }).when(s).trySend(any(DirectBuffer.class),
                    anyInt(), anyInt(), anyInt(), anyLong());
            return s;
        }
    }
}
