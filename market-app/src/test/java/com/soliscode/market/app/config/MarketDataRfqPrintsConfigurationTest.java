/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.MdEventPump;
import com.soliscode.market.marketdata.RfqTradePrintChannel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0617 (ADR 067, section 3): an orchestrated `market-data-primary` off a matching cluster prints RFQ's trades from
/// RFQ's output, through an MD event pump of its own: the pump gets the reader's ring with RFQ's settings, none
/// without them, and the engine's where an RFQ engine runs in the process; a print offered reaches the broker on the
/// pump's drain, with its bare trade number.
@Tag("unit")
class MarketDataRfqPrintsConfigurationTest {

    private static final String RFQ = "market.rfq.output.";
    private static final long NANOS = 1_700_000_000_123_000_000L;

    private static StandardEnvironment environment(final Map<String, Object> settings) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));
        return environment;
    }

    private static Map<String, Object> rfqSettings() {
        Map<String, Object> settings = new HashMap<>();
        settings.put("market.topology", "ROLE_DRIVEN");
        settings.put(RFQ + "hosts", "10.0.0.7");
        settings.put(RFQ + "base-port", "40400");
        settings.put(RFQ + "replay-endpoint", "10.0.0.4:40041");
        settings.put(RFQ + "host", "md-host");
        return settings;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(final @Nullable T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    private static MatchingEventBroker brokerTo(final MatchingEventListener listener) {
        MatchingEventBroker broker = new MatchingEventBroker();
        broker.register(listener);
        return broker;
    }

    @Test
    @DisplayName("it applies to a role-driven process off a matching cluster given RFQ's hosts, and nowhere else")
    void itAppliesOffAClusterWithRfqsHosts() {
        Map<String, Object> settings = rfqSettings();
        assertThat(MarketDataRfqPrintsConfiguration.applies(environment(settings))).isTrue();
        settings.put("market.transport.matching-channel.type", "CHRONICLE");
        assertThat(MarketDataRfqPrintsConfiguration.applies(environment(settings))).isTrue();

        settings.put("market.transport.matching-channel.type", "CLUSTER");
        assertThat(MarketDataRfqPrintsConfiguration.applies(environment(settings)))
                .as("on a cluster the feed prints").isFalse();
        settings.remove("market.transport.matching-channel.type");
        settings.put("market.topology", "B");
        assertThat(MarketDataRfqPrintsConfiguration.applies(environment(settings))).as("not orchestrated").isFalse();
        settings.put("market.topology", "ROLE_DRIVEN");
        settings.put(RFQ + "hosts", " ");
        assertThat(MarketDataRfqPrintsConfiguration.applies(environment(settings))).as("no RFQ").isFalse();
        ConditionContext context = mock(ConditionContext.class);
        when(context.getEnvironment()).thenReturn(environment(rfqSettings()));
        assertThat(new MarketDataRfqPrintsConfiguration.OffClusterWithRfq().matches(context,
                mock(AnnotatedTypeMetadata.class))).isTrue();
    }

    @Test
    @DisplayName("the pump gets the reader's ring with RFQ's settings, and a print offered reaches the broker")
    void thePumpDrainsTheReadersPrintsIntoTheBroker() {
        MatchingEventListener listener = mock(MatchingEventListener.class);
        MarketDataRfqPrintsConfiguration configuration = new MarketDataRfqPrintsConfiguration();
        MarketDataRfqPrints prints = MarketDataRfqPrintsConfiguration.printsOf(environment(rfqSettings()), null,
                "/tmp/aeron-md");
        assertThat(prints).isNotNull();
        MdEventPump pump = configuration.mdEventPump(brokerTo(listener), provider(null), provider(prints));

        assertThat(prints.channel().offer(3, 42L, 1_000_000L, 5L, true, NANOS)).isTrue();
        assertThat(pump.processEvents()).isEqualTo(1);
        verify(listener).onRfqTrade(3, 42L, 1_000_000L, 5L, true, NANOS);
        assertThat(pump.processEvents()).isZero();
        prints.close();
    }

    @Test
    @DisplayName("without RFQ's settings the pump drains no prints, and no reader starts")
    void withoutRfqsSettingsThePumpDrainsNone() {
        Map<String, Object> settings = rfqSettings();
        settings.remove(RFQ + "hosts");
        assertThat(MarketDataRfqPrintsConfiguration.printsOf(environment(settings), null, "/tmp/aeron-md")).isNull();

        MatchingEventListener listener = mock(MatchingEventListener.class);
        MdEventPump pump = new MarketDataRfqPrintsConfiguration().mdEventPump(brokerTo(listener), provider(null),
                provider(null));
        assertThat(pump.processEvents()).isZero();
        verify(listener, never()).onRfqTrade(anyInt(), anyLong(), anyLong(), anyLong(), anyBoolean(), anyLong());

        assertThatThrownBy(() -> MarketDataRfqPrintsConfiguration.printsOf(
                environment(Map.of(RFQ + "hosts", "10.0.0.7")), null, "/tmp/aeron-md"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(RFQ + "base-port");
    }

    @Test
    @DisplayName("where an RFQ engine runs in the process, the pump drains its prints and no reader starts")
    void anEnginesPrintsAreDrainedAndNoReaderStarts() {
        RfqTradePrintChannel engine = new RfqTradePrintChannel(8);
        MarketDataRfqPrintsConfiguration configuration = new MarketDataRfqPrintsConfiguration();
        assertThat(configuration.marketDataRfqPrints(environment(rfqSettings()), provider(engine), provider(null)))
                .isNull();

        MatchingEventListener listener = mock(MatchingEventListener.class);
        MdEventPump pump = configuration.mdEventPump(brokerTo(listener), provider(engine), provider(null));
        engine.offer(3, 7L, 1_000_000L, 5L, false, NANOS);
        assertThat(pump.processEvents()).isEqualTo(1);
        verify(listener).onRfqTrade(3, 7L, 1_000_000L, 5L, false, NANOS);
    }

    @Test
    @DisplayName("the pump's thread drains the prints; it stops with the pump")
    void thePumpsThreadDrainsThePrints() throws Exception {
        MatchingEventListener listener = mock(MatchingEventListener.class);
        MarketDataRfqPrintsConfiguration configuration = new MarketDataRfqPrintsConfiguration();
        RfqTradePrintChannel ring = new RfqTradePrintChannel(8);
        MdEventPump pump = MarketDataRfqPrintsConfiguration.pumpOf(brokerTo(listener), ring);
        Thread thread = configuration.mdEventPumpThread(pump);
        assertThat(thread.getName()).isEqualTo("md-event-pump");

        ring.offer(3, 11L, 1_000_000L, 5L, true, NANOS);
        verify(listener, timeout(TimeUnit.SECONDS.toMillis(10))).onRfqTrade(3, 11L, 1_000_000L, 5L, true, NANOS);
        pump.stop();
        thread.join(TimeUnit.SECONDS.toMillis(10));
        assertThat(thread.isAlive()).isFalse();
    }

    @Test
    @DisplayName("in a process that runs no media driver, the reader's own is launched and closed with it")
    void aDriverIsLaunchedForTheReaderAndClosedWithIt(final @TempDir Path dir) {
        Path aeron = dir.resolve("md-rfq-aeron");
        Map<String, Object> settings = rfqSettings();
        settings.put(RFQ + "aeron-dir", aeron.toString());
        MarketDataRfqPrints prints = MarketDataRfqPrintsConfiguration.printsOf(environment(settings), null, null);
        assertThat(prints).isNotNull();
        assertThat(Files.exists(aeron)).as("the driver's directory").isTrue();
        prints.close();
        assertThat(Files.exists(aeron)).as("deleted when the driver closes with the reader").isFalse();
    }
}
