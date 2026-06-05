package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.marketdata.AeronRelayChannel;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.DepthCacheUpdater;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.MarketDataPoint;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.marketdata.MdEventChannel;
import com.soliscode.market.marketdata.MdEventPump;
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
    public Aeron aeronClient(final MarketDataProperties marketData) {
        MarketDataProperties.RelayChannel.Aeron cfg = requireAeronSettings(marketData);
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
    public RelayChannel relayChannel(final Aeron aeronClient, final MarketDataProperties marketData) {
        MarketDataProperties.RelayChannel.Aeron cfg = requireAeronSettings(marketData);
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

    /// T-0143 / ADR-033 `MdEventPump` — the broker's sole driver in this
    /// primary shape. Drains the matching-layer MD event channel, fans
    /// each event to the broker (`DepthCacheUpdater` then
    /// `RelayMatchingEventPublisher`), and recycles the pooled buffers.
    ///
    /// T-0139 lineage: `destroyMethod = "stop"` so the daemon poll loop
    /// terminates when the context closes.
    @Bean(destroyMethod = "stop")
    public MdEventPump mdEventPump(
            final MdEventChannel mdEventChannel,
            final MatchingEventBroker matchingEventBroker,
            final BookChangedBufferPool bookChangedPool,
            final @Autowired(required = false)
            BookDeltaBufferPool bookDeltaPool) {
        Consumer<Object> bookChangedReleaser = obj -> {
            if (obj instanceof BookChangedBuffer buf) {
                bookChangedPool.release(buf);
            }
        };
        Consumer<Object> bookDeltaReleaser = obj -> {
            if (bookDeltaPool != null && obj instanceof MutableBookDelta buf) {
                bookDeltaPool.release(buf);
            }
        };
        return new MdEventPump(mdEventChannel, matchingEventBroker,
                bookChangedReleaser, bookDeltaReleaser);
    }

    /// Starts the MdEventPump on a dedicated daemon thread.
    ///
    /// @param mdEventPump the pump to run
    /// @return the started pump thread
    @Bean
    public Thread mdEventPumpThread(final MdEventPump mdEventPump) {
        Thread thread = new Thread(mdEventPump::run, "md-event-pump");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /// Aeron Archive recorder bean (returns null when archive not configured).
    @Bean
    @Nullable
    public AeronArchiveRecorder archiveRecorder(final Aeron aeronClient,
                                                final MarketDataProperties marketData) {
        MarketDataProperties.RelayChannel.Aeron cfg = requireAeronSettings(marketData);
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

    private static MarketDataProperties.RelayChannel.Aeron
            requireAeronSettings(final MarketDataProperties md) {
        if (md.relayChannel() == null
                || md.relayChannel().aeron() == null) {
            throw new IllegalStateException(
                    "topology-c-primary requires market.market-data.relay-channel."
                            + "aeron.{channel,stream-id}");
        }
        if (md.relayChannel().mode()
                != MarketDataProperties.RelayChannel.Mode.AERON) {
            throw new IllegalStateException(
                    "topology-c-primary requires relay-channel.mode=AERON; got "
                            + md.relayChannel().mode());
        }
        return md.relayChannel().aeron();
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
