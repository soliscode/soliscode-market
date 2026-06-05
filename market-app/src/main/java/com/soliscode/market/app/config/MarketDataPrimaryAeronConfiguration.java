package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.marketdata.AeronRelayChannel;
import com.soliscode.market.marketdata.BookChangeConsumer;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.MarketDataPoint;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.RelayChannel;
import com.soliscode.market.marketdata.RelayMatchingEventPublisher;
import com.soliscode.market.marketdata.RelayPublisher;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.MutableBookDelta;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;

/// T-0110 primary-process wiring (Topology C — Aeron transport).
@Configuration
@Profile("topology-c-primary")
public class MarketDataPrimaryAeronConfiguration {

    /// Creates the primary Aeron configuration.
    public MarketDataPrimaryAeronConfiguration() {}

    /// Connects to the Aeron MediaDriver.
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

    /// Opens an `ExclusivePublication` on the Aeron channel.
    @Bean(destroyMethod = "close")
    public RelayChannel relayChannel(final Aeron aeronClient, final MarketProperties props) {
        MarketProperties.MarketData.RelayChannel.Aeron cfg = requireAeronSettings(props);
        return AeronRelayChannel.forPrimary(aeronClient,
                cfg.channel(), cfg.streamId(), 4096);
    }

    /// Primary-process market-data lease holder.
    @Bean
    public MarketDataLeaseHolder marketDataLeaseHolder(
            final @Qualifier("marketDataLeaseManager") LeaseManager leaseManager) {
        return new MarketDataLeaseHolder(leaseManager);
    }

    /// Creates the primary's local `DepthCacheStore`.
    @Bean
    public DepthCacheStore depthCacheStore(final MarketProperties props) {
        int instrumentCount = props.instruments() != null
                ? props.instruments().size() : 0;
        var store = new DepthCacheStore(instrumentCount);
        Set<FieldGroup> enabledGroups = resolveFieldGroups(props);
        int depth = props.marketData() != null ? props.marketData().depth() : 10;
        if (props.instruments() != null) {
            for (var instrument : props.instruments()) {
                store.register(instrument.id(),
                        new DepthCacheEntry(depth, instrument.symbol(), enabledGroups));
            }
        }
        return store;
    }

    /// `RelayPublisher` wrapping the Aeron relay channel.
    @Bean
    public RelayPublisher relayPublisher(final RelayChannel channel) {
        return new RelayPublisher(channel);
    }

    /// T-0110 `MatchingEventBroker` for the Aeron-backed primary md-process.
    @Bean
    public MatchingEventBroker matchingEventBroker(
            final DepthCacheStore depthCacheStore,
            final RelayPublisher relayPublisher,
            final MarketDataLeaseHolder leaseHolder,
            final MarketProperties props) {
        final MatchingEventBroker broker = new MatchingEventBroker();
        broker.register(new DepthCacheUpdater(depthCacheStore));
        int maxDepth = props.marketData() != null ? props.marketData().depth() : 10;
        MarketProperties.MarketData.Incremental inc =
                props.marketData() != null
                        && props.marketData().incremental() != null
                ? props.marketData().incremental() : null;
        int maxDeltaEntries = inc != null && inc.maxDeltaEntries() > 0
                ? inc.maxDeltaEntries() : 32;
        broker.register(new RelayMatchingEventPublisher(
                relayPublisher, leaseHolder, maxDeltaEntries, maxDepth));
        return broker;
    }

    /// T-0111 primary `BookChangeConsumer` (Aeron variant). Recycles
    /// pooled buffers; the matching thread drives the broker via
    /// `InstrumentProcessor`.
    ///
    /// T-0139: `destroyMethod = "stop"` so the daemon poll loop terminates when
    /// the context closes (see the non-Aeron primary config for the leak this
    /// fixes).
    @Bean(destroyMethod = "stop")
    public BookChangeConsumer bookChangeConsumer(
            final DepthCacheStore depthCacheStore,
            final SpscArrayQueue<BookChangedBuffer> bookChangedQueue,
            final BookChangedBufferPool bookChangedPool,
            final @Autowired(required = false)
            SpscArrayQueue<MutableBookDelta> bookDeltaQueue,
            final @Autowired(required = false)
            BookDeltaBufferPool bookDeltaPool) {

        Supplier<BookChanged> bookChangedSource = bookChangedQueue::poll;
        Consumer<Object> bufferReleaser = obj -> {
            if (obj instanceof BookChangedBuffer buf) {
                bookChangedPool.release(buf);
            }
        };

        Supplier<BookDelta> bookDeltaSource;
        Consumer<BookDelta> bookDeltaReleaser;
        if (bookDeltaQueue != null && bookDeltaPool != null) {
            final SpscArrayQueue<MutableBookDelta> q = bookDeltaQueue;
            final BookDeltaBufferPool pool = bookDeltaPool;
            bookDeltaSource = q::poll;
            bookDeltaReleaser = event -> {
                if (event instanceof MutableBookDelta buf) {
                    pool.release(buf);
                }
            };
        } else {
            bookDeltaSource = () -> null;
            bookDeltaReleaser = delta -> { };
        }

        return new BookChangeConsumer(
                depthCacheStore,
                bookChangedSource,
                bufferReleaser,
                bookDeltaSource,
                bookDeltaReleaser,
                /*sinkQueue=*/null,
                /*lagMonitor=*/null);
    }

    /// Starts the primary `BookChangeConsumer` on a dedicated daemon thread.
    @Bean
    public Thread bookChangeConsumerThread(final BookChangeConsumer bookChangeConsumer) {
        Thread thread = new Thread(bookChangeConsumer::run,
                "book-change-consumer-primary-c");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /// Aeron Archive recorder bean (returns null when archive not configured).
    @Bean
    @Nullable
    public AeronArchiveRecorder archiveRecorder(final Aeron aeronClient,
                                                final MarketProperties props) {
        MarketProperties.MarketData.RelayChannel.Aeron cfg = requireAeronSettings(props);
        if (cfg.archive() == null) {
            return null;
        }
        var arc = cfg.archive();
        AeronArchive archive = AeronArchive.connect(
                new AeronArchive.Context()
                        .aeron(aeronClient)
                        .controlRequestChannel(arc.controlChannel())
                        .controlRequestStreamId(arc.controlStreamId())
                        .controlResponseChannel("aeron:udp?endpoint=localhost:0"));
        return new AeronArchiveRecorder(archive, cfg.channel(), cfg.streamId());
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
                    "topology-c-primary requires market.market-data.relay-channel."
                            + "aeron.{channel,stream-id}");
        }
        if (md.relayChannel().mode()
                != MarketProperties.MarketData.RelayChannel.Mode.AERON) {
            throw new IllegalStateException(
                    "topology-c-primary requires relay-channel.mode=AERON; got "
                            + md.relayChannel().mode());
        }
        return md.relayChannel().aeron();
    }

    private static Set<FieldGroup> resolveFieldGroups(final MarketProperties props) {
        if (props.marketData() == null || props.marketData().fields() == null
                || props.marketData().fields().isEmpty()) {
            return EnumSet.of(FieldGroup.DEPTH);
        }
        Set<FieldGroup> groups = EnumSet.copyOf(props.marketData().fields());
        groups.add(FieldGroup.DEPTH);
        return groups;
    }

    @SuppressWarnings("unused")
    private static void ignoreUnusedImport(final MarketDataPoint ignored) { }
}
