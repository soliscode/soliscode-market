package com.soliscode.market.app.instrument;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

import jakarta.annotation.PostConstruct;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.databind.ObjectMapper;

/// Wires the `InstrumentService` beans for Feature 031 Phase 5.
///
/// Topology A (single process): produces a plain `InMemoryInstrumentService`.
/// Topology B/C primary: wraps it in `CommandLogInstrumentService` so
/// mutations also publish to the admin broadcast channel.
/// Topology B/C relay / standby: produces a plain `InMemoryInstrumentService`
/// and starts an `InstrumentBroadcastTailer` that populates it from the
/// channel.
///
/// YAML-configured instruments (`market.instruments[]`) are seeded into the
/// service at startup via `InstrumentBootstrap` (primary / standalone only —
/// relays receive them through replay).
@Configuration
public class InstrumentConfiguration {

    /// Creates instrument configuration.
    public InstrumentConfiguration() {}

    /// Creates the shared in-memory instrument service. Always present;
    /// the primary-side `CommandLogInstrumentService` wraps this and
    /// the relay-side `InstrumentBroadcastTailer` applies to it.
    ///
    /// @return the in-memory overlay
    @Bean
    public InMemoryInstrumentService inMemoryInstrumentService() {
        return new InMemoryInstrumentService();
    }

    /// Topology B/C primary — wraps the in-memory service with the
    /// broadcast-publishing `CommandLogInstrumentService`. Gated on
    /// `market.admin.broadcast.mode=PRIMARY`.
    ///
    /// @param inner   in-memory overlay
    /// @param channel primary-side admin broadcast channel (writer)
    /// @param mapper  Jackson mapper
    /// @return the primary-facing service wrapping `inner`
    @Bean
    @Primary
    @ConditionalOnExpression("'${market.admin.broadcast.mode:}'.equals('PRIMARY')")
    public InstrumentService primaryInstrumentService(
            final InMemoryInstrumentService inner,
            final AdminBroadcastChannel channel,
            final ObjectMapper mapper) {
        return new CommandLogInstrumentService(inner, channel, mapper);
    }

    /// Creates the per-record instrument dispatcher for relay processes.
    /// Registered on `market.admin.broadcast.mode=TAILER` and wired into
    /// `ConfigBroadcastTailer`'s extra-handlers list so instrument records
    /// arrive on the same poll loop + channel.
    ///
    /// @param inner   the in-memory overlay to populate
    /// @param mapper  Jackson mapper
    /// @return the instrument dispatcher
    @Bean
    @ConditionalOnExpression("'${market.admin.broadcast.mode:}'.equals('TAILER')")
    public Consumer<AdminBroadcastFrame.Decoded> instrumentBroadcastDispatcher(
            final InMemoryInstrumentService inner,
            final ObjectMapper mapper) {
        return new InstrumentBroadcastTailer(inner, mapper);
    }

    /// Seeds `market.instruments[]` into the `InMemoryInstrumentService` at
    /// startup. Seeds bypass the broadcast channel — they're local config, not
    /// runtime mutations. Relay processes receive runtime mutations through
    /// their tailer.
    ///
    /// @param overlay the in-memory overlay to seed
    /// @param instrumentsProps instrument catalog properties (source of `market.instruments[]`)
    /// @param jdbcStore Feature 041: the instrument store on the JDBC source, applied after the
    ///        settings
    /// @return the bootstrap runner
    @Bean
    public InstrumentBootstrap instrumentBootstrap(
            final InMemoryInstrumentService overlay,
            final InstrumentsProperties instrumentsProps,
            final ObjectProvider<InstrumentJdbcStore> jdbcStore) {
        return new InstrumentBootstrap(overlay, instrumentsProps, jdbcStore.getIfAvailable());
    }

    /// Seeds `market.instruments[]` into `InMemoryInstrumentService` at
    /// context startup.
    public static final class InstrumentBootstrap {

        private static final Logger LOG = LoggerFactory.getLogger(InstrumentBootstrap.class);

        private final InMemoryInstrumentService overlay;
        private final InstrumentsProperties instrumentsProps;
        private final @Nullable InstrumentJdbcStore jdbcStore;

        /// Creates the bootstrap runner.
        ///
        /// @param overlayArg the service to seed
        /// @param instrumentsPropsArg instrument catalog properties
        public InstrumentBootstrap(final InMemoryInstrumentService overlayArg,
                                   final InstrumentsProperties instrumentsPropsArg) {
            this(overlayArg, instrumentsPropsArg, null);
        }

        /// Creates the bootstrap runner with the JDBC instrument store (Feature 041).
        ///
        /// @param overlayArg the service to seed
        /// @param instrumentsPropsArg instrument catalog properties
        /// @param jdbcStoreArg the store applied after the settings, or `null`
        public InstrumentBootstrap(final InMemoryInstrumentService overlayArg,
                                   final InstrumentsProperties instrumentsPropsArg,
                                   final @Nullable InstrumentJdbcStore jdbcStoreArg) {
            this.overlay = overlayArg;
            this.instrumentsProps = instrumentsPropsArg;
            this.jdbcStore = jdbcStoreArg;
        }

        /// Called by Spring after construction; seeds `market.instruments[]`
        /// into the overlay.
        @PostConstruct
        public void seed() {
            seedFromSettings();
            if (jdbcStore != null) {
                jdbcStore.loadInto(overlay);
            }
        }

        private void seedFromSettings() {
            if (instrumentsProps.instruments() == null) {
                return;
            }
            for (final InstrumentsProperties.InstrumentConfig cfg : instrumentsProps.instruments()) {
                if (cfg == null || cfg.symbol() == null || cfg.symbol().isBlank()) {
                    continue;
                }
                if (overlay.findInstrument(cfg.id()).isPresent()) {
                    continue;
                }
                boolean pbEnabled = cfg.priceBand() != null && cfg.priceBand().enabled();
                String pbRef = (cfg.priceBand() != null && cfg.priceBand().reference() != null)
                        ? cfg.priceBand().reference().name()
                        : "LAST_TRADE";
                int pbWidthBps = cfg.priceBand() != null ? cfg.priceBand().widthBps() : 0;

                String groupId = cfg.groupId() != null && !cfg.groupId().isBlank()
                        ? cfg.groupId() : "DEFAULT";

                // T-0162 — seed the per-instrument (Tier 1) RFQ quote-window
                // override from boot YAML (`market.instruments[].rfq.quote-window`)
                // into the live `Instrument.configOverrides()`. This replaces the
                // former static `rfqWindowsBySymbol` map in the resolver wiring;
                // runtime changes thereafter flow through `UPDATE_INSTRUMENT`.
                Duration rfqWindow = (cfg.rfq() != null) ? cfg.rfq().quoteWindow() : null;
                // T-0289: the price basis and contract multiplier are instrument-tier overrides too;
                // T-0303: so is the RFQ quote presentation.
                QuotePresentation presentation = cfg.rfq() != null ? cfg.rfq().quotePresentation() : null;
                // T-0304: the instrument's RFQ dealer list and window type are instrument-tier
                // overrides too, so they can be changed at runtime (PATCH /admin/instruments/{id}).
                Set<String> rfqDealers = cfg.rfq() != null && cfg.rfq().dealers() != null
                        && !cfg.rfq().dealers().isEmpty()
                        ? Set.copyOf(cfg.rfq().dealers()) : null;
                RfqWindowType rfqWindowType = cfg.rfq() != null ? cfg.rfq().quoteWindowType() : null;
                // T-0311: so are the dealers-per-request bounds.
                Integer perRequestMin = cfg.rfq() != null ? cfg.rfq().dealersPerRequestMin() : null;
                Integer perRequestMax = cfg.rfq() != null ? cfg.rfq().dealersPerRequestMax() : null;
                // T-0313: and the disclosure model and anonymous minimum.
                RfqDisclosure disclosure = cfg.rfq() != null ? cfg.rfq().anonymizationStrategy() : null;
                Integer anonymousMin = cfg.rfq() != null ? cfg.rfq().anonymizationMinDealers() : null;
                // T-0314: and the dealer-feedback level.
                RfqDealerFeedback feedback = cfg.rfq() != null ? cfg.rfq().dealerFeedback() : null;
                // T-0312: and the size disclosure.
                Boolean showSize = cfg.rfq() != null ? cfg.rfq().showSizeToDealers() : null;
                // T-0358: and the minimum quote size.
                Long minQuoteSize = cfg.rfq() != null ? cfg.rfq().minQuoteSize() : null;
                // T-0361: and the quote life.
                RfqQuoteLife quoteLife = cfg.rfq() != null ? cfg.rfq().quoteLife() : null;
                InstrumentConfigOverrides overrides =
                        rfqWindow != null || cfg.priceBasis() != null || cfg.contractMultiplier() != null
                                || presentation != null || rfqDealers != null || rfqWindowType != null
                                || perRequestMin != null || perRequestMax != null
                                || disclosure != null || anonymousMin != null || feedback != null
                                || showSize != null || minQuoteSize != null || quoteLife != null
                        ? new InstrumentConfigOverrides(null, rfqWindow, rfqDealers, null, null, null,
                                rfqWindowType, null, cfg.priceBasis(), cfg.contractMultiplier(), presentation,
                                perRequestMin, perRequestMax, disclosure, anonymousMin, feedback, showSize,
                                minQuoteSize, quoteLife)
                        : InstrumentConfigOverrides.NONE;

                Instrument instrument = new Instrument(
                        cfg.id(),
                        cfg.symbol(),
                        cfg.tickUnits(),
                        cfg.lowestPriceUnits(),
                        cfg.highestPriceUnits(),
                        cfg.lotSize() != null ? (long) cfg.lotSize() : 1L,
                        cfg.maxQty() != null ? cfg.maxQty() : 0L,
                        resolveTradingMode(cfg.tradingMode()),
                        cfg.minQty() != null ? cfg.minQty() : 1L,
                        cfg.maxQty() != null ? cfg.maxQty() : 0L,
                        pbEnabled,
                        pbRef,
                        pbWidthBps,
                        cfg.minDisplayQty() != null ? (long) cfg.minDisplayQty() : 0L,
                        false,
                        false,
                        groupId,
                        0L,
                        0L,
                        overrides,
                        cfg.referenceOrNone());
                overlay.applyInstrumentCreated(instrument, Principal.SYSTEM);
                // T-0258, T-0290: the instrument's tick and price bounds as a participant sees them.
                LOG.info("Instrument {} (id {}): tick {}, price {} to {} (prices to {} decimals)",
                        instrument.symbol(), instrument.id(), PriceScale.format(instrument.tickSize()),
                        instrument.minPrice() > 0 ? PriceScale.format(instrument.minPrice()) : "(none)",
                        instrument.maxPrice() > 0 ? PriceScale.format(instrument.maxPrice()) : "(none)",
                        PriceScale.DECIMALS);
            }
        }

        /// A price as it is written on the wire (ADR 046).
        static String wirePrice(final long price) {
            return PriceScale.format(price);
        }

        private static TradingMode resolveTradingMode(
                final @Nullable String value) {
            if (value == null) {
                return TradingMode.ORDER;
            }
            return switch (value.toUpperCase(Locale.ROOT)) {
                case "RFQ"  -> TradingMode.RFQ;
                case "BOTH" -> TradingMode.BOTH;
                default     -> TradingMode.ORDER;
            };
        }
    }
}
