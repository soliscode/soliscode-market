/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0121 — covers [MdFixAcceptorBridge]'s Artio-shaped subscribe /
/// unsubscribe / disconnect callbacks introduced for Step 3 of the
/// QFJ → Artio migration.
final class MdFixAcceptorBridgeArtioTest {

    private MdFixPluginRegistry pluginRegistry;
    private MdFixSubscriptionRegistry subscriptions;
    private MdFixSubscriber subscriber;
    private MdFixAcceptorBridge bridge;
    private Session artioSession;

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

        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        // Bridge tests don't exercise outbound delivery — a no-op resolver
        // is sufficient. Outbound is covered by MdArtioFixWriterTest +
        // MdArtioProductionWiringIT.
        final MdArtioFixWriterPool writerPool = MdArtioFixWriterPool.create(
                1, 64, 64, sub -> null, metrics, 4096, TestArtioFrameSenders.UNSERIALISED);
        final MdFixEventDispatcher dispatcher = new MdFixEventDispatcher(
                pluginRegistry, subscriptions, writerPool);
        bridge = new MdFixAcceptorBridge(dispatcher, subscriber, new DepthCacheStore(8));

        artioSession = mockArtioSession(7L, "MARKET", "CLIENT-A");
    }

    @Test
    void onSubscribeArtioRegistersInF038RegistryAndEnqueuesInitialSnapshot() {
        final boolean ok = bridge.onSubscribeArtio(artioSession, 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII));

        assertThat(ok).isTrue();
        assertThat(subscriptions.subscribersFor(42)).hasSize(1);
        assertThat(bridge.pendingInitialSnapshotCount()).isEqualTo(1);
        assertThat(bridge.trackedSubscriptionCount()).isEqualTo(1);
    }

    /// T-0259 — a session's own conflation interval applies to it, the venue's to the others; a
    /// conflated session is subscribed for full refreshes, its subscription carries the interval.
    @Test
    @DisplayName("a sessions own conflation applies to its subscriptions the venues to the rest")
    void aSessionsOwnConflationAppliesToItsSubscriptionsTheVenuesToTheRest() {
        bridge.configureProfile(new MarketDataProfile(MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT,
                500_000_000L, /*conflation=*/ 0L, 0L, 0, MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE,
                MarketDataProfile.RecoveryMode.RESUBSCRIBE, 0, MarketDataProfile.ReplayRequestCarrier.AUTO));
        bridge.setSessionConflation(compId -> "CLIENT-A".equals(compId) ? 200_000_000L : -1L);
        final Session other = mockArtioSession(8L, "MARKET", "CLIENT-B");

        assertThat(bridge.conflationNanosFor(artioSession)).isEqualTo(200_000_000L);
        assertThat(bridge.conflationNanosFor(other)).as("the venue's: none").isZero();
        assertThat(bridge.offers(artioSession, true)).isFalse();
        assertThat(bridge.offers(other, true)).isTrue();

        bridge.onSubscribeArtio(artioSession, 42, "MD-A".getBytes(StandardCharsets.US_ASCII), true);
        final SubscriberSnapshot sub = subscriptions.subscribersFor(42)[0];
        assertThat(sub.conflationIntervalNanos()).isEqualTo(200_000_000L);
        assertThat(sub.incremental()).as("served full refreshes").isFalse();
    }

    @Test
    void artioSessionResolverReturnsRegisteredSessionForSubscriber() {
        bridge.onSubscribeArtio(artioSession, 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII));

        final SubscriberSnapshot snap = subscriptions.subscribersFor(42)[0];
        final ArtioSessionResolver resolver = bridge.artioSessionResolver();

        assertThat(resolver.resolve(snap))
                .as("resolver returns the Artio session bound at subscribe time")
                .isSameAs(artioSession);
    }

    @Test
    void onUnsubscribeArtioRemovesTrackedSubscription() {
        bridge.onSubscribeArtio(artioSession, 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII));

        bridge.onUnsubscribeArtio(artioSession, 42);

        assertThat(subscriptions.subscribersFor(42))
                .as("subscription removed").isEmpty();
        assertThat(bridge.trackedSubscriptionCount()).isZero();
    }

    @Test
    void onSessionDisconnectArtioDropsAllSubscriptionsAndResolverEntry() {
        bridge.onSubscribeArtio(artioSession, 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.onSubscribeArtio(artioSession, 99,
                "MD-B".getBytes(StandardCharsets.US_ASCII));
        final SubscriberSnapshot snap42 = subscriptions.subscribersFor(42)[0];

        bridge.onSessionDisconnectArtio(artioSession);

        assertThat(subscriptions.subscribersFor(42)).isEmpty();
        assertThat(subscriptions.subscribersFor(99)).isEmpty();
        assertThat(bridge.trackedSubscriptionCount()).isZero();
        assertThat(bridge.artioSessionResolver().resolve(snap42))
                .as("resolver cleared on disconnect").isNull();
    }

    @Test
    void multipleSessionsCoexistInResolver() {
        final Session other = mockArtioSession(8L, "MARKET", "CLIENT-B");

        bridge.onSubscribeArtio(artioSession, 42,
                "MD-A".getBytes(StandardCharsets.US_ASCII));
        bridge.onSubscribeArtio(other, 42,
                "MD-B".getBytes(StandardCharsets.US_ASCII));

        final SubscriberSnapshot[] subs = subscriptions.subscribersFor(42);
        assertThat(subs).hasSize(2);

        final ArtioSessionResolver resolver = bridge.artioSessionResolver();
        // The two snapshots resolve back to their respective Artio sessions.
        // Match by sender/target on the F-038 Session to pick the right one.
        for (final SubscriberSnapshot s : subs) {
            final Session resolved = resolver.resolve(s);
            assertThat(resolved).isNotNull();
            if ("CLIENT-A".equals(s.session().targetCompId())) {
                assertThat(resolved).isSameAs(artioSession);
            } else {
                assertThat(resolved).isSameAs(other);
            }
        }
    }

    private static Session mockArtioSession(final long sessionId,
                                             final String senderCompId,
                                             final String targetCompId) {
        final Session s = mock(Session.class);
        final CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(senderCompId);
        when(key.remoteCompId()).thenReturn(targetCompId);
        when(s.compositeKey()).thenReturn(key);
        when(s.id()).thenReturn(sessionId);
        return s;
    }
}
