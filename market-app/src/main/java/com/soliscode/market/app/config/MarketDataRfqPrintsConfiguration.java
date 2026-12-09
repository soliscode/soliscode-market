/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.MdEventChannel;
import com.soliscode.market.marketdata.MdEventPump;
import com.soliscode.market.marketdata.RfqTradePrintChannel;

import io.aeron.driver.MediaDriver;

/// T-0617 (ADR 067, section 3): an orchestrated `market-data-primary` off a matching cluster (the role-driven
/// Topology B, where matching runs in a process of its own over the Chronicle matching channel) prints RFQ's trades
/// from RFQ's output.
///
/// Such a process has a broker ([MarketDataConfiguration]) but no MD event pump: the pump runs only where matching
/// runs (`matching-primary`, `topology-b-primary`, `topology-c-primary`), and on a matching cluster the shards' feed
/// drives the broker ([MarketDataClusterFeedConfiguration]). Given RFQ's cluster (`market.rfq.output.*`, which the
/// orchestrator gives `market-data-primary` when the manifest has `rfq-member`), this configuration gives it a pump of
/// its own, on its own thread (`md-event-pump`). Its event channel is never written: it drains the ring of a
/// [MarketDataRfqPrints] into the broker, and, as in the primary shapes, the FIX acceptor's snapshot drain
/// ([MdArtioLibraryConfiguration]). The reader uses the process's media driver, or one launched for it when the
/// process runs none, closed with it. Where an RFQ engine runs in the process, the pump drains the engine's prints
/// and no reader starts.
@Configuration
@Profile("market-data-primary & !matching-primary & !topology-b-primary & !topology-c-primary")
@Conditional(MarketDataRfqPrintsConfiguration.OffClusterWithRfq.class)
public class MarketDataRfqPrintsConfiguration {

    /// The event channel's slots: nothing writes it.
    static final int IDLE_CHANNEL_CAPACITY = 16;

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataRfqPrintsConfiguration.class);

    /// Creates the configuration.
    public MarketDataRfqPrintsConfiguration() {
    }

    /// Whether the configuration applies: a role-driven process, not on a matching cluster, given RFQ's hosts.
    ///
    /// @param environment the settings
    /// @return whether it applies
    static boolean applies(final Environment environment) {
        return "ROLE_DRIVEN".equalsIgnoreCase(environment.getProperty("market.topology", ""))
                && !"CLUSTER".equalsIgnoreCase(environment.getProperty("market.transport.matching-channel.type", ""))
                && RfqOutputReaderSettings.reads(environment);
    }

    /// The reader of RFQ's output, started: none where an RFQ engine's prints are in the process.
    ///
    /// @param environment the settings
    /// @param engine the RFQ engine's print channel, where RFQ runs in this process
    /// @param mediaDriver the process's media driver, where it runs one
    /// @return the prints, started, or `null`
    @Bean(destroyMethod = "close")
    public @Nullable MarketDataRfqPrints marketDataRfqPrints(final Environment environment,
            final ObjectProvider<RfqTradePrintChannel> engine, final ObjectProvider<MediaDriver> mediaDriver) {
        MediaDriver running = mediaDriver.getIfAvailable();
        MarketDataRfqPrints prints = printsOf(environment, engine.getIfAvailable(),
                running != null ? running.aeronDirectoryName() : null);
        if (prints != null) {
            prints.start();
        }
        return prints;
    }

    /// The pump: drains the prints into the broker, on its own thread.
    ///
    /// @param broker the broker
    /// @param engine the RFQ engine's print channel, where RFQ runs in this process
    /// @param prints the reader of RFQ's output, where there is one
    /// @return the pump, not started
    @Bean(destroyMethod = "stop")
    public MdEventPump mdEventPump(final MatchingEventBroker broker, final ObjectProvider<RfqTradePrintChannel> engine,
            final ObjectProvider<MarketDataRfqPrints> prints) {
        RfqTradePrintChannel own = engine.getIfAvailable();
        MarketDataRfqPrints reader = prints.getIfAvailable();
        return pumpOf(broker, own != null ? own : reader != null ? reader.channel() : null);
    }

    /// Starts the pump on a daemon thread.
    ///
    /// @param mdEventPump the pump
    /// @return the started thread
    @Bean
    public Thread mdEventPumpThread(final MdEventPump mdEventPump) {
        Thread thread = new Thread(mdEventPump::run, "md-event-pump");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /// The reader of RFQ's output, not started.
    ///
    /// @param environment the settings
    /// @param engine the RFQ engine's print channel, where RFQ runs in this process
    /// @param runningDirectory the process's media driver's directory, or `null` when it runs none: a driver is then
    ///        launched for the reader ([RfqOutputReaderSettings#launchDriver]) and closed with it
    /// @return the prints, or `null` where the engine prints or RFQ's hosts are not given
    /// @throws IllegalStateException if RFQ's hosts are given without its base port or the replay endpoint
    static @Nullable MarketDataRfqPrints printsOf(final Environment environment,
            final @Nullable RfqTradePrintChannel engine, final @Nullable String runningDirectory) {
        if (engine != null) {
            LOG.info("Market data: the RFQ engine in this process prints RFQ's trades; RFQ's output is not read");
            return null;
        }
        if (!RfqOutputReaderSettings.reads(environment)) {
            return null;
        }
        if (runningDirectory != null) {
            return MarketDataRfqPrints.of(environment, runningDirectory);
        }
        MediaDriver launched = RfqOutputReaderSettings.launchDriver(environment, "market-data");
        try {
            return MarketDataRfqPrints.of(environment, launched.aeronDirectoryName(), launched);
        } catch (final RuntimeException e) {
            CloseHelper.quietClose(launched);
            throw e;
        }
    }

    /// A pump whose event channel nothing writes, draining the given prints into the broker.
    ///
    /// @param broker the broker
    /// @param prints the prints' ring, or `null`
    /// @return the pump, not started
    static MdEventPump pumpOf(final MatchingEventBroker broker, final @Nullable RfqTradePrintChannel prints) {
        MdEventPump pump = new MdEventPump(new MdEventChannel(IDLE_CHANNEL_CAPACITY), broker, buffer -> { },
                buffer -> { });
        pump.setRfqTradePrints(prints);
        return pump;
    }

    /// The configuration's condition ([#applies]).
    public static final class OffClusterWithRfq implements Condition {
        /// Creates the condition.
        public OffClusterWithRfq() {
            // nothing to set
        }

        @Override
        public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
            return applies(context.getEnvironment());
        }
    }
}
