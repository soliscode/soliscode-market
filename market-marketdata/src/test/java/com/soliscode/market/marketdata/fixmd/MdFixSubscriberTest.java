package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Verifies `MdFixSubscriber` resolves a session's `formatId` (via the supplied
/// resolver function), translates it to a dense plugin index, and registers a
/// [SubscriberSnapshot] in `PENDING_SNAPSHOT` state on the subscription registry.
/// Also covers the lookup-miss paths (no formatId bound, formatId not loaded)
/// and the unsubscribe / disconnect delegation.
final class MdFixSubscriberTest {

    private static final String FORMAT_ID = "fix.4.4.standard";

    private static final Session SESSION = new Session(
            "CLIENT-A", "MARKET", 1, SessionType.MARKET_DATA, Set.of(),
            false, false, 0L, 0L);

    private MdFixPluginRegistry pluginRegistry;
    private MdFixSubscriptionRegistry subscriptions;
    private Function<String, Optional<String>> formatIdResolver;
    private MdFixSubscriber subscriber;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        pluginRegistry = mock(MdFixPluginRegistry.class);
        subscriptions = new MdFixSubscriptionRegistry();
        formatIdResolver = mock(Function.class);
        subscriber = new MdFixSubscriber(pluginRegistry, subscriptions, formatIdResolver);
    }

    @Test
    void subscribeResolvesFormatIdAndRegistersPendingSnapshot() {
        when(formatIdResolver.apply("CLIENT-A")).thenReturn(Optional.of(FORMAT_ID));
        when(pluginRegistry.pluginIndex(FORMAT_ID)).thenReturn(3);

        final byte[] mdReqId = "MD-A".getBytes(StandardCharsets.US_ASCII);
        final Optional<SubscriberSnapshot> result =
                subscriber.subscribe(SESSION, 42, mdReqId, /*pluginLocalState=*/ null);

        assertThat(result).isPresent();
        final SubscriberSnapshot snap = result.get();
        assertThat(snap.session()).isEqualTo(SESSION);
        assertThat(snap.pluginIndex()).isEqualTo(3);
        assertThat(snap.stateHolder().state()).isEqualTo(SessionState.PENDING_SNAPSHOT);
        assertThat(snap.mdReqId()).isEqualTo(mdReqId);
        assertThat(subscriptions.subscribersFor(42)).contains(snap);
    }

    @Test
    void subscribeCarriesThroughPluginLocalState() {
        when(formatIdResolver.apply("CLIENT-A")).thenReturn(Optional.of(FORMAT_ID));
        when(pluginRegistry.pluginIndex(FORMAT_ID)).thenReturn(0);

        final Object dialectState = new Object();
        final Optional<SubscriberSnapshot> result = subscriber.subscribe(
                SESSION, 42, "MD-A".getBytes(StandardCharsets.US_ASCII), dialectState);

        assertThat(result).isPresent();
        assertThat(result.get().pluginLocalState()).isSameAs(dialectState);
    }

    @Test
    void subscribeReturnsEmptyWhenNoFormatIdBoundToSession() {
        when(formatIdResolver.apply("CLIENT-A")).thenReturn(Optional.empty());

        final Optional<SubscriberSnapshot> result = subscriber.subscribe(
                SESSION, 42, "MD-A".getBytes(StandardCharsets.US_ASCII), null);

        assertThat(result).isEmpty();
        assertThat(subscriptions.subscribersFor(42)).isEmpty();
    }

    @Test
    void subscribeReturnsEmptyWhenResolvedFormatIdIsNotLoaded() {
        when(formatIdResolver.apply("CLIENT-A")).thenReturn(Optional.of("fix.4.2.standard"));
        when(pluginRegistry.pluginIndex("fix.4.2.standard"))
                .thenThrow(new IllegalArgumentException("No plugin loaded for formatId='fix.4.2.standard'"));

        final Optional<SubscriberSnapshot> result = subscriber.subscribe(
                SESSION, 42, "MD-A".getBytes(StandardCharsets.US_ASCII), null);

        assertThat(result).isEmpty();
        assertThat(subscriptions.subscribersFor(42)).isEmpty();
    }

    @Test
    void subscribeAssignsMonotonicallyIncreasingEpochs() {
        when(formatIdResolver.apply("CLIENT-A")).thenReturn(Optional.of(FORMAT_ID));
        when(pluginRegistry.pluginIndex(FORMAT_ID)).thenReturn(0);

        final SubscriberSnapshot s1 = subscriber.subscribe(
                SESSION, 42, "MD-1".getBytes(StandardCharsets.US_ASCII), null).orElseThrow();
        final SubscriberSnapshot s2 = subscriber.subscribe(
                SESSION, 43, "MD-2".getBytes(StandardCharsets.US_ASCII), null).orElseThrow();

        assertThat(s2.subscriptionEpoch()).isGreaterThan(s1.subscriptionEpoch());
    }

    @Test
    void unsubscribeRemovesSubscriptionForInstrument() {
        when(formatIdResolver.apply("CLIENT-A")).thenReturn(Optional.of(FORMAT_ID));
        when(pluginRegistry.pluginIndex(FORMAT_ID)).thenReturn(0);

        subscriber.subscribe(SESSION, 42, "MD-A".getBytes(StandardCharsets.US_ASCII), null);
        assertThat(subscriptions.subscribersFor(42)).hasSize(1);

        subscriber.unsubscribe(SESSION, 42);
        assertThat(subscriptions.subscribersFor(42)).isEmpty();
    }

    @Test
    void onSessionDisconnectRemovesAllSubscriptionsForSession() {
        when(formatIdResolver.apply("CLIENT-A")).thenReturn(Optional.of(FORMAT_ID));
        when(pluginRegistry.pluginIndex(FORMAT_ID)).thenReturn(0);

        subscriber.subscribe(SESSION, 42, "MD-1".getBytes(StandardCharsets.US_ASCII), null);
        subscriber.subscribe(SESSION, 43, "MD-2".getBytes(StandardCharsets.US_ASCII), null);
        subscriber.subscribe(SESSION, 44, "MD-3".getBytes(StandardCharsets.US_ASCII), null);
        assertThat(subscriptions.totalSubscriptions()).isEqualTo(3);

        subscriber.onSessionDisconnect(SESSION);

        assertThat(subscriptions.totalSubscriptions()).isZero();
        assertThat(subscriptions.subscribersFor(42)).isEmpty();
        assertThat(subscriptions.subscribersFor(43)).isEmpty();
        assertThat(subscriptions.subscribersFor(44)).isEmpty();
    }
}
