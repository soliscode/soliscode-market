/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.RelayChannel;
import com.soliscode.market.marketdata.RelayMatchingEventConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0423 — the market-data settings the Topology B and C processes read alike, and their relay
/// poll loops' turn.
@Tag("unit")
final class MarketDataSettingsTest {

    private static final MarketDataProperties.RelayChannel.Chronicle CHRONICLE =
            new MarketDataProperties.RelayChannel.Chronicle("/tmp/relay", "FAST_DAILY", 1);
    private static final MarketDataProperties.RelayChannel.Aeron AERON =
            new MarketDataProperties.RelayChannel.Aeron("aeron:udp?endpoint=239.1.1.1:4000", 7, null, 0L, null);

    @Test
    @DisplayName("the depth cache holds every instrument at the configured depth with the depth group")
    void theDepthCacheHoldsEveryInstrumentAtTheConfiguredDepthWithTheDepthGroup() {
        InstrumentsProperties instruments = new InstrumentsProperties(List.of(instrument(3, "AAPL"),
                instrument(8, "MSFT")));

        DepthCacheStore store = MarketDataSettings.seededDepthCache(marketData(4, List.of(), null), instruments);

        assertThat(store.instrumentIdOf("AAPL")).isEqualTo(3);
        assertThat(store.instrumentIdOf("MSFT")).isEqualTo(8);
        assertThat(store.get(3).depth()).isEqualTo(4);
        assertThat(MarketDataSettings.seededDepthCache(marketData(0, List.of(), null), instruments).get(8).depth())
                .as("depth 0 means the default").isEqualTo(MarketDataSettings.DEFAULT_DEPTH);
        assertThat(MarketDataSettings.seededDepthCache(marketData(4, List.of(), null),
                new InstrumentsProperties(null)).instrumentIds()).isEmpty();
    }

    @Test
    @DisplayName("the field groups are the configured ones and always depth")
    void theFieldGroupsAreTheConfiguredOnesAndAlwaysDepth() {
        assertThat(MarketDataSettings.fieldGroups(marketData(4, List.of(), null))).containsExactly(FieldGroup.DEPTH);
        assertThat(MarketDataSettings.fieldGroups(marketData(4, List.of(FieldGroup.LAST_TRADE), null)))
                .containsExactlyInAnyOrder(FieldGroup.DEPTH, FieldGroup.LAST_TRADE);
    }

    @Test
    @DisplayName("the Chronicle relay settings are required in CHRONICLE mode")
    void theChronicleRelaySettingsAreRequiredInChronicleMode() {
        assertThat(MarketDataSettings.requireChronicle(marketData(4, List.of(), relay(
                MarketDataProperties.RelayChannel.Mode.CHRONICLE)), "topology-b-relay")).isSameAs(CHRONICLE);
        assertThatThrownBy(() -> MarketDataSettings.requireChronicle(marketData(4, List.of(), null),
                "topology-b-primary")).isInstanceOf(IllegalStateException.class)
                .hasMessage("topology-b-primary requires market.market-data.relay-channel."
                        + "chronicle.{path,rollCycle,sourceId}");
        assertThatThrownBy(() -> MarketDataSettings.requireChronicle(marketData(4, List.of(),
                new MarketDataProperties.RelayChannel(MarketDataProperties.RelayChannel.Mode.CHRONICLE, null,
                        AERON)), "topology-b-relay")).hasMessageContaining("chronicle.{path");
        assertThatThrownBy(() -> MarketDataSettings.requireChronicle(marketData(4, List.of(), relay(
                MarketDataProperties.RelayChannel.Mode.AERON)), "topology-b-relay"))
                .hasMessage("topology-b-relay requires relay-channel.mode=CHRONICLE; got AERON");
    }

    @Test
    @DisplayName("the Aeron relay settings are required in AERON mode")
    void theAeronRelaySettingsAreRequiredInAeronMode() {
        assertThat(MarketDataSettings.requireAeron(marketData(4, List.of(), relay(
                MarketDataProperties.RelayChannel.Mode.AERON)), "topology-c-relay")).isSameAs(AERON);
        assertThatThrownBy(() -> MarketDataSettings.requireAeron(marketData(4, List.of(), null),
                "topology-c-primary")).isInstanceOf(IllegalStateException.class)
                .hasMessage("topology-c-primary requires market.market-data.relay-channel.aeron.{channel,stream-id}");
        assertThatThrownBy(() -> MarketDataSettings.requireAeron(marketData(4, List.of(),
                new MarketDataProperties.RelayChannel(MarketDataProperties.RelayChannel.Mode.AERON, CHRONICLE,
                        null)), "topology-c-relay")).hasMessageContaining("aeron.{channel");
        assertThatThrownBy(() -> MarketDataSettings.requireAeron(marketData(4, List.of(), relay(
                MarketDataProperties.RelayChannel.Mode.CHRONICLE)), "topology-c-relay"))
                .hasMessage("topology-c-relay requires relay-channel.mode=AERON; got CHRONICLE");
    }

    @Test
    @DisplayName("a relay poll turn consumes a frame or spins, and logs a poll error")
    void aRelayPollTurnConsumesAFrameOrSpinsAndLogsAPollError() {
        RelayChannel channel = mock(RelayChannel.class);
        when(channel.pollFrame(any())).thenReturn(true, false).thenThrow(new IllegalStateException("closed"));
        RelayMatchingEventConsumer consumer = mock(RelayMatchingEventConsumer.class);

        MarketDataRelayConfiguration.RelayFramePollLoop loop =
                new MarketDataRelayConfiguration.RelayFramePollLoop(channel, consumer);

        loop.pollOnce();
        loop.pollOnce();
        loop.pollOnce();

        verify(channel, times(3)).pollFrame(any());
    }

    @Test
    @DisplayName("an Aeron relay poll turn consumes a frame or spins, and a stopping loop's error is quiet")
    void anAeronRelayPollTurnConsumesAFrameOrSpinsAndAStoppingLoopsErrorIsQuiet() {
        RelayChannel channel = mock(RelayChannel.class);
        when(channel.pollFrame(any())).thenReturn(true, false).thenThrow(new IllegalStateException("closed"));
        MarketDataRelayAeronConfiguration.RelayFramePollLoop loop =
                new MarketDataRelayAeronConfiguration.RelayFramePollLoop(channel,
                        mock(RelayMatchingEventConsumer.class));

        loop.pollOnce();
        loop.pollOnce();
        loop.stop();
        loop.pollOnce();

        verify(channel, times(3)).pollFrame(any());
    }

    private static MarketDataProperties.RelayChannel relay(final MarketDataProperties.RelayChannel.Mode mode) {
        return new MarketDataProperties.RelayChannel(mode, CHRONICLE, AERON);
    }

    private static MarketDataProperties marketData(final int depth, final List<FieldGroup> fields,
                                                   final MarketDataProperties.@Nullable RelayChannel relay) {
        return new MarketDataProperties(0, depth, 1, 256, 4096, fields, 256, null, null, null, null, relay);
    }

    private static InstrumentsProperties.InstrumentConfig instrument(final int id, final String symbol) {
        return new InstrumentsProperties.InstrumentConfig(id, symbol, 100, null, null, null, null, null,
                null, null, 0, null, null, null);
    }
}
