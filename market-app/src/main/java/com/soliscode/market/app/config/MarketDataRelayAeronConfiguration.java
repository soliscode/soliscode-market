package com.soliscode.market.app.config;

import java.util.concurrent.atomic.AtomicBoolean;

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
import com.soliscode.market.marketdata.AeronRelayChannel;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.MatchingEventCodec;
import com.soliscode.market.marketdata.RelayChannel;
import com.soliscode.market.marketdata.RelayMatchingEventConsumer;
import com.soliscode.market.marketdata.RelayMessageHandler;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.matching.InMemoryLeaseManager;

import io.aeron.Aeron;

/// T-0110 relay-process wiring (Topology C — Aeron transport).
///
/// Mirrors `MarketDataRelayConfiguration` but uses an Aeron `Subscription`
/// as the relay channel instead of a Chronicle Queue tailer. The `Aeron`
/// client bean is created here; the `AeronRelayChannel` holds the
/// subscription and is destroyed before the client on context close.
@Configuration
@Profile("topology-c-relay")
public class MarketDataRelayAeronConfiguration {

    private static final Logger log =
            LoggerFactory.getLogger(MarketDataRelayAeronConfiguration.class);

    /// Creates the relay Aeron configuration.
    public MarketDataRelayAeronConfiguration() {}

    /// Connects to the Aeron MediaDriver.
    ///
    /// @param props market properties
    /// @return connected Aeron client
    @Bean(destroyMethod = "close")
    public Aeron aeronClient(final MarketProperties props) {
        MarketProperties.MarketData.RelayChannel.Aeron cfg = requireAeronSettings(props);
        Aeron.Context ctx = new Aeron.Context();
        String dir = cfg.mediaDriverDir();
        if (dir != null && !dir.isEmpty()) {
            ctx.aeronDirectoryName(dir);
        }
        if (cfg.driverTimeoutMs() > 0) {
            ctx.driverTimeoutMs(cfg.driverTimeoutMs());
        }
        return Aeron.connect(ctx);
    }

    /// Provides an in-memory market-data lease manager for the relay
    /// process.
    ///
    /// @return in-memory lease manager
    @Bean
    public LeaseManager marketDataLeaseManager() {
        return new InMemoryLeaseManager();
    }

    /// Opens an Aeron `Subscription` for the relay-side read path.
    ///
    /// @param aeronClient Aeron client
    /// @param props market properties
    /// @return relay-side relay channel
    @Bean(destroyMethod = "close")
    public RelayChannel relayChannel(final Aeron aeronClient, final MarketProperties props) {
        MarketProperties.MarketData.RelayChannel.Aeron cfg = requireAeronSettings(props);
        if (cfg.archive() != null) {
            // AeronArchiveReplay owns the subscription; a real (unpolled)
            // subscription here would accumulate back-pressure on the primary.
            return new RelayChannel() {
                @Override
                public boolean publish(final int instrumentId, final byte[] body, final int offset, final int length) {
                    return false;
                }
                @Override public boolean poll(final RelayMessageHandler handler) { return false; }
                @Override public void close() {}
            };
        }
        return AeronRelayChannel.forRelay(aeronClient,
                cfg.channel(), cfg.streamId(), 4096);
    }

    /// Reusable flyweight codec.
    ///
    /// @return matching-event codec
    @Bean
    public MatchingEventCodec matchingEventCodec() {
        return new MatchingEventCodec();
    }

    /// Archive replay completion flag.
    ///
    /// @param props market properties
    /// @return archive replay completion flag
    @Bean("archiveReplayComplete")
    public AtomicBoolean archiveReplayComplete(final MarketProperties props) {
        MarketProperties.MarketData.RelayChannel.Aeron cfg = requireAeronSettings(props);
        return new AtomicBoolean(cfg.archive() == null);
    }

    /// Readiness flag.
    ///
    /// @return relay readiness flag
    @Bean
    public AtomicBoolean relayReady() {
        return new AtomicBoolean(false);
    }

    /// T-0110 broker bean for the relay tier.
    ///
    /// @param depthCacheStore relay-owned depth cache
    /// @param mdFixBridge     F-038 acceptor bridge (optional)
    /// @return matching-event broker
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

    /// Wires the relay-side `RelayMatchingEventConsumer`.
    ///
    /// @param broker     local matching-event broker
    /// @param codec      reusable matching-event codec
    /// @param relayReady readiness flag
    /// @return matching-event consumer
    @Bean
    public RelayMatchingEventConsumer relayMatchingEventConsumer(
            final MatchingEventBroker broker,
            final MatchingEventCodec codec,
            final @Qualifier("relayReady") AtomicBoolean relayReady) {
        return new RelayMatchingEventConsumer(broker, codec, relayReady);
    }

    /// Starts the relay's polling driver on a dedicated daemon thread.
    ///
    /// @param channel relay channel (no-op placeholder when archive is used)
    /// @param consumer matching-event consumer
    /// @param aeronClient Aeron client
    /// @param props market properties
    /// @param archiveReplayComplete flag set to true once replay merges to live
    /// @param relayReady flag set to true once the relay is ready to serve clients
    /// @return the running poll driver
    @Bean
    public DisposableBean relayFramePollLoop(
            final RelayChannel channel,
            final RelayMatchingEventConsumer consumer,
            final Aeron aeronClient,
            final MarketProperties props,
            final @Qualifier("archiveReplayComplete") AtomicBoolean archiveReplayComplete,
            final @Qualifier("relayReady") AtomicBoolean relayReady) {
        MarketProperties.MarketData.RelayChannel.Aeron cfg = requireAeronSettings(props);
        if (cfg.archive() != null) {
            var arc = cfg.archive();
            AeronArchiveReplay replay = new AeronArchiveReplay(
                    aeronClient,
                    arc.controlChannel(), arc.controlStreamId(),
                    cfg.channel(), cfg.streamId(),
                    arc.replayChannel(), arc.replayStreamId(),
                    consumer,
                    archiveReplayComplete,
                    relayReady,
                    4096);
            replay.start();
            return replay;
        }
        RelayFramePollLoop loop = new RelayFramePollLoop(channel, consumer);
        loop.start();
        return loop;
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static MarketProperties.MarketData.RelayChannel.Aeron
            requireAeronSettings(final MarketProperties props) {
        MarketProperties.MarketData md = props.marketData();
        if (md == null || md.relayChannel() == null
                || md.relayChannel().aeron() == null) {
            throw new IllegalStateException(
                    "topology-c-relay requires market.market-data.relay-channel."
                            + "aeron.{channel,stream-id}");
        }
        if (md.relayChannel().mode()
                != MarketProperties.MarketData.RelayChannel.Mode.AERON) {
            throw new IllegalStateException(
                    "topology-c-relay requires relay-channel.mode=AERON; got "
                            + md.relayChannel().mode());
        }
        return md.relayChannel().aeron();
    }

    /// Single-threaded relay frame-poll loop for the Aeron relay channel.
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
            Thread t = new Thread(this::run, "md-relay-poll-c");
            t.setDaemon(true);
            t.start();
            this.thread = t;
        }

        /// Signals the poll loop to exit and waits for the thread to terminate.
        public void stop() {
            running = false;
            Thread t = thread;
            if (t != null) {
                t.interrupt();
                try {
                    t.join(30_000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (t.isAlive()) {
                    log.error("RelayFramePollLoop (Aeron) did not exit within 30s; "
                            + "downstream Subscription.close() will likely SIGSEGV "
                            + "due to mmap-after-unmap on the still-active poll thread");
                }
            }
        }

        @Override
        public void destroy() {
            stop();
        }

        private void run() {
            log.info("RelayFramePollLoop (Aeron) started");
            while (running) {
                try {
                    boolean consumed = channel.pollFrame(consumer::onFrame);
                    if (!consumed) {
                        Thread.onSpinWait();
                    }
                } catch (Exception e) {
                    if (running) {
                        log.warn("RelayFramePollLoop (Aeron) poll error", e);
                    }
                }
            }
            log.info("RelayFramePollLoop (Aeron) stopped");
        }
    }
}
