/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies each category enum exposes the right `FeatureCategory`,
/// the expected status assignment per constant (Implemented vs.
/// Unimplemented(T-NNNN)), and is non-empty. The exact values per
/// category are the contract surface — failures here mean someone
/// renamed or removed a catalog value without updating consumers.
@Tag("unit")
class CategoryEnumsTest {

    private static final List<Class<? extends Enum<?>>> ALL_CATEGORY_ENUMS = List.of(
            OrderTypeFeature.class,
            TifFeature.class,
            SideFeature.class,
            PegTypeFeature.class,
            ExecInstFeature.class,
            MassOpFeature.class,
            QuoteFeature.class,
            CrossMultilegFeature.class,
            PostTradeFeature.class,
            MarketDataFeature.class,
            PreTradeFeature.class,
            SessionLayerFeature.class,
            AuxChannelFeature.class);

    @Test
    void thereAreThirteenCategoryEnums() {
        // The number 13 is a hard contract surface — the documentation,
        // MarketFeatureSet record arity, and FeatureCategory enum all
        // reflect it. If this fails, a category was added or removed
        // without updating those.
        assertThat(ALL_CATEGORY_ENUMS).hasSize(13);
        assertThat(FeatureCategory.values()).hasSize(13);
    }

    @Test
    void everyConstantHasNonNullStatusAndCategory() {
        for (final Class<? extends Enum<?>> type : ALL_CATEGORY_ENUMS) {
            for (final Enum<?> e : type.getEnumConstants()) {
                CatalogValue v = (CatalogValue) e;
                assertThat(v.status())
                        .as("%s.%s status", type.getSimpleName(), v.name())
                        .isNotNull();
                assertThat(v.category())
                        .as("%s.%s category", type.getSimpleName(), v.name())
                        .isNotNull();
            }
        }
    }

    @Test
    void categoriesAreInternallyConsistent() {
        // Every constant's category() must match a single FeatureCategory
        // value, and all constants in a given enum must declare the same
        // category — otherwise generic dispatch (Map<FeatureCategory, ...>)
        // breaks.
        for (final Class<? extends Enum<?>> type : ALL_CATEGORY_ENUMS) {
            FeatureCategory firstCat = ((CatalogValue) type.getEnumConstants()[0]).category();
            for (final Enum<?> e : type.getEnumConstants()) {
                CatalogValue v = (CatalogValue) e;
                assertThat(v.category())
                        .as("%s.%s category", type.getSimpleName(), v.name())
                        .isEqualTo(firstCat);
            }
        }
    }

    @Test
    void implementedConstantsForOrderTypes() {
        // T-0025 (Feature 035) flipped MOO/LOO/MOC/LOC from Unimplemented to Implemented.
        // The T-0030 advanced-order-types bundle was split (2026-05-11) into per-type
        // task IDs T-0066/T-0067/T-0068/T-0069.
        assertImplemented(OrderTypeFeature.MARKET, OrderTypeFeature.LIMIT,
                OrderTypeFeature.STOP, OrderTypeFeature.STOP_LIMIT,
                OrderTypeFeature.ICEBERG, OrderTypeFeature.PEGGED,
                OrderTypeFeature.MOO, OrderTypeFeature.LOO,
                OrderTypeFeature.MOC, OrderTypeFeature.LOC);
        assertUnimplemented("T-0066", OrderTypeFeature.TRAILING_STOP);
        assertUnimplemented("T-0067", OrderTypeFeature.DISCRETIONARY);
        assertUnimplemented("T-0068", OrderTypeFeature.OCO);
        assertUnimplemented("T-0069", OrderTypeFeature.BRACKET);
    }

    @Test
    void implementedConstantsForTimeInForce() {
        // T-0025 (Feature 035) flipped OPG/CLO from Unimplemented to Implemented;
        // GTX remains deferred to a follow-up task (still tagged T-0025 — see TD-16).
        assertImplemented(TifFeature.DAY, TifFeature.GTC, TifFeature.IOC,
                TifFeature.FOK, TifFeature.GTD,
                TifFeature.OPG, TifFeature.CLO);
        assertUnimplemented("T-0025", TifFeature.GTX);
    }

    @Test
    void implementedConstantsForSides() {
        assertImplemented(SideFeature.BUY, SideFeature.SELL);
        assertUnimplemented("T-0026", SideFeature.SELL_SHORT,
                SideFeature.SELL_SHORT_EXEMPT);
    }

    @Test
    void implementedConstantsForPegTypes() {
        // The T-0030 advanced-order-types bundle was split (2026-05-11):
        // Pegged-to-Last shipped under T-0065; Pegged-to-Primary remains
        // deferred under T-0070 (requires external SIP feed).
        assertImplemented(PegTypeFeature.PRIMARY, PegTypeFeature.MIDPOINT,
                PegTypeFeature.MARKET, PegTypeFeature.LAST);
        assertUnimplemented("T-0070", PegTypeFeature.BID_ASK);
    }

    @Test
    void everyExecInstValueImplementedAfterT0028T0044T0045T0046() {
        // T-0028 flipped PDI / DNI / DNR. T-0044 added the
        // matching-engine AON facility (AON). T-0045 added the
        // session-side suspend state machine (SUSPEND). T-0046 wired
        // the `CinbBestPriceMonitor` (CINB). All `ExecInst` catalog
        // values are now Implemented.
        assertImplemented(ExecInstFeature.AON, ExecInstFeature.PDI,
                ExecInstFeature.DNI, ExecInstFeature.DNR,
                ExecInstFeature.SUSPEND, ExecInstFeature.CINB);
    }

    @Test
    void everyMassOpIsImplementedAfterT0029() {
        // T-0029 flipped MASS_CANCEL / MASS_STATUS / MASS_ACTION from
        // Unimplemented to Implemented.
        assertImplemented(MassOpFeature.MASS_CANCEL,
                MassOpFeature.MASS_STATUS,
                MassOpFeature.MASS_ACTION);
    }

    @Test
    void implementedConstantsForQuoteManagement() {
        assertImplemented(QuoteFeature.RFQ, QuoteFeature.QUOTE_STATUS_REQUEST);
        assertUnimplemented("T-0018", QuoteFeature.RFS);
        assertUnimplemented("T-0032", QuoteFeature.MASS_QUOTE);
    }

    @Test
    @DisplayName("cross and multileg are unimplemented T0031 and instrument discovery is implemented")
    void crossAndMultilegAreUnimplementedT0031AndInstrumentDiscoveryIsImplemented() {
        assertUnimplemented("T-0031", CrossMultilegFeature.CROSS, CrossMultilegFeature.MULTILEG);
        // Feature 041 (T-0294): single-instrument definitions and lists.
        assertImplemented(CrossMultilegFeature.SECURITY_DEFINITION_REQUEST);
        assertImplemented(CrossMultilegFeature.SECURITY_LIST_REQUEST);
    }

    @Test
    void everyPostTradeIsUnimplementedT0033() {
        assertAllUnimplemented("T-0033", PostTradeFeature.values());
    }

    @Test
    void implementedConstantsForMarketData() {
        // T-0035: SECURITY_STATUS / TRADING_SESSION_STATUS / LULD_STATUS
        // flipped from Unimplemented("T-0035") to Implemented. LULD trigger
        // logic itself depends on T-0026 (NBB reference data) but the
        // plumbing — broadcaster + plugin SPI + cache listener + catalog
        // gate — is in place at the matching/session boundary.
        assertImplemented(MarketDataFeature.SNAPSHOT, MarketDataFeature.INCREMENTAL,
                MarketDataFeature.SECURITY_STATUS,
                MarketDataFeature.TRADING_SESSION_STATUS,
                MarketDataFeature.LULD_STATUS);
    }

    @Test
    void implementedConstantsForPreTrade() {
        assertImplemented(PreTradeFeature.PRICE_BAND,
                PreTradeFeature.POSITION_LIMITS,
                PreTradeFeature.DAILY_VOLUME_LIMITS,
                PreTradeFeature.OPEN_EXPOSURE_LIMITS,
                PreTradeFeature.RATE_LIMITING,
                PreTradeFeature.DUPLICATE_CLORDID_CHECK);
        assertUnimplemented("T-0027", PreTradeFeature.SELF_MATCH_PREVENTION,
                PreTradeFeature.WASH_TRADE_PREVENTION);
        assertUnimplemented("T-0026", PreTradeFeature.SHORT_SALE_PRICE_TEST);
    }

    @Test
    void implementedConstantsForSessionLayer() {
        assertImplemented(SessionLayerFeature.RESEND_REQUEST,
                SessionLayerFeature.CANCEL_ON_DISCONNECT,
                SessionLayerFeature.MULTI_SESSION_PER_FIRM,
                // T-0034 / ADR-034: FIXT.1.1 logon negotiation now wired on the
                // market-data acceptor.
                SessionLayerFeature.FIXT_1_1,
                // T-0181: order-entry dialect negotiation (Feature 040 Rule NEG-5).
                SessionLayerFeature.OE_DIALECT_NEGOTIATION);
        assertUnimplemented("T-0034", SessionLayerFeature.PASSWORD_EXPIRY,
                SessionLayerFeature.TLS);
    }

    @Test
    void everyAuxChannelIsImplemented() {
        assertImplemented(AuxChannelFeature.DROP_COPY,
                AuxChannelFeature.ADMIN_FIX, AuxChannelFeature.ADMIN_REST);
    }

    private static void assertImplemented(final CatalogValue... values) {
        for (final CatalogValue v : values) {
            assertThat(v.status())
                    .as("%s.%s should be Implemented", v.category(), v.name())
                    .isInstanceOf(FeatureStatus.Implemented.class);
        }
    }

    private static void assertUnimplemented(final String expectedTaskId, final CatalogValue... values) {
        for (final CatalogValue v : values) {
            assertThat(v.status())
                    .as("%s.%s should be Unimplemented", v.category(), v.name())
                    .isInstanceOf(FeatureStatus.Unimplemented.class);
            String actualTask = ((FeatureStatus.Unimplemented) v.status()).taskId();
            assertThat(actualTask)
                    .as("%s.%s task id", v.category(), v.name())
                    .isEqualTo(expectedTaskId);
        }
    }

    // Wrapper so the helper accepts an Enum<?>[] without repeated casts.
    private static void assertAllUnimplemented(final String taskId, final Enum<?>[] values) {
        CatalogValue[] cv = Arrays.stream(values)
                .map(e -> (CatalogValue) e)
                .toArray(CatalogValue[]::new);
        assertUnimplemented(taskId, cv);
    }
}
