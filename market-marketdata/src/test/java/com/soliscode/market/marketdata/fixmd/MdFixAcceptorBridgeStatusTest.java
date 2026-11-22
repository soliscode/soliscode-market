/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0215 / T-0216 — what [MdFixAcceptorBridge] hands the dispatcher: the instrument's current
/// trading status for a subscriber that lost a status message, the disconnect queue of the
/// DISCONNECT slow-consumer policy, and the `TradingState` to `SecurityTradingStatus (326)` map.
@Tag("unit")
final class MdFixAcceptorBridgeStatusTest {

    private static final int INSTRUMENT_ID = 42;

    private MdFixSubscriptionRegistry subscriptions;
    private MdFixAcceptorBridge bridge;
    private MdFixEventDispatcher.InitialStatusSource statusSource;
    private Consumer<SubscriberSnapshot> slowConsumerDisconnector;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        final Fix44StandardPlugin plugin = new Fix44StandardPlugin();
        final MdFixPluginRegistry pluginRegistry = mock(MdFixPluginRegistry.class);
        when(pluginRegistry.pluginAtIndex(0)).thenReturn(plugin);
        when(pluginRegistry.pluginIndex("fix.4.4.standard")).thenReturn(0);
        when(pluginRegistry.loadedManifests()).thenReturn(List.of(plugin.manifest()));
        subscriptions = new MdFixSubscriptionRegistry();
        final MdFixSubscriber subscriber = new MdFixSubscriber(pluginRegistry, subscriptions,
                senderCompId -> Optional.of("fix.4.4.standard"));

        final DepthCacheStore store = new DepthCacheStore(8);
        store.register(INSTRUMENT_ID, new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH)));

        final MdFixEventDispatcher dispatcher = mock(MdFixEventDispatcher.class);
        bridge = new MdFixAcceptorBridge(dispatcher, subscriber, store);

        final ArgumentCaptor<MdFixEventDispatcher.InitialStatusSource> source =
                ArgumentCaptor.forClass(MdFixEventDispatcher.InitialStatusSource.class);
        verify(dispatcher).setInitialStatusSource(source.capture());
        statusSource = source.getValue();
        final ArgumentCaptor<Consumer<SubscriberSnapshot>> disconnector = ArgumentCaptor.forClass(Consumer.class);
        verify(dispatcher).setSlowConsumerDisconnector(disconnector.capture());
        slowConsumerDisconnector = disconnector.getValue();
    }

    @Test
    void theCurrentStatusOfAnInstrumentNotInTheDepthCacheIsUnknown() {
        assertThat(statusSource.currentStatus(7)).isNull();
    }

    @Test
    void anInstrumentWithNoStateChangeIsReportedInContinuousTrading() {
        final SecurityStatusEvent status = statusSource.currentStatus(INSTRUMENT_ID);

        assertThat(status).isNotNull();
        assertThat(status.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(status.symbol().toString()).isEqualTo("AAPL");
        assertThat(status.tradingStatus()).as("17 = ReadyToTrade").isEqualTo(17);
        assertThat(status.haltReason()).isZero();
        assertThat(statusSource.statusAfterInitialSnapshot(INSTRUMENT_ID))
                .as("a new subscriber is sent no status in continuous trading").isNull();
    }

    @Test
    void theCurrentStatusIsTheLatestStateChangeWithItsReason() {
        bridge.onSecurityState(INSTRUMENT_ID, TradingState.HALTED, 7, 1L);

        final SecurityStatusEvent status = statusSource.currentStatus(INSTRUMENT_ID);

        assertThat(status).isNotNull();
        assertThat(status.tradingStatus()).as("2 = TradingHalt").isEqualTo(2);
        assertThat(status.haltReason()).isEqualTo(7);
    }

    @Test
    void onlyTheConnectedSessionsNamedAsSlowConsumersAreDisconnected() {
        final Session connected = artioSession(7L, "CLIENT-A", true);
        final Session gone = artioSession(8L, "CLIENT-B", false);
        final Session forgotten = artioSession(9L, "CLIENT-C", true);
        bridge.onSubscribeArtio(connected, INSTRUMENT_ID, ascii("MD-A"));
        bridge.onSubscribeArtio(gone, INSTRUMENT_ID, ascii("MD-B"));
        bridge.onSubscribeArtio(forgotten, INSTRUMENT_ID, ascii("MD-C"));
        assertThat(bridge.slowConsumerDisconnectsPending()).isFalse();

        for (final SubscriberSnapshot sub : subscriptions.subscribersFor(INSTRUMENT_ID)) {
            slowConsumerDisconnector.accept(sub);
        }
        // The session has gone before the drain: nothing left to disconnect.
        bridge.onSessionDisconnectArtio(forgotten);
        assertThat(bridge.slowConsumerDisconnectsPending()).isTrue();

        final List<Session> disconnected = new ArrayList<>();
        final int n = bridge.drainSlowConsumerDisconnects(disconnected::add);

        assertThat(n).isEqualTo(1);
        assertThat(disconnected).containsExactly(connected);
        assertThat(bridge.slowConsumerDisconnectsPending()).isFalse();
        assertThat(bridge.drainSlowConsumerDisconnects(disconnected::add)).isZero();
    }

    @ParameterizedTest
    @CsvSource({
        "CLOSED, 18",
        "PRE_OPEN, 21",
        "OPENING_AUCTION, 21",
        "CONTINUOUS, 17",
        "INTRADAY_AUCTION, 21",
        "PRE_CLOSE, 20",
        "CLOSING_AUCTION, 22",
        "POST_CLOSE, 18",
        "HALTED, 2",
        "SUSPENDED, 9"
    })
    void eachTradingStateMapsToItsSecurityTradingStatus(final TradingState state, final int expected) {
        assertThat(MdFixAcceptorBridge.tradingStateTo326(state)).isEqualTo(expected);
    }

    private static Session artioSession(final long id, final String targetCompId, final boolean connected) {
        final Session s = mock(Session.class);
        final CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn(targetCompId);
        when(s.compositeKey()).thenReturn(key);
        when(s.id()).thenReturn(id);
        when(s.isConnected()).thenReturn(connected);
        return s;
    }

    private static byte[] ascii(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
