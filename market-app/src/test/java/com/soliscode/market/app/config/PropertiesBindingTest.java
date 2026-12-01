/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.lang.reflect.Constructor;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.session.ExecInstCancelReplacePolicy;
import com.soliscode.market.session.MassCancelTotalAffectedSemantics;
import com.soliscode.market.session.MassCancelUnknownInstrument;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0145 acceptance — verifies the per-subsystem properties roots bind
/// correctly under **mixed CLI + YAML** property sources, the scenario
/// that historically produced silent nulls for multi-constructor records
/// (see `feedback_record_constructor_binding.md` /
/// `feedback_spring_nested_record_binding.md`).
///
/// The context boots a real `SpringApplication` so the property-source
/// stack is production-shaped: command-line args (highest precedence) >
/// `properties-binding-test.yml` (via `spring.config.additional-location`)
/// > the module's `application.yml`.
@Tag("unit")
class PropertiesBindingTest {

    /// Minimal registration of the roots under test.
    @EnableConfigurationProperties({
            ArtioProperties.class,
            MatchingProperties.class,
            SessionsProperties.class,
            SessionStoreProperties.class,
            PreTradeProperties.class,
            TradingCalendarProperties.class,
            InstrumentsProperties.class,
            TradingScheduleProperties.class,
            InstrumentGroupsProperties.class,
            RfqProperties.class
    })
    static class TestConfig { }

    private static ConfigurableApplicationContext boot(final String... extraArgs) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.config.additional-location=classpath:/properties-binding-test.yml",
                "--spring.main.banner-mode=off"));
        args.addAll(List.of(extraArgs));
        return new SpringApplicationBuilder(TestConfig.class)
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }

    /// T-0246: `market.instruments[*].eod.settlement-lag-days` binds as a nested record of a
    /// record with several constructors, beside a command-line value on the same root; an
    /// instrument that sets none settles T+2.
    @Test
    @DisplayName("instrument settlement lag binds from yaml and defaults to two days")
    void instrumentSettlementLagBindsFromYamlAndDefaultsToTwoDays() {
        try (ConfigurableApplicationContext ctx = boot("--market.matching.thread-count=7")) {
            List<InstrumentsProperties.InstrumentConfig> instruments =
                    ctx.getBean(InstrumentsProperties.class).instruments();

            assertThat(instruments).extracting(InstrumentsProperties.InstrumentConfig::symbol)
                    .containsExactly("LAG0", "LAG1", "NOLAG");
            assertThat(instruments).extracting(InstrumentsProperties.InstrumentConfig::settlementLagDays)
                    .containsExactly(0, 1, 2);
        }
    }

    /// T-0311: `market.instruments[*].rfq.dealers-per-request-min` and `-max` bind as part of the nested
    /// RFQ record, and `market.instrument-groups.groups[*].rfq-dealers-per-request-min` and `-max` on the
    /// group, beside a command-line value; an instrument that sets none has none.
    @Test
    @DisplayName("rfq dealers per request bounds bind per instrument and per group")
    void rfqDealersPerRequestBoundsBindPerInstrumentAndPerGroup() {
        try (ConfigurableApplicationContext ctx = boot("--market.matching.thread-count=7")) {
            List<InstrumentsProperties.InstrumentConfig> instruments =
                    ctx.getBean(InstrumentsProperties.class).instruments();
            assertThat(instruments).extracting(i -> i.rfq() == null ? null : i.rfq().dealersPerRequestMin())
                    .containsExactly(null, null, 2);
            assertThat(instruments).extracting(i -> i.rfq() == null ? null : i.rfq().dealersPerRequestMax())
                    .containsExactly(null, null, 5);

            List<InstrumentGroupsProperties.GroupConfig> groups =
                    ctx.getBean(InstrumentGroupsProperties.class).groups();
            assertThat(groups).extracting(InstrumentGroupsProperties.GroupConfig::rfqDealersPerRequestMin)
                    .containsExactly(3);
            assertThat(groups).extracting(InstrumentGroupsProperties.GroupConfig::rfqDealersPerRequestMax)
                    .containsExactly(7);
        }
    }

    /// T-0313: `market.instruments[*].rfq.anonymization-strategy` and `-min-dealers` bind as part of the
    /// nested RFQ record, `market.instrument-groups.groups[*].rfq-anonymization-strategy` and
    /// `-min-dealers` on the group, and the venue's `market.rfq.anonymization.strategy` from YAML beside
    /// its `min-dealers` from the command line; an instrument that sets none has none.
    @Test
    @DisplayName("rfq disclosure model and anonymous minimum bind per instrument per group and for the venue")
    void rfqDisclosureModelAndAnonymousMinimumBindPerInstrumentPerGroupAndForTheVenue() {
        try (ConfigurableApplicationContext ctx = boot("--market.rfq.anonymization.min-dealers=3")) {
            List<InstrumentsProperties.InstrumentConfig> instruments =
                    ctx.getBean(InstrumentsProperties.class).instruments();
            assertThat(instruments).extracting(i -> i.rfq() == null ? null : i.rfq().anonymizationStrategy())
                    .containsExactly(null, null, RfqDisclosure.FULL_DISCLOSURE);
            assertThat(instruments).extracting(i -> i.rfq() == null ? null : i.rfq().anonymizationMinDealers())
                    .containsExactly(null, null, 4);

            List<InstrumentGroupsProperties.GroupConfig> groups =
                    ctx.getBean(InstrumentGroupsProperties.class).groups();
            assertThat(groups).extracting(InstrumentGroupsProperties.GroupConfig::rfqAnonymizationStrategy)
                    .containsExactly(RfqDisclosure.POST_TRADE);
            assertThat(groups).extracting(InstrumentGroupsProperties.GroupConfig::rfqAnonymizationMinDealers)
                    .containsExactly(2);

            RfqProperties.Anonymization venue = ctx.getBean(RfqProperties.class).anonymization();
            assertThat(venue).isNotNull();
            assertThat(venue.strategy()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
            assertThat(venue.minDealers()).isEqualTo(3);
        }
    }

    /// T-0313: the venue's `market.rfq.anonymization.min-dealers` is 1 when left out.
    @Test
    @DisplayName("venue anonymous minimum defaults to one")
    void venueAnonymousMinimumDefaultsToOne() {
        try (ConfigurableApplicationContext ctx = boot("--market.matching.thread-count=7")) {
            RfqProperties.Anonymization venue = ctx.getBean(RfqProperties.class).anonymization();
            assertThat(venue).isNotNull();
            assertThat(venue.strategy()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
            assertThat(venue.minDealers()).isEqualTo(RfqProperties.Anonymization.DEFAULT_MIN_DEALERS);
        }
    }

    /// T-0314: `market.instruments[*].rfq.dealer-feedback` binds in the nested RFQ record,
    /// `market.instrument-groups.groups[*].rfq-dealer-feedback` on the group, and the venue's
    /// `market.rfq.dealer-feedback` from the command line beside the YAML `rfq` block; left out, the
    /// venue's is TRADED_AWAY.
    @Test
    @DisplayName("rfq dealer feedback binds per instrument per group and for the venue")
    void rfqDealerFeedbackBindsPerInstrumentPerGroupAndForTheVenue() {
        try (ConfigurableApplicationContext ctx = boot("--market.rfq.dealer-feedback=NONE")) {
            assertThat(ctx.getBean(InstrumentsProperties.class).instruments())
                    .extracting(i -> i.rfq() == null ? null : i.rfq().dealerFeedback())
                    .containsExactly(null, null, RfqDealerFeedback.BEST);
            assertThat(ctx.getBean(InstrumentGroupsProperties.class).groups())
                    .extracting(InstrumentGroupsProperties.GroupConfig::rfqDealerFeedback)
                    .containsExactly(RfqDealerFeedback.COVER);
            assertThat(ctx.getBean(RfqProperties.class).dealerFeedback()).isEqualTo(RfqDealerFeedback.NONE);
        }
        try (ConfigurableApplicationContext ctx = boot("--market.matching.thread-count=7")) {
            assertThat(ctx.getBean(RfqProperties.class).dealerFeedback()).isEqualTo(RfqDealerFeedback.TRADED_AWAY);
        }
    }

    /// T-0312: `market.instruments[*].rfq.show-size-to-dealers` binds in the nested RFQ record,
    /// `market.instrument-groups.groups[*].rfq-show-size-to-dealers` on the group, and the venue's
    /// `market.rfq.show-size-to-dealers` from the command line beside the YAML `rfq` block; left out, the
    /// venue shows the size.
    @Test
    @DisplayName("rfq show size to dealers binds per instrument per group and for the venue")
    void rfqShowSizeToDealersBindsPerInstrumentPerGroupAndForTheVenue() {
        try (ConfigurableApplicationContext ctx = boot("--market.rfq.show-size-to-dealers=false")) {
            assertThat(ctx.getBean(InstrumentsProperties.class).instruments())
                    .extracting(i -> i.rfq() == null ? null : i.rfq().showSizeToDealers())
                    .containsExactly(null, null, Boolean.FALSE);
            assertThat(ctx.getBean(InstrumentGroupsProperties.class).groups())
                    .extracting(InstrumentGroupsProperties.GroupConfig::rfqShowSizeToDealers)
                    .containsExactly(Boolean.TRUE);
            assertThat(ctx.getBean(RfqProperties.class).showSizeToDealers()).isFalse();
        }
        try (ConfigurableApplicationContext ctx = boot("--market.matching.thread-count=7")) {
            assertThat(ctx.getBean(RfqProperties.class).showSizeToDealers()).isTrue();
        }
    }

    /// T-0358: `market.instruments[*].rfq.min-quote-size` binds in the nested RFQ record,
    /// `market.instrument-groups.groups[*].rfq-min-quote-size` on the group, and the venue's
    /// `market.rfq.min-quote-size` from the command line beside the YAML `rfq` block; left out, the venue has
    /// none (0).
    @Test
    @DisplayName("rfq min quote size binds per instrument per group and for the venue")
    void rfqMinQuoteSizeBindsPerInstrumentPerGroupAndForTheVenue() {
        try (ConfigurableApplicationContext ctx = boot("--market.rfq.min-quote-size=150")) {
            assertThat(ctx.getBean(InstrumentsProperties.class).instruments())
                    .extracting(i -> i.rfq() == null ? null : i.rfq().minQuoteSize())
                    .containsExactly(null, null, 300L);
            assertThat(ctx.getBean(InstrumentGroupsProperties.class).groups())
                    .extracting(InstrumentGroupsProperties.GroupConfig::rfqMinQuoteSize)
                    .containsExactly(200L);
            assertThat(ctx.getBean(RfqProperties.class).minQuoteSize()).isEqualTo(150L);
        }
        try (ConfigurableApplicationContext ctx = boot("--market.matching.thread-count=7")) {
            assertThat(ctx.getBean(RfqProperties.class).minQuoteSize()).isZero();
        }
    }

    /// T-0361: `market.instruments[*].rfq.quote-life` binds in the nested RFQ record,
    /// `market.instrument-groups.groups[*].rfq-quote-life` on the group, and the venue's `market.rfq.quote-life`
    /// from the command line beside the YAML `rfq` block; left out, the venue's is PAST_CLOSE. The window
    /// minimum is read by `@Value`, as the maximum is.
    @Test
    @DisplayName("rfq quote life binds per instrument per group and for the venue")
    void rfqQuoteLifeBindsPerInstrumentPerGroupAndForTheVenue() {
        try (ConfigurableApplicationContext ctx = boot("--market.rfq.quote-life=END_AT_CLOSE")) {
            assertThat(ctx.getBean(InstrumentsProperties.class).instruments())
                    .extracting(i -> i.rfq() == null ? null : i.rfq().quoteLife())
                    .containsExactly(null, null, RfqQuoteLife.END_AT_CLOSE);
            assertThat(ctx.getBean(InstrumentGroupsProperties.class).groups())
                    .extracting(InstrumentGroupsProperties.GroupConfig::rfqQuoteLife)
                    .containsExactly(RfqQuoteLife.PAST_CLOSE);
            assertThat(ctx.getBean(RfqProperties.class).quoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        }
        try (ConfigurableApplicationContext ctx = boot("--market.matching.thread-count=7")) {
            assertThat(ctx.getBean(RfqProperties.class).quoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        }
    }

    /// T-0256: the venue's schedule mode binds from the command line and an instrument's from YAML;
    /// the instrument's overrides the venue's, and an instrument that sets none takes the venue's.
    @Test
    @DisplayName("schedule mode binds for the venue and per instrument")
    void scheduleModeBindsForTheVenueAndPerInstrument() {
        try (ConfigurableApplicationContext ctx = boot("--market.trading-schedule.mode=CONTINUOUS")) {
            TradingScheduleProperties schedule = ctx.getBean(TradingScheduleProperties.class);
            InstrumentsProperties instruments = ctx.getBean(InstrumentsProperties.class);

            assertThat(schedule.mode()).isEqualTo("CONTINUOUS");
            assertThat(instruments.instruments()).extracting(InstrumentsProperties.InstrumentConfig::scheduleMode)
                    .containsExactly("DAILY", null, null);
            assertThat(ScheduleMode.continuousInstruments(schedule, instruments)).containsExactlyInAnyOrder(2, 3);
        }
    }

    /// T-0253: `market.instruments[*].eod.settlement-mode` binds beside the lag, and an instrument
    /// that sets none takes the venue's mode.
    @Test
    @DisplayName("instrument settlement mode binds from yaml")
    void instrumentSettlementModeBindsFromYaml() {
        try (ConfigurableApplicationContext ctx = boot("--market.matching.thread-count=7")) {
            InstrumentsProperties instruments = ctx.getBean(InstrumentsProperties.class);

            assertThat(instruments.instruments()).extracting(i -> i.eod() == null ? null : i.eod().settlementMode())
                    .containsExactly(null, "CONTINUOUS", null);
            assertThat(SettlementModes.continuousInstruments(null, instruments)).containsExactly(2);
            assertThat(SettlementModes.continuousInstruments("continuous", instruments))
                    .as("the venue's mode for the others").containsExactlyInAnyOrder(1, 2, 3);
        }
    }

    /// T-0240: `market.trading-calendar.*` binds from YAML (lists and a list of nested records),
    /// with a command-line list on the same root (which replaces the YAML list whole).
    @Test
    @DisplayName("trading calendar root binds its lists and special sessions")
    void tradingCalendarRootBindsItsListsAndSpecialSessions() {
        try (ConfigurableApplicationContext ctx = boot(
                "--market.trading-calendar.closed-dates=2026-01-13,2026-12-25")) {
            TradingCalendarProperties calendar = ctx.getBean(TradingCalendarProperties.class);

            assertThat(calendar.tradingDays()).containsExactly("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY");
            assertThat(calendar.closedDates()).containsExactly("2026-01-13", "2026-12-25");
            assertThat(calendar.specialSessions()).containsExactly(
                    new TradingCalendarProperties.SpecialSession("2026-01-14", null, "13:00"),
                    new TradingCalendarProperties.SpecialSession("2026-01-15", "11:00", null));
            assertThat(TradingCalendarConfiguration.fromProperties(calendar).specialSessionDates()).hasSize(2);
        }
    }

    /// T-0236: `market.pre-trade.max-gtd-days` binds, and is absent (no limit) by default.
    @Test
    @DisplayName("pre trade root binds max gtd days and leaves it unset by default")
    void preTradeRootBindsMaxGtdDaysAndLeavesItUnsetByDefault() {
        try (ConfigurableApplicationContext ctx = boot()) {
            assertThat(ctx.getBean(PreTradeProperties.class).maxGtdDays()).isNull();
        }
        try (ConfigurableApplicationContext ctx = boot("--market.pre-trade.max-gtd-days=30")) {
            assertThat(ctx.getBean(PreTradeProperties.class).maxGtdDays()).isEqualTo(30);
        }
    }

    @Test
    @DisplayName("matching root binds non null under mixed cli and yaml")
    void matchingRootBindsNonNullUnderMixedCliAndYaml() {
        try (ConfigurableApplicationContext ctx = boot(
                "--market.matching.thread-count=7")) {
            MatchingProperties matching = ctx.getBean(MatchingProperties.class);

            // CLI wins for the overridden key.
            assertThat(matching.threadCount()).isEqualTo(7);
            // YAML keys on the same root still bind (the historic failure
            // mode was the whole record silently binding to null/defaults).
            assertThat(matching.orderStatePoolSize()).isEqualTo(2048);
            // Multi-constructor nested record (Auction) bound from YAML.
            assertThat(matching.auction()).isNotNull();
            assertThat(matching.auction().resolvedEntryPolicy())
                    .isEqualTo(EntryPolicy.STAGED);
            assertThat(matching.auction().newOrderFreezeMillis()).isEqualTo(250L);
            assertThat(matching.auction().pendingQueueCapacity()).isEqualTo(512);
            // Unset keys take the in-record defaults.
            assertThat(matching.maxPriceLevelsPerInstrument()).isEqualTo(500);
            assertThat(matching.stopMaxLevels()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("session roots bind non null under mixed cli and yaml")
    void sessionRootsBindNonNullUnderMixedCliAndYaml() {
        try (ConfigurableApplicationContext ctx = boot(
                "--market.sessions.max-auth-failures=9",
                "--market.session.mass-cancel.total-affected-semantics=CONFIRMED",
                "--market.session.mass-cancel.unknown-instrument=ACCEPT")) {
            SessionsProperties sessions = ctx.getBean(SessionsProperties.class);
            // YAML value survives alongside the CLI override.
            assertThat(sessions.acceptorCompId()).isEqualTo("BINDTEST");
            assertThat(sessions.minHeartbeatInterval()).isEqualTo(15);
            assertThat(sessions.maxAuthFailures()).isEqualTo(9);

            SessionStoreProperties sessionStore = ctx.getBean(SessionStoreProperties.class);
            assertThat(sessionStore.storeType())
                    .isEqualTo(SessionStoreProperties.StoreType.MEMORY);
            // Multi-constructor nested record (ExecInst) bound from YAML.
            assertThat(sessionStore.execInst()).isNotNull();
            assertThat(sessionStore.execInst().cancelReplacePolicy())
                    .isEqualTo(ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
            // Multi-constructor nested record (MassCancel) created purely
            // from a CLI arg — the other historic failure mode.
            assertThat(sessionStore.massCancel()).isNotNull();
            assertThat(sessionStore.massCancel().totalAffectedSemantics())
                    .isEqualTo(MassCancelTotalAffectedSemantics.CONFIRMED);
            assertThat(sessionStore.massCancel().unknownInstrument()).isEqualTo(MassCancelUnknownInstrument.ACCEPT);
        }
        assertThatThrownBy(() -> boot("--market.session.mass-cancel.unknown-instrument=IGNORE").close())
                .as("T-0487: any other value stops start-up").hasStackTraceContaining("unknown-instrument");
    }

    @Test
    @DisplayName("artio market data library streams default to artio and bind from cli")
    void artioMarketDataLibraryStreamsDefaultToArtioAndBindFromCli() {
        try (ConfigurableApplicationContext ctx = boot()) {
            ArtioProperties.MarketData md = ctx.getBean(ArtioProperties.class).marketData();
            assertThat(md.inboundLibraryStream()).isEqualTo(1);
            assertThat(md.outboundLibraryStream()).isEqualTo(2);
        }
        // T-0199: the Topology C primary moves its MD engine off the defaults.
        try (ConfigurableApplicationContext ctx = boot(
                "--market.artio.market-data.inbound-library-stream=17",
                "--market.artio.market-data.outbound-library-stream=18")) {
            ArtioProperties.MarketData md = ctx.getBean(ArtioProperties.class).marketData();
            assertThat(md.inboundLibraryStream()).isEqualTo(17);
            assertThat(md.outboundLibraryStream()).isEqualTo(18);
            assertThat(md.enabled()).isTrue();
        }
    }

    /// Locks in the `feedback_record_constructor_binding.md` invariant:
    /// every properties record (root or nested, recursively) that declares
    /// more than one constructor must mark its canonical constructor
    /// `@ConstructorBinding`, otherwise Spring's binder silently produces
    /// null under mixed CLI+YAML sources.
    @Test
    @DisplayName("every multi constructor properties record carries constructor binding")
    void everyMultiConstructorPropertiesRecordCarriesConstructorBinding() {
        List<Class<?>> roots = List.of(
                TopologyProperties.class, ConfigSourceProperties.class,
                MatchingProperties.class, OrderEntryProperties.class,
                MarketDataProperties.class, PreTradeProperties.class,
                TransportProperties.class, CodecProperties.class,
                MetricsProperties.class, PersistenceProperties.class,
                SessionsProperties.class, SessionStoreProperties.class,
                RfqProperties.class, LeaseProperties.class,
                SequencerProperties.class, AdminProperties.class,
                RateLimitProperties.class, RiskProperties.class,
                DropCopyProperties.class, EodProperties.class,
                InstrumentsProperties.class, FirmsProperties.class,
                TradingScheduleProperties.class, TradingCalendarProperties.class,
                QuiescenceProperties.class,
                InstrumentGroupsProperties.class, FeaturesProperties.class,
                OeFixProperties.class);

        List<String> violations = new ArrayList<>();
        Deque<Class<?>> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            Class<?> cls = queue.poll();
            for (final Class<?> nested : cls.getDeclaredClasses()) {
                if (nested.isRecord()) {
                    queue.add(nested);
                }
            }
            if (!cls.isRecord()) {
                continue;
            }
            Constructor<?>[] ctors = cls.getDeclaredConstructors();
            if (ctors.length <= 1) {
                continue;
            }
            boolean annotated = false;
            for (final Constructor<?> c : ctors) {
                if (c.isAnnotationPresent(ConstructorBinding.class)) {
                    annotated = true;
                    break;
                }
            }
            if (!annotated) {
                violations.add(cls.getName());
            }
        }
        assertThat(violations)
                .as("records with >1 constructor missing @ConstructorBinding"
                        + " (silent-null binding hazard)")
                .isEmpty();
    }
}
