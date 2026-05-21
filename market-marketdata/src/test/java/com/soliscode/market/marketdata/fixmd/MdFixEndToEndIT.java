package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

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

import quickfix.Message;
import quickfix.SessionID;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// End-to-end integration test for the F-038 wire-activation path
/// (T-0109 sub-scope E.5). Wires the full F-038 plumbing — dialect-resolver →
/// `MdFixSubscriber` → `MdFixSubscriptionRegistry` → `MdFixEventDispatcher` →
/// `MdFixWriterPool` → `MdFixMessageSink` — with a real `Fix44StandardPlugin`
/// and a capturing sink. Asserts that a subscribed session receives the correct
/// spliced FIX wire bytes after a matching-layer event flows through the
/// dispatcher, and that the `PENDING_SNAPSHOT` → `ACTIVE` transition fires
/// on the initial snapshot.
@Tag("integration")
final class MdFixEndToEndIT {

    private static final String FORMAT_ID = "fix.4.4.standard";

    private MdFixPluginRegistry pluginRegistry;
    private MdFixSubscriptionRegistry subscriptions;
    private MdFixSubscriber subscriber;
    private MdFixEventDispatcher dispatcher;
    private MdFixWriterPool writerPool;
    private CapturingSink sink;

    @BeforeEach
    void setUp() {
        final Fix44StandardPlugin plugin = new Fix44StandardPlugin();
        final PluginManifest manifest = plugin.manifest();
        pluginRegistry = mock(MdFixPluginRegistry.class);
        when(pluginRegistry.pluginAtIndex(0)).thenReturn(plugin);
        when(pluginRegistry.pluginIndex(FORMAT_ID)).thenReturn(0);
        when(pluginRegistry.loadedManifests()).thenReturn(List.of(manifest));

        subscriptions = new MdFixSubscriptionRegistry();

        // SenderCompID → formatId resolver. The session's targetCompId (the
        // client side) is the inbound Logon's SenderCompID per session-record
        // conventions.
        subscriber = new MdFixSubscriber(pluginRegistry, subscriptions,
                senderCompId -> "CLIENT-A".equals(senderCompId)
                        ? Optional.of(FORMAT_ID)
                        : Optional.empty());

        sink = new CapturingSink();
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        writerPool = MdFixWriterPool.create(1, 64, 64, pluginRegistry, sink, metrics, 8192);

        dispatcher = new MdFixEventDispatcher(pluginRegistry, subscriptions, writerPool);
    }

    @Test
    void subscribeThenDispatchSnapshotDeliversWireBytesAndFlipsToActive() {
        final Session client = clientSession("CLIENT-A");
        final byte[] mdReqId = "MD-CLIENT-A".getBytes(StandardCharsets.US_ASCII);

        final Optional<SubscriberSnapshot> subOpt =
                subscriber.subscribe(client, 42, mdReqId, null);
        assertThat(subOpt).isPresent();
        final SubscriberSnapshot sub = subOpt.get();
        assertThat(sub.stateHolder().state()).isEqualTo(SessionState.PENDING_SNAPSHOT);

        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 100L));
        drainAllWriters();

        assertThat(sink.messages).hasSize(1);
        final String wire = sink.messages.get(0);
        assertThat(wire).contains("35=W");
        assertThat(wire).contains("262=MD-CLIENT-A");
        assertThat(wire).contains("55=INST-42");
        assertThat(wire).contains("83=100");
        assertThat(sink.sessionIds.get(0).getBeginString()).isEqualTo("FIX.4.4");
        assertThat(sink.sessionIds.get(0).getSenderCompID()).isEqualTo("MARKET");
        assertThat(sink.sessionIds.get(0).getTargetCompID()).isEqualTo("CLIENT-A");

        // Initial snapshot delivered → subscriber flipped to ACTIVE.
        assertThat(sub.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void subscribeThenDispatchIncrementalSkipsPendingThenDeliversAfterSnapshot() {
        final Session client = clientSession("CLIENT-A");
        subscriber.subscribe(client, 42, "MD-CLIENT-A".getBytes(StandardCharsets.US_ASCII), null);

        // First delta arrives while subscriber is PENDING_SNAPSHOT → skipped.
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 1L));
        drainAllWriters();
        assertThat(sink.messages).as("PENDING subscriber must not receive 35=X").isEmpty();

        // Snapshot delivers → subscriber flips to ACTIVE.
        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 2L));
        drainAllWriters();
        assertThat(sink.messages).hasSize(1);
        assertThat(sink.messages.get(0)).contains("35=W");

        // Next delta now delivered.
        dispatcher.dispatchIncrementalRefresh(42, deltaEvent(42, "INST-42", 3L));
        drainAllWriters();
        assertThat(sink.messages).hasSize(2);
        assertThat(sink.messages.get(1)).contains("35=X");
        assertThat(sink.messages.get(1)).contains("83=3");
    }

    @Test
    void multipleSubscribersReceiveFanOutWithDistinctMdReqIds() {
        subscriber.subscribe(clientSession("CLIENT-A"), 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII), null);
        subscriber.subscribe(clientSession("CLIENT-A"), 42,
                "MD-A2".getBytes(StandardCharsets.US_ASCII), null);

        // The subscription registry keys by (instrumentId, targetCompId), so a
        // second subscribe with the same targetCompId replaces the first.
        // To have two distinct subscribers we need two different targetCompIds.
        // Reset and try with two different sessions.
        subscriptions.removeSession(clientSession("CLIENT-A"));
        subscriber = new MdFixSubscriber(pluginRegistry, subscriptions,
                senderCompId -> Optional.of(FORMAT_ID));

        subscriber.subscribe(clientSession("CLIENT-A"), 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII), null);
        subscriber.subscribe(clientSession("CLIENT-B"), 42,
                "MD-B".getBytes(StandardCharsets.US_ASCII), null);

        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 100L));
        drainAllWriters();

        assertThat(sink.messages).hasSize(2);
        assertThat(sink.messages).anyMatch(m -> m.contains("262=MD-A"));
        assertThat(sink.messages).anyMatch(m -> m.contains("262=MD-B"));
    }

    @Test
    void unsubscribeStopsFurtherDelivery() {
        final Session client = clientSession("CLIENT-A");
        subscriber.subscribe(client, 42, "MD-A".getBytes(StandardCharsets.US_ASCII), null);

        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 1L));
        drainAllWriters();
        assertThat(sink.messages).hasSize(1);

        subscriber.unsubscribe(client, 42);

        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 2L));
        drainAllWriters();
        assertThat(sink.messages).as("after unsubscribe, no further messages").hasSize(1);
    }

    @Test
    void disconnectStopsAllFurtherDeliveryForSession() {
        final Session client = clientSession("CLIENT-A");
        subscriber.subscribe(client, 42, "MD-A".getBytes(StandardCharsets.US_ASCII), null);
        subscriber.subscribe(client, 43, "MD-A2".getBytes(StandardCharsets.US_ASCII), null);

        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 1L));
        dispatcher.dispatchSnapshotFullRefresh(43, snapshotEvent(43, "INST-43", 1L));
        drainAllWriters();
        assertThat(sink.messages).hasSize(2);

        subscriber.onSessionDisconnect(client);

        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 2L));
        dispatcher.dispatchSnapshotFullRefresh(43, snapshotEvent(43, "INST-43", 2L));
        drainAllWriters();
        assertThat(sink.messages).as("after disconnect, no further messages").hasSize(2);
    }

    @Test
    void subscribeFailsWhenSessionHasNoFormatIdBinding() {
        // Resolver returns empty for unknown senderCompID.
        final Session unknown = clientSession("UNKNOWN");
        final Optional<SubscriberSnapshot> result = subscriber.subscribe(
                unknown, 42, "MD-X".getBytes(StandardCharsets.US_ASCII), null);

        assertThat(result).isEmpty();
        assertThat(subscriptions.subscribersFor(42)).isEmpty();

        // Subsequent dispatch is a no-op for this instrument.
        dispatcher.dispatchSnapshotFullRefresh(42, snapshotEvent(42, "INST-42", 1L));
        drainAllWriters();
        assertThat(sink.messages).isEmpty();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void drainAllWriters() {
        for (int w = 0; w < writerPool.size(); w++) {
            writerPool.writerAt(w).drainPending();
        }
    }

    private static Session clientSession(final String targetCompId) {
        return new Session(targetCompId, "MARKET", 1, SessionType.MARKET_DATA, Set.of(),
                false, false, 0L, 0L);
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
