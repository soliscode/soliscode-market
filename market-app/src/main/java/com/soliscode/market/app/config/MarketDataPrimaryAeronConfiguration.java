package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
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
import com.soliscode.market.marketdata.RfqTradePrintChannel;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.MutableBookDelta;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;

/// T-0110 primary-process wiring (Topology C — Aeron transport).
@Configuration
@Import(AeronClientGuardConfiguration.class)
@Profile("topology-c-primary")
public class MarketDataPrimaryAeronConfiguration {

    /// Creates the primary Aeron configuration.
    public MarketDataPrimaryAeronConfiguration() {}

    /// Connects to the Aeron MediaDriver.
    ///
    /// @param marketData market-data properties (Aeron relay settings)
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @return the connected Aeron client
    @Bean(destroyMethod = "close")
    public Aeron aeronClient(final MarketDataProperties marketData,
                             final AeronClientTerminationGuard guard) {
        MarketDataProperties.RelayChannel.Aeron cfg = requireAeronSettings(marketData);
        Aeron.Context ctx = new Aeron.Context();
        String dir = cfg.mediaDriverDir();
        if (dir != null && !dir.isEmpty()) {
            ctx.aeronDirectoryName(dir);
        }
        // T-0225: the configured driver timeout when set, otherwise the venue-wide one, and an
        // error handler that stops the process in an orderly way if this client terminates.
        guard.protect(ctx, "md-relay-primary", cfg.driverTimeoutMs());
        return Aeron.connect(ctx);
    }

    /// Opens an `ExclusivePublication` on the Aeron channel.
    ///
    /// @param aeronClient the connected Aeron client
    /// @param marketData  market-data properties (Aeron relay settings)
    /// @return the primary relay channel
    @Bean(destroyMethod = "close")
    public RelayChannel relayChannel(final Aeron aeronClient, final MarketDataProperties marketData) {
        MarketDataProperties.RelayChannel.Aeron cfg = requireAeronSettings(marketData);
        return AeronRelayChannel.forPrimary(aeronClient,
                cfg.channel(), cfg.streamId(), 4096);
    }

    /// Primary-process market-data lease holder.
    ///
    /// @param leaseManager the market-data lease manager
    /// @return the market-data lease holder
    @Bean
    public MarketDataLeaseHolder marketDataLeaseHolder(
            final @Qualifier("marketDataLeaseManager") LeaseManager leaseManager) {
        return new MarketDataLeaseHolder(leaseManager);
    }

    /// Creates the primary's local `DepthCacheStore`.
    ///
    /// @param marketData       market-data properties (depth, field groups)
    /// @param instrumentsProps instrument definitions to register
    /// @return the seeded depth cache store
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
            for (final var instrument : instrumentsProps.instruments()) {
                store.register(instrument.id(),
                        new DepthCacheEntry(depth, instrument.symbol(), enabledGroups,
                                instrument.referenceOrNone()));
            }
        }
        return store;
    }

    /// `RelayPublisher` wrapping the Aeron relay channel.
    ///
    /// @param channel the relay channel to publish on
    /// @return the relay publisher
    @Bean
    public RelayPublisher relayPublisher(final RelayChannel channel) {
        return new RelayPublisher(channel);
    }

    /// T-0110 `MatchingEventBroker` for the Aeron-backed primary md-process.
    ///
    /// @param depthCacheStore the depth cache the updater writes to
    /// @param relayPublisher  publisher fanning events to the relay channel
    /// @param leaseHolder     lease holder gating relay publication
    /// @param marketData      market-data properties (depth, delta sizing)
    /// @return the configured matching event broker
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
        int maxDeltaEntries = (inc != null ? inc : MarketDataProperties.Incremental.disabled()).maxDeltaEntries();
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
    ///
    /// @param mdEventChannel      the matching-layer MD event channel to drain
    /// @param matchingEventBroker the broker each event is fanned to
    /// @param bookChangedPool     pool to which book-changed buffers are released
    /// @param bookDeltaPool       pool to which book-delta buffers are released, or null
    /// @param rfqTradePrints T-0307: the RFQ engine's print channel, where RFQ runs in this process
    /// @return the configured MD event pump
    @Bean(destroyMethod = "stop")
    public MdEventPump mdEventPump(
            final MdEventChannel mdEventChannel,
            final MatchingEventBroker matchingEventBroker,
            final BookChangedBufferPool bookChangedPool,
            final @Autowired(required = false)
            BookDeltaBufferPool bookDeltaPool,
            final ObjectProvider<RfqTradePrintChannel> rfqTradePrints) {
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
        MdEventPump pump = new MdEventPump(mdEventChannel, matchingEventBroker,
                bookChangedReleaser, bookDeltaReleaser);
        // T-0307 (Feature 011 Rule MD-1): the RFQ engine's trade prints, where it runs in this process.
        pump.setRfqTradePrints(rfqTradePrints.getIfAvailable());
        return pump;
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
    ///
    /// @param aeronClient the connected Aeron client
    /// @param marketData  market-data properties (archive settings)
    /// @return the archive recorder, or null when archive is not configured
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
