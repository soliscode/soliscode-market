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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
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

/// Verifies the pre-overflow coalesce gate (`substrate-refactor-design.md §5`):
/// when a subscriber's `pendingFrames > 0` and a `SnapshotEventSource` is
/// configured, an incoming `BookDelta` for that subscriber is upgraded to a
/// `35=W` snapshot in place of the `35=X` delta. Subscribers with
/// `pendingFrames == 0` (writer caught up) continue to receive deltas.
@Tag("integration")
final class MdFixCoalesceUpgradeTest {

    private static final byte SOH = 0x01;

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
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        writerPool = MdArtioFixWriterPool.create(1, 64, 64,
                sub -> capture.resolverFor(sub), metrics, 4096);

        dispatcher = new MdFixEventDispatcher(registry, subscriptions, writerPool);
        snapshotSource = new StubSnapshotSource();
        dispatcher.setSnapshotEventSource(snapshotSource);
    }

    @Test
    void deltaDispatchOnCaughtUpSubscriberSendsDelta() {
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A");
        // pendingFrames == 0 → no upgrade.
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 7L));
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X");
        assertThat(sub.pendingFrames().get()).isZero(); // drained
    }

    @Test
    void deltaDispatchUpgradesToSnapshotWhenWriterBehind() {
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A");
        // Simulate writer behind: bump pendingFrames manually (the dispatcher
        // normally does this on successful offer; in production a real
        // back-pressure scenario keeps pendingFrames > 0 between events).
        sub.pendingFrames().incrementAndGet();
        snapshotSource.set(42, "INST-42", 100L);

        // Incoming DELTA — should upgrade to SNAPSHOT.
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 7L));
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0))
                .as("DELTA upgraded to SNAPSHOT under back-pressure")
                .contains("35=W");
        assertThat(capture.messages.get(0)).doesNotContain("35=X");
        // The upgrade SNAPSHOT used the snapshot source's rptSeq (not the
        // incoming delta's rptSeq).
        assertThat(capture.messages.get(0)).contains("83=100");
    }

    @Test
    void deltaDispatchFallsBackToDeltaWhenSnapshotSourceReturnsNull() {
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A");
        sub.pendingFrames().incrementAndGet();
        // Snapshot source returns null (no depth-cache entry).
        snapshotSource.clear();

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 7L));
        drainWriters();

        assertThat(capture.messages).hasSize(1);
        // No snapshot available → fall back to delta.
        assertThat(capture.messages.get(0)).contains("35=X");
        assertThat(capture.messages.get(0)).contains("83=7");
    }

    @Test
    void mixedSubscribersOnSameInstrumentRouteSeparately() {
        // Two subscribers: one caught up (gets delta), one behind (gets snapshot).
        final SubscriberSnapshot caughtUp = addSubscription(42, "CLIENT-A", "MD-A");
        final SubscriberSnapshot behind = addSubscription(42, "CLIENT-B", "MD-B");
        behind.pendingFrames().incrementAndGet();
        snapshotSource.set(42, "INST-42", 200L);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 9L));
        drainWriters();

        assertThat(capture.messages).hasSize(2);
        // Match by MDReqID to figure out which is which.
        final String forA = capture.messages.stream()
                .filter(m -> m.contains("262=MD-A")).findFirst().orElseThrow();
        final String forB = capture.messages.stream()
                .filter(m -> m.contains("262=MD-B")).findFirst().orElseThrow();
        assertThat(forA).contains("35=X");
        assertThat(forA).contains("83=9");
        assertThat(forB).contains("35=W");
        assertThat(forB).contains("83=200");

        // caughtUp had pendingFrames == 0; bumped to 1 by offer, then back to 0 by writer drain.
        assertThat(caughtUp.pendingFrames().get()).isZero();
        // behind started at 1, bumped to 2 by offer, then back to 1 by writer drain.
        assertThat(behind.pendingFrames().get()).isEqualTo(1);
    }

    @Test
    void pendingFramesIncrementedOnOfferAndDecrementedOnSend() {
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A");
        assertThat(sub.pendingFrames().get()).isZero();

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 1L));
        // Before drain: counter should be 1.
        assertThat(sub.pendingFrames().get()).isEqualTo(1);

        drainWriters();
        // After drain: counter back to 0.
        assertThat(sub.pendingFrames().get()).isZero();
    }

    @Test
    void upgradeUsesSnapshotEventSourceOnceEvenWithMultipleBehindSubscribers() {
        // Three subscribers all behind on the same instrument; the dispatcher
        // should consult the snapshot source exactly ONCE for the instrument
        // (snapshot is encoded once per plugin too).
        addSubscription(42, "CLIENT-A", "MD-A").pendingFrames().incrementAndGet();
        addSubscription(42, "CLIENT-B", "MD-B").pendingFrames().incrementAndGet();
        addSubscription(42, "CLIENT-C", "MD-C").pendingFrames().incrementAndGet();
        snapshotSource.set(42, "INST-42", 300L);

        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 11L));
        drainWriters();

        assertThat(capture.messages).hasSize(3);
        assertThat(capture.messages).allMatch(m -> m.contains("35=W") && m.contains("83=300"));
        assertThat(snapshotSource.callCount.get())
                .as("snapshotSource consulted once per dispatch cycle")
                .isEqualTo(1);
    }

    @Test
    void noSnapshotSourceConfiguredFallsBackToDeltaEvenUnderBackPressure() {
        dispatcher.setSnapshotEventSource(null);
        final SubscriberSnapshot sub = addSubscription(42, "CLIENT-A", "MD-A");
        sub.pendingFrames().incrementAndGet();

        // Should never see "Cannot invoke null" — the upgrade gate guards against
        // a null source.
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 5L));
        drainWriters();

        // No coalesce → delta delivered as-is.
        assertThat(capture.messages).hasSize(1);
        assertThat(capture.messages.get(0)).contains("35=X");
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
            final int instrumentId, final String targetCompId, final String mdReqId) {
        final Session session = new Session(targetCompId, "MARKET", 1,
                SessionType.MARKET_DATA, Set.of(), false, false, 0L, 0L);
        final SubscriberSnapshot sub = new SubscriberSnapshot(
                session, 0,
                new SessionStateHolder(SessionState.ACTIVE),
                null, mdReqId.getBytes(StandardCharsets.US_ASCII),
                subscriptions.nextEpoch());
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

    /// Stub snapshot source — returns a fixed event for one instrument, null
    /// for others. Counts callsites so tests can assert encode-once semantics.
    private static final class StubSnapshotSource implements SnapshotEventSource {
        final AtomicInteger callCount = new AtomicInteger();
        private int armedInstrumentId = -1;
        private String armedSymbol = "";
        private long armedRptSeq;

        void set(final int instrumentId, final String symbol, final long rptSeq) {
            this.armedInstrumentId = instrumentId;
            this.armedSymbol = symbol;
            this.armedRptSeq = rptSeq;
        }

        void clear() {
            this.armedInstrumentId = -1;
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
                        @Override public long bidPrice(final int level) { return 99_5000L; }
                        @Override public long bidQuantity(final int level) { return 10L; }
                        @Override public long askPrice(final int level) { return 100_5000L; }
                        @Override public long askQuantity(final int level) { return 8L; }
                    };
                }
                @Override public long sendingTimeNanos() { return 0L; }
                @Override public OptionalInt haltStatus() { return OptionalInt.empty(); }
                @Override public Object pluginLocalState() { return null; }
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
