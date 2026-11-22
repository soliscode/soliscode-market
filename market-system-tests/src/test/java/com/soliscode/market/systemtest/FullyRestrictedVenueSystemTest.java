/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.features.FeatureCategory;
import com.soliscode.market.app.config.FeatureCatalogKeys;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0040 — Feature 034 AC-1: fully-restricted venue end-to-end system test.
///
/// T-0161 (Feature 039): migrated off the boot-time `topology-a-fully-restricted`
/// profile. Runs against the shared `topology-a` context (full feature
/// catalog) and restricts the catalog to `LIMIT` + `DAY` + `BUY` / `SELL` +
/// `MARKET_DATA.SNAPSHOT` **at runtime** via the admin typed-config path in
/// `@BeforeEach`. `TestResetService.resetAll()` (superclass `@BeforeEach`,
/// runs first) reverts the catalog to the booted full set between tests.
///
/// Verifies that:
/// 1. A `Limit + Day + Buy` `NewOrderSingle` is accepted.
/// 2. Each disabled `OrdType`, `TimeInForce`, `Side` yields
///    `ExecType=Rejected` with `OrdRejReason=11` and the canonical catalog
///    vocabulary in `Text (58)`.
/// 3. A `QuoteRequest (35=R)` on the order-entry port is rejected with
///    `BusinessMessageReject (35=j) BusinessRejectReason=3`.
/// 4. An incremental `MarketDataRequest (35=V)` is rejected with
///    `MarketDataRequestReject (35=Y) MDReqRejReason=6` and the canonical vocabulary.
@Tag("system")
class FullyRestrictedVenueSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:restricted");

    /// The fully-restricted catalog: only LIMIT/DAY/BUY-SELL/SNAPSHOT; every
    /// other category empty. Keyed by category; value = CSV of enum names.
    private static final Map<FeatureCategory, String> RESTRICTED = restricted();

    private static Map<FeatureCategory, String> restricted() {
        Map<FeatureCategory, String> m = new LinkedHashMap<>();
        for (final FeatureCategory c : FeatureCategory.values()) {
            m.put(c, "");
        }
        m.put(FeatureCategory.ORDER_TYPES, "LIMIT");
        m.put(FeatureCategory.TIME_IN_FORCE, "DAY");
        m.put(FeatureCategory.SIDES, "BUY,SELL");
        m.put(FeatureCategory.MARKET_DATA, "SNAPSHOT");
        return m;
    }

    /// Runs AFTER the superclass `ensureClients` (resetAll). Restricts the
    /// feature catalog for this test method.
    @BeforeEach
    void restrictCatalog(final @Autowired SystemConfigService systemConfigService,
                         final @Autowired FeatureCatalogKeys featureCatalogKeys) throws Exception {
        for (final Map.Entry<FeatureCategory, String> e : RESTRICTED.entrySet()) {
            systemConfigService.set(featureCatalogKeys.key(e.getKey()), e.getValue(),
                    ADMIN, "FullyRestrictedVenueSystemTest").get(5, TimeUnit.SECONDS);
        }
    }

    private static String uniqueId() {
        return "FR-" + UUID.randomUUID();
    }

    @Test
    @DisplayName("limit day buy is accepted")
    void limitDayBuyIsAccepted() {
        String clOrdId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("10").price("100").build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isNew();
    }

    @Test
    @DisplayName("market order is rejected with catalog vocab")
    void marketOrderIsRejectedWithCatalogVocab() {
        String clOrdId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('1').timeInForce('0')
                .quantity("10").build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature ORDER_TYPES.MARKET is not enabled at this venue");
    }

    @Test
    @DisplayName("stop order is rejected with catalog vocab")
    void stopOrderIsRejectedWithCatalogVocab() {
        String clOrdId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('3').timeInForce('0')
                .quantity("10").stopPx(new java.math.BigDecimal("99")).build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature ORDER_TYPES.STOP is not enabled at this venue");
    }

    @Test
    @DisplayName("stop limit order is rejected with catalog vocab")
    void stopLimitOrderIsRejectedWithCatalogVocab() {
        String clOrdId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('4').timeInForce('0')
                .quantity("10").price("100")
                .stopPx(new java.math.BigDecimal("99")).build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature ORDER_TYPES.STOP_LIMIT is not enabled at this venue");
    }

    @Test
    @DisplayName("gtc order is rejected with catalog vocab")
    void gtcOrderIsRejectedWithCatalogVocab() {
        String clOrdId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('1') // 1 = GTC
                .quantity("10").price("100").build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature TIME_IN_FORCE.GTC is not enabled at this venue");
    }

    @Test
    @DisplayName("ioc order is rejected with catalog vocab")
    void iocOrderIsRejectedWithCatalogVocab() {
        String clOrdId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('3') // 3 = IOC
                .quantity("10").price("100").build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature TIME_IN_FORCE.IOC is not enabled at this venue");
    }

    @Test
    @DisplayName("fok order is rejected with catalog vocab")
    void fokOrderIsRejectedWithCatalogVocab() {
        String clOrdId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('4') // 4 = FOK
                .quantity("10").price("100").build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature TIME_IN_FORCE.FOK is not enabled at this venue");
    }

    @Test
    @DisplayName("sell short order is rejected with catalog vocab")
    void sellShortOrderIsRejectedWithCatalogVocab() {
        String clOrdId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('5').orderType('2').timeInForce('0') // 5 = SellShort
                .quantity("10").price("100").build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature SIDES.SELL_SHORT is not yet implemented (T-0026); "
                        + "requests will be rejected");
    }

    @Test
    @DisplayName("quote request on order entry port is rejected with catalog vocab")
    void quoteRequestOnOrderEntryPortIsRejectedWithCatalogVocab() {
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(uniqueId())
                .symbol("AAPL")
                .build());

        FixView reject = artioOrderEntryClient.awaitMessage("j", TIMEOUT);
        // BusinessRejectReason=3 (UNSUPPORTED_MESSAGE_TYPE)
        org.assertj.core.api.Assertions.assertThat(reject.getInt(FixTags.BUSINESS_REJECT_REASON))
                .isEqualTo(3);
        org.assertj.core.api.Assertions.assertThat(reject.getString(FixTags.REF_MSG_TYPE))
                .isEqualTo("R");
        org.assertj.core.api.Assertions.assertThat(reject.getString(FixTags.TEXT))
                .isEqualTo("Feature QUOTE_MANAGEMENT.RFQ is not enabled at this venue");
    }

    /// T-0394: the restricted catalog has `MARKET_DATA.SNAPSHOT` only. The reject itself comes
    /// from the market-data gateway's boot-time incremental switch
    /// (`market.market-data.incremental.enabled`, off on `topology-a`), not from the runtime
    /// catalog, which this request does not consult.
    @Test
    @DisplayName("market data incremental request is rejected with catalog vocab")
    void marketDataIncrementalRequestIsRejectedWithCatalogVocab() {
        String reqId = artioMarketDataClient.subscribeIncrementalAndReturnReqId("AAPL");

        FixView reject = artioMarketDataClient.awaitMarketDataRequestReject(TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(reject.msgType()).isEqualTo("Y");
        org.assertj.core.api.Assertions.assertThat(reject.getString(FixTags.MD_REQ_ID))
                .isEqualTo(reqId);
        // MDReqRejReason=6 (unsupported MDUpdateType; T-0217)
        org.assertj.core.api.Assertions.assertThat(reject.getString(FixTags.MD_REQ_REJ_REASON))
                .isEqualTo("6");
        org.assertj.core.api.Assertions.assertThat(reject.getString(FixTags.TEXT))
                .isEqualTo("Feature MARKET_DATA.INCREMENTAL is not enabled at this venue");
    }
}
