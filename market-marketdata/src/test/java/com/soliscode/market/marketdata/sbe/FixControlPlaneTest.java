package com.soliscode.market.marketdata.sbe;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.MutableDirectBuffer;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.marketdata.spi.MdSbeChannelAccess;
import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbeInstrumentRouter;
import com.soliscode.market.marketdata.spi.MdSbePluginRegistry;
import com.soliscode.market.marketdata.spi.MdSbeSecurityStateEvent;
import com.soliscode.market.marketdata.spi.MdSbeSnapshotProvider;
import com.soliscode.market.marketdata.spi.MdSbeSystemEvent;
import com.soliscode.market.marketdata.spi.MdSbeTrade;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for {@link FixControlPlane}. Exercises the contract
/// without standing up a real QFJ acceptor — the QFJ adapter is a thin
/// follow-up that calls into the same methods this test calls.
class FixControlPlaneTest {

    @Test
    void requestSubscribe_authorised_returnsAcceptanceAndRecordsSubscription() {
        CountingPlugin plugin = new CountingPlugin("p", 1, "live");
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(plugin), List.of());
        FixControlPlane cp = new FixControlPlane(registry,
                FixControlPlane.Entitlements.ALLOW_ALL,
                new StubSnapshotProvider(42));
        cp.start();

        FixControlPlane.SubscribeOutcome outcome = cp.requestSubscribe("session-A", 42);

        assertThat(outcome).isInstanceOf(FixControlPlane.SubscribeAcceptance.class);
        FixControlPlane.SubscribeAcceptance acc =
                (FixControlPlane.SubscribeAcceptance) outcome;
        assertThat(acc.channels()).hasSize(1);
        assertThat(acc.channels().get(0).formatId()).isEqualTo("p");
        assertThat(acc.channels().get(0).channelName()).isEqualTo("live");
        assertThat(cp.subscribedInstruments("session-A")).containsExactly(42);
    }

    @Test
    void requestSubscribe_authorised_deliversInitialSnapshot() {
        CountingPlugin plugin = new CountingPlugin("p", 1, "live");
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(plugin), List.of());
        FixControlPlane cp = new FixControlPlane(registry,
                FixControlPlane.Entitlements.ALLOW_ALL,
                new StubSnapshotProvider(42));
        cp.start();

        cp.requestSubscribe("session-A", 42);

        assertThat(plugin.bookChangedCount.get())
                .as("plugin should receive an immediate snapshot on subscribe")
                .isEqualTo(1);
    }

    @Test
    void requestSubscribe_unauthorised_returnsRejectionWithFeature026ReasonCode() {
        CountingPlugin plugin = new CountingPlugin("p", 1, "live");
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(plugin), List.of());
        Set<Integer> denied = new HashSet<>();
        denied.add(42);
        FixControlPlane.Entitlements deny42 = (sess, instId) -> !denied.contains(instId);
        FixControlPlane cp = new FixControlPlane(registry, deny42,
                new StubSnapshotProvider(42));
        cp.start();

        FixControlPlane.SubscribeOutcome outcome = cp.requestSubscribe("session-A", 42);

        assertThat(outcome).isInstanceOf(FixControlPlane.SubscribeRejection.class);
        FixControlPlane.SubscribeRejection rej =
                (FixControlPlane.SubscribeRejection) outcome;
        assertThat(rej.mdReqRejReason())
                .isEqualTo(FixControlPlane.MDREQ_REJ_REASON_UNAUTHORISED);
        assertThat(rej.reasonText()).contains("not authorised");
        assertThat(cp.subscribedInstruments("session-A")).isEmpty();
        assertThat(plugin.bookChangedCount.get()).isZero();
    }

    @Test
    void requestSubscribe_noPluginForInstrument_returnsRejection() {
        // Plugin's router returns null for instrument 99 → no channel.
        CountingPlugin plugin = new CountingPlugin("p", 1, "live");
        plugin.router = id -> id == 42 ? "live" : null;
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(plugin), List.of());
        FixControlPlane cp = new FixControlPlane(registry,
                FixControlPlane.Entitlements.ALLOW_ALL,
                new StubSnapshotProvider(99));
        cp.start();

        FixControlPlane.SubscribeOutcome outcome = cp.requestSubscribe("session-A", 99);

        assertThat(outcome).isInstanceOf(FixControlPlane.SubscribeRejection.class);
        FixControlPlane.SubscribeRejection rej =
                (FixControlPlane.SubscribeRejection) outcome;
        assertThat(rej.mdReqRejReason())
                .isEqualTo(FixControlPlane.MDREQ_REJ_REASON_NO_CHANNEL);
    }

    @Test
    void requestUnsubscribe_removesSubscription_idempotent() {
        CountingPlugin plugin = new CountingPlugin("p", 1, "live");
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(plugin), List.of());
        FixControlPlane cp = new FixControlPlane(registry,
                FixControlPlane.Entitlements.ALLOW_ALL,
                new StubSnapshotProvider(42));
        cp.start();

        cp.requestSubscribe("session-A", 42);
        cp.requestUnsubscribe("session-A", 42);
        assertThat(cp.subscribedInstruments("session-A")).isEmpty();
        // Idempotent
        cp.requestUnsubscribe("session-A", 42);
        assertThat(cp.subscribedInstruments("session-A")).isEmpty();
    }

    @Test
    void channelsFor_returnsAllPluginChannels() {
        CountingPlugin a = new CountingPlugin("a", 1, "live");
        CountingPlugin b = new CountingPlugin("b", 1, "live");
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(a, b), List.of());
        FixControlPlane cp = new FixControlPlane(registry,
                FixControlPlane.Entitlements.ALLOW_ALL,
                new StubSnapshotProvider(42));

        List<MdSbeChannelAccess> channels = cp.channelsFor("session-A");

        assertThat(channels).hasSize(2);
        assertThat(channels.stream().map(MdSbeChannelAccess::formatId).toList())
                .containsExactlyInAnyOrder("a", "b");
    }

    @Test
    void deliverSnapshot_noSnapshotAvailable_doesNotCallPlugin() {
        CountingPlugin plugin = new CountingPlugin("p", 1, "live");
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(plugin), List.of());
        // MdSbeSnapshotProvider that returns null for every instrument.
        FixControlPlane cp = new FixControlPlane(registry,
                FixControlPlane.Entitlements.ALLOW_ALL,
                (instId) -> null);
        cp.start();

        cp.deliverSnapshot("session-A", 42);

        assertThat(plugin.bookChangedCount.get()).isZero();
    }

    @Test
    void deliverSnapshot_pluginThrows_isCaughtAndLogged_perRulePLG6() {
        ThrowingPlugin plugin = new ThrowingPlugin("p", 1, "live");
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(plugin), List.of());
        FixControlPlane cp = new FixControlPlane(registry,
                FixControlPlane.Entitlements.ALLOW_ALL,
                new StubSnapshotProvider(42));
        cp.start();

        // Should not throw — plugin failure is caught.
        cp.deliverSnapshot("session-A", 42);
    }

    @Test
    void startStop_isIdempotent() {
        CountingPlugin plugin = new CountingPlugin("p", 1, "live");
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(plugin), List.of());
        FixControlPlane cp = new FixControlPlane(registry,
                FixControlPlane.Entitlements.ALLOW_ALL,
                new StubSnapshotProvider(42));
        cp.start();
        cp.start();   // no-op
        cp.stop();
        cp.stop();    // no-op
    }

    // ---- test stubs --------------------------------------------------

    private static class CountingPlugin implements MdSbeFormatPlugin {
        final String fmt;
        final int ver;
        final String channelName;
        MdSbeInstrumentRouter router;
        final AtomicInteger bookChangedCount = new AtomicInteger();

        CountingPlugin(final String fmtId, final int verId, final String chName) {
            this.fmt = fmtId;
            this.ver = verId;
            this.channelName = chName;
            this.router = id -> chName;
        }

        @Override public String formatId() { return fmt; }
        @Override public int schemaVersion() { return ver; }
        @Override public List<MdSbeChannelBinding> channels() {
            return List.of(new StubBinding(channelName));
        }
        @Override public MdSbeInstrumentRouter router() { return router; }
        @Override public void start() { /* no-op */ }
        @Override public void stop() { /* no-op */ }
        @Override public void onBookChanged(final BookChanged event) {
            bookChangedCount.incrementAndGet();
        }
        @Override public void onBookDelta(final BookDelta event) { /* no-op */ }
        @Override public void onTrade(final MdSbeTrade trade) { /* no-op */ }
        @Override public void onSecurityState(final MdSbeSecurityStateEvent e) { /* no-op */ }
        @Override public void onSystemEvent(final MdSbeSystemEvent e) { /* no-op */ }
    }

    private static final class ThrowingPlugin extends CountingPlugin {
        ThrowingPlugin(final String fmtId, final int verId, final String chName) {
            super(fmtId, verId, chName);
        }
        @Override public void onBookChanged(final BookChanged event) {
            throw new RuntimeException("simulated plugin failure");
        }
    }

    private static final class StubBinding implements MdSbeChannelBinding {
        private final String channelName;
        StubBinding(final String chName) { this.channelName = chName; }
        @Override public String channelName() { return channelName; }
        @Override public MdSbeTransportKind kind() { return MdSbeTransportKind.AERON_MULTICAST; }
        @Override public long nextSeqNum() { return 0; }
        @Override public void publish(final MutableDirectBuffer buffer,
                                       final int offset, final int length) {
            // no-op
        }
    }

    private static final class StubSnapshotProvider implements MdSbeSnapshotProvider {
        private final int matchInstrumentId;
        StubSnapshotProvider(final int matchId) { this.matchInstrumentId = matchId; }
        @Override public BookChanged bookChangedFor(final int instrumentId) {
            return instrumentId == matchInstrumentId ? new StubBookChanged(instrumentId) : null;
        }
    }

    private record StubBookChanged(int instId) implements BookChanged {
        @Override public int instrumentId() { return instId; }
        @Override public int bidLevelCount() { return 0; }
        @Override public int askLevelCount() { return 0; }
        @Override public long bidPrice(final int level) { return 0; }
        @Override public long bidQuantity(final int level) { return 0; }
        @Override public long askPrice(final int level) { return 0; }
        @Override public long askQuantity(final int level) { return 0; }
    }
}
