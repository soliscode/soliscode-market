package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.marketdata.ChronicleRelayChannel;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.MatchingEventCodec;
import com.soliscode.market.marketdata.RelayChannel;
import com.soliscode.market.marketdata.RelayMatchingEventConsumer;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.matching.InMemoryLeaseManager;

/// T-0110 relay-process wiring (Topology B/C — Chronicle transport).
///
/// The relay process tails the Chronicle Queue relay channel the primary
/// writes to, decodes inbound `MATCHING_EVENT (0x07)` frames through
/// `MatchingEventCodec`, and fans them out via a local
/// `MatchingEventBroker`. Listener set on the relay:
/// `DepthCacheUpdater` (always) + `MdFixAcceptorBridge` (when F-038
/// plugins are enabled). Subscriber fan-out is owned by the relay-side
/// `MarketDataFIXAcceptor` (wired by `MarketDataConfiguration` in this
/// profile).
@Configuration
@Profile({"topology-b-relay", "topology-b-ha-relay", "topology-b-marketdata-standby"})
public class MarketDataRelayConfiguration {

    private static final Logger log =
            LoggerFactory.getLogger(MarketDataRelayConfiguration.class);

    /// Creates the relay-process market-data configuration.
    public MarketDataRelayConfiguration() {}

    /// Provides an in-memory market-data lease manager for the relay
    /// process. Production deployments swap this for an etcd-backed lease
    /// when `market.lease.type=ETCD`.
    ///
    /// @return in-memory lease manager
    @Bean
    public LeaseManager marketDataLeaseManager() {
        return new InMemoryLeaseManager();
    }

    /// Opens the Chronicle Queue as the relay-side tailer. Tails from the
    /// start of the queue so frames written by the primary before the
    /// relay attaches are replayed on first poll.
    ///
    /// @param props market properties
    /// @return the relay-side relay channel
    @Bean(destroyMethod = "close")
    public RelayChannel relayChannel(final MarketProperties props) {
        var channel = requireChronicleSettings(props);
        int maxBodyBytes = 4096;
        return new ChronicleRelayChannel(Path.of(channel.path()),
                LegacyRollCycles.valueOf(channel.rollCycle()),
                channel.sourceId(), maxBodyBytes,
                /*tailFromStart=*/true);
    }

    /// Reusable flyweight codec decoding inbound `MATCHING_EVENT` frames
    /// into `BookDelta` / `BookChanged` views the broker fans out.
    ///
    /// @return matching-event codec
    @Bean
    public MatchingEventCodec matchingEventCodec() {
        return new MatchingEventCodec();
    }

    /// Readiness flag shared between `RelayMatchingEventConsumer` (writer)
    /// and `RelayReadinessIndicator` (reader). Starts `false`; set to
    /// `true` on first decoded `MATCHING_EVENT`.
    ///
    /// @return relay readiness flag
    @Bean
    public AtomicBoolean relayReady() {
        return new AtomicBoolean(false);
    }

    /// Archive-replay completion flag. Topology B has no Aeron Archive;
    /// the flag starts `true` so `RelayReadinessIndicator` is not blocked
    /// waiting for a replay that will never happen.
    ///
    /// @return flag pre-set to `true`
    @Bean
    public AtomicBoolean archiveReplayComplete() {
        return new AtomicBoolean(true);
    }

    /// T-0110 broker bean for the relay tier. Registers `DepthCacheUpdater`
    /// first so the local cache reflects each decoded event before the
    /// FIX bridge encodes its 35=W / 35=X output.
    ///
    /// @param depthCacheStore relay-owned depth cache
    /// @param mdFixBridge     F-038 acceptor bridge (optional)
    /// @return the broker wired with relay-side listeners
    @Bean
    public MatchingEventBroker matchingEventBroker(
            final DepthCacheStore depthCacheStore,
            final @Autowired(required = false) MdFixAcceptorBridge mdFixBridge) {
        final MatchingEventBroker broker = new MatchingEventBroker();
        broker.register(new DepthCacheUpdater(depthCacheStore));
        if (mdFixBridge != null) {
            broker.register(mdFixBridge);
        }
        return broker;
    }

    /// Wires the relay-side `RelayMatchingEventConsumer` to the broker.
    ///
    /// @param broker     local matching-event broker
    /// @param codec      reusable matching-event codec
    /// @param relayReady readiness flag set to true on first MATCHING_EVENT
    /// @return matching-event consumer
    @Bean
    public RelayMatchingEventConsumer relayMatchingEventConsumer(
            final MatchingEventBroker broker,
            final MatchingEventCodec codec,
            final @Qualifier("relayReady") AtomicBoolean relayReady) {
        return new RelayMatchingEventConsumer(broker, codec, relayReady);
    }

    /// Starts the relay's frame-poll loop on a dedicated daemon thread.
    /// Spin-waits on empty poll results, routes every inbound frame
    /// through `consumer::onFrame`. The loop terminates when the bean is
    /// destroyed via the `DisposableBean` contract.
    ///
    /// @param channel  relay channel
    /// @param consumer matching-event consumer
    /// @return the running poll loop (retained so Spring holds the daemon thread reference)
    @Bean(destroyMethod = "stop")
    public RelayFramePollLoop relayFramePollLoop(final RelayChannel channel,
                                                 final RelayMatchingEventConsumer consumer) {
        RelayFramePollLoop loop = new RelayFramePollLoop(channel, consumer);
        loop.start();
        return loop;
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static MarketProperties.MarketData.RelayChannel.Chronicle
            requireChronicleSettings(final MarketProperties props) {
        MarketProperties.MarketData md = props.marketData();
        if (md == null || md.relayChannel() == null
                || md.relayChannel().chronicle() == null) {
            throw new IllegalStateException(
                    "topology-b-relay requires market.market-data.relay-channel."
                            + "chronicle.{path,rollCycle,sourceId}");
        }
        if (md.relayChannel().mode()
                != MarketProperties.MarketData.RelayChannel.Mode.CHRONICLE) {
            throw new IllegalStateException(
                    "topology-b-relay requires relay-channel.mode=CHRONICLE; got "
                            + md.relayChannel().mode());
        }
        return md.relayChannel().chronicle();
    }

    /// Single-threaded relay frame-poll loop. Drives
    /// `channel.pollFrame(consumer::onFrame)` in a spin-wait loop until
    /// `stop()` is called.
    public static final class RelayFramePollLoop implements DisposableBean {

        private final RelayChannel channel;
        private final RelayMatchingEventConsumer consumer;
        private volatile boolean running = true;
        @Nullable
        private Thread thread;

        RelayFramePollLoop(final RelayChannel channelArg,
                           final RelayMatchingEventConsumer consumerArg) {
            this.channel = channelArg;
            this.consumer = consumerArg;
        }

        void start() {
            Thread t = new Thread(this::run, "md-relay-poll");
            t.setDaemon(true);
            t.start();
            this.thread = t;
        }

        /// Signals the poll loop to exit. Called by Spring on context
        /// shutdown via the `@Bean(destroyMethod = "stop")` contract.
        public void stop() {
            running = false;
            Thread t = thread;
            if (t != null) {
                t.interrupt();
            }
        }

        @Override
        public void destroy() {
            stop();
        }

        private void run() {
            log.info("RelayFramePollLoop started");
            while (running) {
                try {
                    boolean consumed = channel.pollFrame(consumer::onFrame);
                    if (!consumed) {
                        Thread.onSpinWait();
                    }
                } catch (Exception e) {
                    if (running) {
                        log.warn("RelayFramePollLoop poll error", e);
                    }
                }
            }
            log.info("RelayFramePollLoop stopped");
        }
    }
}
