package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;

import org.jctools.queues.SpscArrayQueue;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.marketdata.BookChangeConsumer;
import com.soliscode.market.marketdata.ChronicleRelayChannel;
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

/// T-0110 primary-process wiring (Topology B/C — Chronicle transport).
///
/// The primary owns the authoritative `DepthCacheStore`, drains
/// `BookChanged` and `BookDelta` from the matching layer, and fans them
/// through a `MatchingEventBroker` whose listener set is
/// `DepthCacheUpdater` + `RelayMatchingEventPublisher`. The publisher
/// encodes each event with `MatchingEventCodec` and writes a
/// `MATCHING_EVENT (0x07)` frame to the relay channel. The primary does
/// NOT host the FIX market-data acceptor — that lives on the relay tier.
@Configuration
@Profile("topology-b-primary")
public class MarketDataPrimaryConfiguration {

    /// Creates the primary-process market-data configuration.
    public MarketDataPrimaryConfiguration() {}

    /// Creates the primary's local `DepthCacheStore`.
    @Bean
    public DepthCacheStore depthCacheStore(
            final MarketDataProperties marketData,
            final InstrumentsProperties instrumentsProps) {
        int instrumentCount = instrumentsProps.instruments() != null
                ? instrumentsProps.instruments().size() : 0;
        var store = new DepthCacheStore(instrumentCount);
        Set<FieldGroup> enabledGroups = resolveFieldGroups(marketData);
        int depth = marketData.depth() > 0 ? marketData.depth() : 10;
        if (instrumentsProps.instruments() != null) {
            for (var instrument : instrumentsProps.instruments()) {
                store.register(instrument.id(),
                        new DepthCacheEntry(depth, instrument.symbol(), enabledGroups));
            }
        }
        return store;
    }

    /// Primary-process market-data lease holder.
    @Bean
    public MarketDataLeaseHolder marketDataLeaseHolder(
            final @Qualifier("marketDataLeaseManager") LeaseManager leaseManager) {
        return new MarketDataLeaseHolder(leaseManager);
    }

    /// Opens the Chronicle Queue as the primary-side writer.
    @Bean(destroyMethod = "close")
    public RelayChannel relayChannel(final MarketDataProperties marketData) {
        var channel = requireChronicleSettings(marketData);
        int maxBodyBytes = 4096;
        return new ChronicleRelayChannel(Path.of(channel.path()),
                LegacyRollCycles.valueOf(channel.rollCycle()),
                channel.sourceId(), maxBodyBytes,
                /*tailFromStart=*/false);
    }

    /// Wraps the relay channel as a `RelayPublisher`.
    @Bean
    public RelayPublisher relayPublisher(final RelayChannel channel) {
        return new RelayPublisher(channel);
    }

    /// T-0110 `MatchingEventBroker` for the primary md-process. Registers
    /// `DepthCacheUpdater` first then `RelayMatchingEventPublisher`.
    @Bean
    public MatchingEventBroker matchingEventBroker(
            final DepthCacheStore depthCacheStore,
            final RelayPublisher relayPublisher,
            final MarketDataLeaseHolder leaseHolder,
            final MarketDataProperties marketData) {
        final MatchingEventBroker broker = new MatchingEventBroker();
        broker.register(new DepthCacheUpdater(depthCacheStore));
        int maxDepth = marketData.depth() > 0 ? marketData.depth() : 10;
        MarketDataProperties.Incremental inc = marketData.incremental();
        int maxDeltaEntries = inc != null && inc.maxDeltaEntries() > 0
                ? inc.maxDeltaEntries() : 32;
        broker.register(new RelayMatchingEventPublisher(
                relayPublisher, leaseHolder, maxDeltaEntries, maxDepth));
        return broker;
    }

    /// T-0111 primary `BookChangeConsumer`. Recycles pooled buffers; the
    /// matching thread drives the broker via `InstrumentProcessor`.
    ///
    /// T-0139: `destroyMethod = "stop"` so the daemon poll loop terminates when
    /// the context closes. Without it the thread leaked across
    /// `@DirtiesContext`-torn-down test contexts, accumulating idle
    /// poll-spinning threads per fork and oversubscribing the test cores.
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

    /// Starts the primary BookChangeConsumer on a dedicated daemon thread.
    @Bean
    public Thread bookChangeConsumerThread(final BookChangeConsumer bookChangeConsumer) {
        Thread thread = new Thread(bookChangeConsumer::run,
                "book-change-consumer-primary");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static MarketDataProperties.RelayChannel.Chronicle
            requireChronicleSettings(final MarketDataProperties md) {
        if (md.relayChannel() == null
                || md.relayChannel().chronicle() == null) {
            throw new IllegalStateException(
                    "topology-b-primary requires market.market-data.relay-channel."
                            + "chronicle.{path,rollCycle,sourceId}");
        }
        if (md.relayChannel().mode()
                != MarketDataProperties.RelayChannel.Mode.CHRONICLE) {
            throw new IllegalStateException(
                    "topology-b-primary requires relay-channel.mode=CHRONICLE; got "
                            + md.relayChannel().mode());
        }
        return md.relayChannel().chronicle();
    }

    private static Set<FieldGroup> resolveFieldGroups(final MarketDataProperties marketData) {
        if (marketData.fields() == null
                || marketData.fields().isEmpty()) {
            return EnumSet.of(FieldGroup.DEPTH);
        }
        Set<FieldGroup> groups = EnumSet.copyOf(marketData.fields());
        groups.add(FieldGroup.DEPTH);
        return groups;
    }

    @SuppressWarnings("unused")
    private static void ignoreUnusedImport(final MarketDataPoint ignored) { }
}
