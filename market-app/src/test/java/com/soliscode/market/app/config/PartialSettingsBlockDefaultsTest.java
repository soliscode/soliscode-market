/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.RfqDisclosure;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0280: within a nested settings block, a setting left out takes its default whether or not the
/// block's other settings are given. Each case binds the block given in part, as a settings file
/// or the command line does, beside the module's `application.yml`.
@Tag("unit")
class PartialSettingsBlockDefaultsTest {

    /// The roots under test.
    @EnableConfigurationProperties({
            AdminProperties.class,
            MarketDataProperties.class,
            MatchingProperties.class,
            RateLimitProperties.class,
            RfqProperties.class,
            SessionStoreProperties.class,
            SessionsProperties.class,
            TradingScheduleProperties.class
    })
    static class TestConfig { }

    private static ConfigurableApplicationContext boot(final String... settings) {
        List<String> args = new ArrayList<>(List.of("--spring.main.banner-mode=off"));
        args.addAll(List.of(settings));
        return new SpringApplicationBuilder(TestConfig.class)
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }

    /// The anonymization, quote-selection and quote-type blocks have one setting each. Spring builds
    /// a nested record only when one of its own settings is given, so a block given without its
    /// setting (here with a misspelt key, as `quote-type: {default: TRADEABLE}` was in the
    /// system-test profiles) binds as absent, and its reader's default applies. The records also
    /// default a missing value themselves.
    @Test
    @DisplayName("rfq one setting blocks given without their setting bind as absent and the records default the value")
    void rfqOneSettingBlocksGivenWithoutTheirSettingBindAsAbsentAndTheRecordsDefaultTheValue() {
        try (ConfigurableApplicationContext ctx = boot(
                "--market.rfq.anonymization.strategie=FULL_DISCLOSURE",
                "--market.rfq.quote-selection.strategie=WEIGHTED",
                "--market.rfq.quote-type.default=INDICATIVE")) {
            RfqProperties rfq = ctx.getBean(RfqProperties.class);
            assertThat(rfq.anonymization()).isNull();
            assertThat(rfq.quoteSelection()).isNull();
            assertThat(rfq.quoteType()).isNull();
        }
        assertThat(new RfqProperties.Anonymization(null, 1).strategy()).isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(RfqProperties.Anonymization.defaults().minDealers()).isEqualTo(1);
        assertThat(new RfqProperties.QuoteSelection(null).strategy())
                .isEqualTo(RfqProperties.QuoteSelection.SelectionStrategy.BEST_PRICE);
        assertThat(new RfqProperties.QuoteType(null).defaultValue())
                .isEqualTo(RfqProperties.QuoteType.QuoteTypeDefault.TRADEABLE);
    }

    @Test
    @DisplayName("rfq quote window timer and pool sizes take their defaults when the block is given in part")
    void rfqQuoteWindowTimerAndPoolSizesTakeTheirDefaultsWhenTheBlockIsGivenInPart() {
        try (ConfigurableApplicationContext ctx = boot("--market.rfq.quote-window.min-dealers=2")) {
            RfqProperties rfq = ctx.getBean(RfqProperties.class);
            assertThat(rfq.quoteWindow()).isNotNull();
            assertThat(rfq.quoteWindow().timerSeconds()).isEqualTo(RfqProperties.QuoteWindow.DEFAULT_TIMER_SECONDS);
            assertThat(rfq.quoteWindow().defaultType()).isEqualTo(RfqProperties.QuoteWindow.WindowType.TIMER);
            assertThat(rfq.quoteWindow().minDealers()).isEqualTo(2);
            assertThat(rfq.maxConcurrentRfqs()).isEqualTo(RfqProperties.DEFAULT_MAX_CONCURRENT_RFQS);
            assertThat(rfq.maxDealers()).isEqualTo(RfqProperties.DEFAULT_MAX_DEALERS);
        }
    }

    @Test
    @DisplayName("reference price store type is none when only the file path is given")
    void referencePriceStoreTypeIsNoneWhenOnlyTheFilePathIsGiven() {
        try (ConfigurableApplicationContext ctx = boot("--market.session.reference-price.file-path=/tmp/ref")) {
            SessionStoreProperties.ReferencePrice rp = ctx.getBean(SessionStoreProperties.class).referencePrice();
            assertThat(rp).isNotNull();
            assertThat(rp.storeType()).isEqualTo(SessionStoreProperties.ReferencePrice.ReferencePriceStoreType.NONE);
        }
    }

    @Test
    @DisplayName("admin transport timeout is 5000 when another transport setting is given")
    void adminTransportTimeoutIs5000WhenAnotherTransportSettingIsGiven() {
        try (ConfigurableApplicationContext ctx = boot("--market.admin.transport.type=SOCKET")) {
            AdminProperties.AdminTransportConfig transport = ctx.getBean(AdminProperties.class).transport();
            assertThat(transport).isNotNull();
            assertThat(transport.timeoutMs()).isEqualTo(AdminProperties.AdminTransportConfig.DEFAULT_TIMEOUT_MS);
        }
    }

    @Test
    @DisplayName("otr window is 60 s when only the max ratio is given")
    void otrWindowIs60sWhenOnlyTheMaxRatioIsGiven() {
        try (ConfigurableApplicationContext ctx = boot("--market.rate-limit.otr.max-ratio=10")) {
            RateLimitProperties.Otr otr = ctx.getBean(RateLimitProperties.class).otr();
            assertThat(otr).isNotNull();
            assertThat(otr.windowSeconds()).isEqualTo(RateLimitProperties.Otr.DEFAULT_WINDOW_SECONDS);
        }
    }

    @Test
    @DisplayName("weights left out take their type's default when one weight is given")
    void weightsLeftOutTakeTheirDefaultWhenOneWeightIsGiven() {
        try (ConfigurableApplicationContext ctx = boot("--market.rate-limit.weights.cancel=2",
                "--market.rate-limit.weights.quote=0")) {
            RateLimitProperties.Weights w = ctx.getBean(RateLimitProperties.class).weights();
            assertThat(w).isNotNull();
            assertThat(w.cancel()).isEqualTo(2.0);
            assertThat(w.quote()).as("0 stays 0: that message type is free").isEqualTo(0.0);
            assertThat(List.of(w.newOrder(), w.cancelReplace(), w.quoteRequest(), w.quoteResponse()))
                    .containsOnly(RateLimitProperties.Weights.DEFAULT_WEIGHT);
            assertThat(List.of(w.massCancel(), w.quoteCancel())).as("T-0375: the cancel types default to 0")
                    .containsOnly(RateLimitProperties.Weights.DEFAULT_CANCEL_WEIGHT);
        }
    }

    @Test
    @DisplayName("incremental sizes take their defaults when only enabled is given")
    void incrementalSizesTakeTheirDefaultsWhenOnlyEnabledIsGiven() {
        try (ConfigurableApplicationContext ctx = boot("--market.market-data.incremental.enabled=false")) {
            MarketDataProperties.Incremental inc = ctx.getBean(MarketDataProperties.class).incremental();
            assertThat(inc).isNotNull();
            assertThat(inc.maxDeltaEntries()).isEqualTo(MarketDataProperties.Incremental.DEFAULT_MAX_DELTA_ENTRIES);
            assertThat(inc.relayDeltaQueueCapacity())
                    .isEqualTo(MarketDataProperties.Incremental.DEFAULT_RELAY_DELTA_QUEUE_CAPACITY);
        }
    }

    @Test
    @DisplayName("peg types and cascade depth take their defaults when only enabled is given")
    void pegTypesAndCascadeDepthTakeTheirDefaultsWhenOnlyEnabledIsGiven() {
        try (ConfigurableApplicationContext ctx = boot("--market.matching.peg.enabled=true")) {
            MatchingProperties.Peg peg = ctx.getBean(MatchingProperties.class).peg();
            assertThat(peg).isNotNull();
            assertThat(peg.enabledTypes()).containsExactlyElementsOf(MatchingProperties.Peg.DEFAULT_ENABLED_TYPES);
            assertThat(peg.repriceCascadeDepthLimit())
                    .isEqualTo(MatchingProperties.Peg.DEFAULT_REPRICE_CASCADE_DEPTH_LIMIT);
        }
    }

    @Test
    @DisplayName("auth lockout schedule zone and admin roles take their defaults")
    void authLockoutScheduleZoneAndAdminRolesTakeTheirDefaults() {
        try (ConfigurableApplicationContext ctx = boot("--market.admin.rest.api-key=k")) {
            SessionsProperties sessions = ctx.getBean(SessionsProperties.class);
            assertThat(sessions.maxAuthFailures()).isEqualTo(SessionsProperties.DEFAULT_MAX_AUTH_FAILURES);
            assertThat(sessions.authFailureWindowSeconds())
                    .isEqualTo(SessionsProperties.DEFAULT_AUTH_FAILURE_WINDOW_SECONDS);
            assertThat(sessions.authLockoutSeconds()).isEqualTo(SessionsProperties.DEFAULT_AUTH_LOCKOUT_SECONDS);
            assertThat(ctx.getBean(TradingScheduleProperties.class).timezone())
                    .isEqualTo(TradingScheduleProperties.DEFAULT_TIMEZONE);
            AdminProperties.AdminRest rest = ctx.getBean(AdminProperties.class).rest();
            assertThat(rest).isNotNull();
            assertThat(rest.roles()).isEmpty();
        }
    }
}
