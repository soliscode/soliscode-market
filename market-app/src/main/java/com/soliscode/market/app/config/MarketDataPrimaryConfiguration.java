package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Consumer;

import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.marketdata.ChronicleRelayChannel;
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

    /// Primary-process market-data lease holder.
    ///
    /// @param leaseManager the market-data lease manager
    /// @return the market-data lease holder
    @Bean
    public MarketDataLeaseHolder marketDataLeaseHolder(
            final @Qualifier("marketDataLeaseManager") LeaseManager leaseManager) {
        return new MarketDataLeaseHolder(leaseManager);
    }

    /// Opens the Chronicle Queue as the primary-side writer.
    ///
    /// @param marketData market-data properties (Chronicle relay settings)
    /// @return the primary relay channel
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
    ///
    /// @param channel the relay channel to publish on
    /// @return the relay publisher
    @Bean
    public RelayPublisher relayPublisher(final RelayChannel channel) {
        return new RelayPublisher(channel);
    }

    /// T-0110 `MatchingEventBroker` for the primary md-process. Registers
    /// `DepthCacheUpdater` first then `RelayMatchingEventPublisher`.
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
