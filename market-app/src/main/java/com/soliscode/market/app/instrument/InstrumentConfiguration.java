/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.util.List;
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
                Instrument instrument = toInstrument(cfg);
                overlay.applyInstrumentCreated(instrument, Principal.SYSTEM);
                // T-0258, T-0290: the instrument's tick and price bounds as a participant sees them.
                LOG.info("Instrument {} (id {}): tick {}, price {} to {} (prices to {} decimals)",
                        instrument.symbol(), instrument.id(), PriceScale.format(instrument.tickSize()),
                        boundForLog(instrument.minPrice()), boundForLog(instrument.maxPrice()),
                        PriceScale.DECIMALS);
            }
        }

        /// The instrument an entry of `market.instruments[]` seeds.
        ///
        /// @param cfg the entry
        /// @return the instrument
        static Instrument toInstrument(final InstrumentsProperties.InstrumentConfig cfg) {
            InstrumentsProperties.InstrumentConfig.PriceBandInstrument band = cfg.priceBand();
            return new Instrument(
                    cfg.id(),
                    cfg.symbol(),
                    cfg.tickUnits(),
                    cfg.lowestPriceUnits(),
                    cfg.highestPriceUnits(),
                    cfg.lotSize() != null ? (long) cfg.lotSize() : 1L,
                    orZero(cfg.maxQty()),
                    resolveTradingMode(cfg.tradingMode()),
                    cfg.minQty() != null ? cfg.minQty() : 1L,
                    orZero(cfg.maxQty()),
                    band != null && band.enabled(),
                    priceBandReference(band),
                    band != null ? band.widthBps() : 0,
                    cfg.minDisplayQty() != null ? (long) cfg.minDisplayQty() : 0L,
                    false,
                    false,
                    groupId(cfg.groupId()),
                    0L,
                    0L,
                    overrides(cfg),
                    cfg.referenceOrNone());
        }

        private static long orZero(final @Nullable Long value) {
            return value != null ? value : 0L;
        }

        private static String boundForLog(final long price) {
            return price > 0 ? PriceScale.format(price) : "(none)";
        }

        /// The price band's reference, `LAST_TRADE` when the entry names none.
        ///
        /// @param band the entry's price band, or `null`
        /// @return the reference's name
        static String priceBandReference(
                final InstrumentsProperties.InstrumentConfig.@Nullable PriceBandInstrument band) {
            return band != null && band.reference() != null ? band.reference().name() : "LAST_TRADE";
        }

        /// The instrument's group, `DEFAULT` when the entry names none.
        ///
        /// @param groupId the entry's group, or `null`
        /// @return the group
        static String groupId(final @Nullable String groupId) {
            return groupId != null && !groupId.isBlank() ? groupId : "DEFAULT";
        }

        /// The instrument-tier overrides an entry seeds into the live `Instrument.configOverrides()`:
        /// T-0162 the RFQ quote window (replacing the former static `rfqWindowsBySymbol` map; runtime
        /// changes thereafter flow through `UPDATE_INSTRUMENT`), T-0289 the price basis and contract
        /// multiplier, T-0303 the quote presentation, T-0304 the dealer list and window type (so they
        /// can be changed at runtime, PATCH /admin/instruments/{id}), T-0311 the dealers-per-request
        /// bounds, T-0313 the disclosure model and anonymous minimum, T-0314 the dealer-feedback level,
        /// T-0312 the size disclosure, T-0358 the minimum quote size and T-0361 the quote life.
        ///
        /// @param cfg the entry
        /// @return the overrides, [InstrumentConfigOverrides#NONE] when the entry sets none
        static InstrumentConfigOverrides overrides(final InstrumentsProperties.InstrumentConfig cfg) {
            InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig rfq = cfg.rfq();
            InstrumentConfigOverrides overrides = rfq == null
                    ? new InstrumentConfigOverrides(null, null, null, null, null, null, null, null,
                            cfg.priceBasis(), cfg.contractMultiplier(), null, null, null, null, null, null, null,
                            null, null)
                    : new InstrumentConfigOverrides(null, rfq.quoteWindow(), rfqDealers(rfq.dealers()), null,
                            null, null, rfq.quoteWindowType(), null, cfg.priceBasis(), cfg.contractMultiplier(),
                            rfq.quotePresentation(), rfq.dealersPerRequestMin(), rfq.dealersPerRequestMax(),
                            rfq.anonymizationStrategy(), rfq.anonymizationMinDealers(), rfq.dealerFeedback(),
                            rfq.showSizeToDealers(), rfq.minQuoteSize(), rfq.quoteLife());
            return overrides.equals(InstrumentConfigOverrides.NONE) ? InstrumentConfigOverrides.NONE : overrides;
        }

        private static @Nullable Set<String> rfqDealers(final @Nullable List<String> dealers) {
            return dealers != null && !dealers.isEmpty() ? Set.copyOf(dealers) : null;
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
