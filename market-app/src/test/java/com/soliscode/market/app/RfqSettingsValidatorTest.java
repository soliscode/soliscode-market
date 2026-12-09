/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.app.config.SessionsProperties;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0304 (Feature 011, RQ-4): start-up refuses RFQ keys that are retired or not built, and
/// Feature 011's contradictory settings; it warns, per RFQ instrument, of the settings Feature 011
/// warns of, and starts.
@Tag("unit")
class RfqSettingsValidatorTest {

    private final Map<String, Object> keys = new HashMap<>();
    private boolean enabled = true;
    private int maxDealers;
    private RfqProperties.@Nullable QuoteWindow window;
    private RfqProperties.@Nullable QuoteType quoteType;
    private RfqProperties.@Nullable QuoteSelection selection;
    private RfqProperties.@Nullable Anonymization anonymization;
    private RfqProperties.ExecutionMode mode = RfqProperties.ExecutionMode.EXPLICIT;
    private RfqDealerFeedback feedback = RfqDealerFeedback.TRADED_AWAY;
    private boolean negotiation;
    private int negotiationTimeout;
    private RfqProperties.QuantityMatching quantity = RfqProperties.QuantityMatching.EXACT;
    private RfqProperties.NoDealerList noDealerList = RfqProperties.NoDealerList.EVERYONE;
    private @Nullable Boolean showSize;
    private long minQuoteSize;
    private final List<InstrumentsProperties.InstrumentConfig> instruments = new ArrayList<>();
    private final List<InstrumentGroupsProperties.GroupConfig> groups = new ArrayList<>();
    private final List<SessionsProperties.SessionConfig> sessions = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private @Nullable FirmsProperties firms;

    private void run() {
        RfqProperties rfq = new RfqProperties(enabled, 0, maxDealers, window, quoteType, selection, anonymization,
                mode, 0, feedback, null, negotiation, negotiationTimeout, quantity, 0, 0, noDealerList, showSize,
                minQuoteSize);
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        new RfqSettingsValidator(rfq, new InstrumentsProperties(instruments),
                new InstrumentGroupsProperties(null, null, groups),
                new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", sessions, null),
                firms, env).validate(errors, warnings);
    }

    private void rfqInstrument(final String symbol, final @Nullable List<String> dealers,
                               final @Nullable RfqWindowType windowType, final @Nullable String group) {
        instruments.add(new InstrumentsProperties.InstrumentConfig(instruments.size() + 1, symbol, 1, null, null,
                null, null, null, null, null, 0, "RFQ",
                new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(dealers, null, null, windowType),
                group, null, null, null, null, null, null, null, null));
    }

    private void dealerSession(final String compId) {
        sessions.add(new SessionsProperties.SessionConfig(null, compId, 30, true, null, null, null, null,
                RfqRole.DEALER));
    }

    // --- keys that are retired or not built ---

    @Test
    @DisplayName("each retired or unbuilt key is refused naming it")
    void eachRetiredOrUnbuiltKeyIsRefusedNamingIt() {
        for (final String key : List.of("market.rfq.fix-port", "market.artio.session.rfq-port",
                "market.rfq.quote-window.min-dealer-count", "market.rfq.id-retention",
                "market.rfq.recovery-timeout-seconds", "market.rfq.done-away-notification",
                "market.rfq.lease.etcd.lease-key",
                "market.rfq.window-timeout-max-seconds", "market.rfq.cluster.journal-path")) {
            keys.put(key, "1");
        }
        enabled = false;
        run();

        assertThat(errors).hasSize(9);
        assertThat(errors).as("T-0617 (ADR 067, section 7)").anySatisfy(e -> assertThat(e)
                .startsWith("market.rfq.cluster.journal-path was replaced by market.rfq.cluster.gateway-dir"));
        assertThat(errors).anySatisfy(e -> assertThat(e).startsWith("market.rfq.fix-port was retired by ADR 047")
                .contains("market.artio.session.order-entry-port"));
        assertThat(errors).anySatisfy(e -> assertThat(e)
                .startsWith("market.rfq.quote-window.min-dealer-count is not a setting")
                .contains("market.rfq.quote-window.min-dealers"));
        assertThat(errors).anySatisfy(e -> assertThat(e)
                .startsWith("market.rfq.done-away-notification was replaced by market.rfq.dealer-feedback (T-0314)")
                .contains("true is TRADED_AWAY", "false is NONE"));
    }

    @Test
    @DisplayName("a negotiation timeout is taken and a negative one refused")
    void aNegotiationTimeoutIsTakenAndANegativeOneRefused() {
        negotiation = true;
        negotiationTimeout = 5;
        run();
        assertThat(errors).isEmpty();
        assertThat(warnings).noneSatisfy(w -> assertThat(w).contains("negotiation-timeout-seconds"));

        negotiationTimeout = -1;
        run();
        assertThat(errors).singleElement().satisfies(e -> assertThat(e)
                .isEqualTo("market.rfq.negotiation-timeout-seconds=-1 must be 0 or more"));
    }

    @Test
    @DisplayName("the risk answer timeout is a duration of more than zero")
    void theRiskAnswerTimeoutIsADurationOfMoreThanZero() {
        keys.put(RfqSettingsValidator.RISK_ANSWER_TIMEOUT, "500ms");
        run();
        assertThat(errors).isEmpty();

        keys.put(RfqSettingsValidator.RISK_ANSWER_TIMEOUT, "0s");
        run();
        assertThat(errors).singleElement()
                .isEqualTo("market.rfq.risk.answer-timeout=0s must be more than 0");

        errors.clear();
        keys.put(RfqSettingsValidator.RISK_ANSWER_TIMEOUT, "soon");
        run();
        assertThat(errors).singleElement()
                .isEqualTo("market.rfq.risk.answer-timeout=soon is not a duration");
    }

    @Test
    @DisplayName("negotiation with neither a reply window nor a selection timeout warns")
    void negotiationWithNeitherAReplyWindowNorASelectionTimeoutWarns() {
        negotiation = true;
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("market.rfq.allow-negotiation=true with negotiation-timeout-seconds=0 and "
                        + "selection-timeout-seconds=0"));
    }

    @Test
    @DisplayName("rejecting unlisted instruments warns of each rfq instrument naming no list")
    void rejectingUnlistedInstrumentsWarnsOfEachRfqInstrumentNamingNoList() {
        noDealerList = RfqProperties.NoDealerList.REJECT;
        rfqInstrument("UNLISTED", null, null, null);
        rfqInstrument("LISTED", List.of("D1"), null, null);
        dealerSession("D1");
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("no-dealer-list=REJECT and RFQ instrument UNLISTED (id 1) names no dealer list"));
        assertThat(warnings).noneMatch(w -> w.contains("LISTED (id 2)") && w.contains("no-dealer-list"));
    }

    @Test
    @DisplayName("the defaults start with no refusal")
    void theDefaultsStartWithNoRefusal() {
        rfqInstrument("UST10Y", null, null, null);
        run();

        assertThat(errors).isEmpty();
    }

    // --- FATAL rules ---

    /// T-0342: `quote-type.request-default` is TRADEABLE or INDICATIVE; any other value is refused.
    @Test
    @DisplayName("a request default that is not a quote type is refused and either quote type starts")
    void aRequestDefaultThatIsNotAQuoteTypeIsRefusedAndEitherQuoteTypeStarts() {
        keys.put("market.rfq.quote-type.request-default", "FIRM");
        run();
        assertThat(errors).singleElement().asString()
                .startsWith("market.rfq.quote-type.request-default=FIRM is not a QuoteType");

        errors.clear();
        keys.put("market.rfq.quote-type.request-default", "INDICATIVE");
        run();
        keys.put("market.rfq.quote-type.request-default", "TRADEABLE");
        run();
        assertThat(errors).isEmpty();
    }

    /// ADR 048 (T-0306), ADR 065 (T-0310): `restart.open-rfqs` END (the default) starts; REBUILD starts with
    /// persistence and is refused without it (Topology A); any other value is refused.
    @Test
    @DisplayName("restart open rfqs end starts rebuild needs persistence and others are refused")
    void restartOpenRfqsEndStartsRebuildNeedsPersistenceAndOthersAreRefused() {
        run();
        keys.put("market.rfq.restart.open-rfqs", "END");
        run();
        assertThat(errors).isEmpty();

        keys.put("market.rfq.restart.open-rfqs", "REBUILD");
        run();
        assertThat(errors).singleElement().asString()
                .startsWith("market.rfq.restart.open-rfqs=REBUILD needs persistence");

        errors.clear();
        keys.put("market.persistence.enabled", "true");
        run();
        assertThat(errors).isEmpty();

        errors.clear();
        keys.put("market.rfq.restart.open-rfqs", "KEEP");
        run();
        assertThat(errors).singleElement().asString()
                .startsWith("market.rfq.restart.open-rfqs=KEEP is not a choice");
    }

    /// T-0614 (ADR 066, section 5): REBUILD keeps a restarted gateway's quotes, so it is refused with several
    /// gateways.
    @Test
    @DisplayName("rebuild is refused with several gateways")
    void rebuildIsRefusedWithSeveralGateways() {
        keys.put("market.persistence.enabled", "true");
        keys.put("market.rfq.restart.open-rfqs", "REBUILD");
        keys.put("market.session.gateways", "2");
        run();
        assertThat(errors).singleElement().asString()
                .startsWith("market.rfq.restart.open-rfqs=REBUILD keeps a restarted gateway's dealers' quotes: with 2 "
                        + "gateways");
    }

    /// T-0614 (ADR 066, section 3): on RFQ's cluster a best-execution record is one output record.
    @Test
    @DisplayName("on rfq's cluster a best-execution record must fit one output record")
    void onRfqsClusterABestExecutionRecordMustFitOneOutputRecord() {
        maxDealers = 300;
        keys.put("market.rfq.best-execution.max-quotes", "300");
        run();
        assertThat(errors).as("in memory, the journal's caps only").isEmpty();

        keys.put("market.rfq.cluster.mode", "REMOTE");
        run();
        assertThat(errors).singleElement().asString()
                .startsWith("market.rfq.max-dealers=300 with market.rfq.best-execution.max-quotes=300 makes a "
                        + "best-execution record of");

        errors.clear();
        maxDealers = 64;
        keys.put("market.rfq.best-execution.max-quotes", "64");
        run();
        assertThat(errors).isEmpty();

        // Unset, the record lists as many quotes as dealers.
        keys.remove("market.rfq.best-execution.max-quotes");
        maxDealers = 1024;
        run();
        assertThat(errors).anyMatch(e -> e.startsWith("market.rfq.max-dealers=1024 with "
                + "market.rfq.best-execution.max-quotes=1024 makes a best-execution record of"));
    }

    /// T-0342: an indicative default for quotes with a tradeable default for requests refuses every
    /// quote without QuoteType on a request that names none: warned.
    @Test
    @DisplayName("an indicative quote default with a tradeable request default warns")
    void anIndicativeQuoteDefaultWithATradeableRequestDefaultWarns() {
        quoteType = new RfqProperties.QuoteType(RfqProperties.QuoteType.QuoteTypeDefault.INDICATIVE);
        run();
        assertThat(errors).isEmpty();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("quote-type.default-value=INDICATIVE with quote-type.request-default=TRADEABLE"));

        warnings.clear();
        keys.put("market.rfq.quote-type.request-default", "INDICATIVE");
        run();
        assertThat(warnings).noneSatisfy(w -> assertThat(w).contains("quote-type.request-default"));
    }

    @Test
    @DisplayName("auto best with an indicative default is refused")
    void autoBestWithAnIndicativeDefaultIsRefused() {
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        quoteType = new RfqProperties.QuoteType(RfqProperties.QuoteType.QuoteTypeDefault.INDICATIVE);
        run();

        assertThat(errors).singleElement().satisfies(e -> assertThat(e)
                .startsWith("execution-mode=AUTO_BEST requires at least one tradeable quote"));
    }

    @Test
    @DisplayName("auto best with negotiation is refused")
    void autoBestWithNegotiationIsRefused() {
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        negotiation = true;
        run();

        assertThat(errors).singleElement().satisfies(e -> assertThat(e)
                .startsWith("market.rfq.allow-negotiation=true is incompatible with execution-mode=AUTO_BEST"));
    }

    @Test
    @DisplayName("auto best with a requester close window is refused naming where it is set")
    void autoBestWithARequesterCloseWindowIsRefusedNamingWhereItIsSet() {
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        window = new RfqProperties.QuoteWindow(RfqProperties.QuoteWindow.WindowType.REQUESTER_CLOSE, 0, 0);
        rfqInstrument("UST10Y", null, RfqWindowType.REQUESTER_CLOSE, null);
        rfqInstrument("UST2Y", null, RfqWindowType.TIMER, null);
        run();

        assertThat(errors).singleElement().satisfies(e -> assertThat(e)
                .startsWith("execution-mode=AUTO_BEST is incompatible with quote-window-type=REQUESTER_CLOSE (W-3)")
                .contains("market.rfq.quote-window.default-type")
                .contains("market.instruments[UST10Y].rfq.quote-window-type")
                .doesNotContain("UST2Y"));
    }

    @Test
    @DisplayName("explicit with a requester close window starts")
    void explicitWithARequesterCloseWindowStarts() {
        rfqInstrument("UST10Y", null, RfqWindowType.REQUESTER_CLOSE, null);
        run();

        assertThat(errors).isEmpty();
    }

    @Test
    @DisplayName("weighted without its weights is refused")
    void weightedWithoutItsWeightsIsRefused() {
        selection = new RfqProperties.QuoteSelection(RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED);
        keys.put("market.rfq.quote-selection.weighted.price-weight", "0.7");
        run();

        assertThat(errors).singleElement().isEqualTo("market.rfq.quote-selection.weighted.price-weight and "
                + "size-weight are required when strategy=WEIGHTED");
    }

    @Test
    @DisplayName("weighted with a weight outside zero to one is refused and with both starts")
    void weightedWithAWeightOutsideZeroToOneIsRefusedAndWithBothStarts() {
        selection = new RfqProperties.QuoteSelection(RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED);
        keys.put("market.rfq.quote-selection.weighted.price-weight", "0.7");
        keys.put("market.rfq.quote-selection.weighted.size-weight", "1.5");
        run();
        assertThat(errors).singleElement().satisfies(e -> assertThat(e).contains("between 0.0 and 1.0"));

        errors.clear();
        keys.put("market.rfq.quote-selection.weighted.size-weight", "0.3");
        run();
        assertThat(errors).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"-0.1, 0.5, true", "1.1, 0.5, true", "0.5, -0.1, true", "0.5, 1.1, true", "x, 0.5, true",
        "0, 1, false", "1, 0, false"})
    @DisplayName("each weighted weight is refused below zero, above one or unreadable, and both ends start")
    void eachWeightedWeightIsBounded(final String price, final String size, final boolean refused) {
        selection = new RfqProperties.QuoteSelection(RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED);
        keys.put("market.rfq.quote-selection.weighted.price-weight", price);
        keys.put("market.rfq.quote-selection.weighted.size-weight", size);
        run();
        if (refused) {
            assertThat(errors).singleElement().asString().contains("must each be between 0.0 and 1.0");
        } else {
            assertThat(errors).isEmpty();
        }
    }

    @Test
    @DisplayName("weighted with only the size weight is refused")
    void weightedWithOnlyTheSizeWeightIsRefused() {
        selection = new RfqProperties.QuoteSelection(RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED);
        keys.put("market.rfq.quote-selection.weighted.size-weight", "0.3");
        keys.put("market.rfq.quote-selection.weighted.price-weight", " ");
        run();
        assertThat(errors).singleElement().asString().contains("are required when strategy=WEIGHTED");
    }

    @Test
    @DisplayName("the fatal rules apply only when rfq is enabled")
    void theFatalRulesApplyOnlyWhenRfqIsEnabled() {
        enabled = false;
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        negotiation = true;
        run();

        assertThat(errors).isEmpty();
    }

    // --- WARN rules ---

    @Test
    @DisplayName("dealer feedback none on a multi dealer instrument warns naming it")
    void dealerFeedbackNoneOnAMultiDealerInstrumentWarnsNamingIt() {
        feedback = RfqDealerFeedback.NONE;
        rfqInstrument("UST10Y", List.of("D1", "D2"), null, null);
        rfqInstrument("UST2Y", List.of("D1"), null, null);
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("dealer-feedback=NONE for multi-dealer RFQ instrument UST10Y (id 1)"));
    }

    @Test
    @DisplayName("dealer feedback none with post trade or full disclosure warns of that too")
    void dealerFeedbackNoneWithPostTradeOrFullDisclosureWarnsOfThatToo() {
        feedback = RfqDealerFeedback.NONE;
        anonymization = new RfqProperties.Anonymization(RfqDisclosure.POST_TRADE);
        rfqInstrument("UST10Y", List.of("D1", "D2"), null, null);
        run();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("anonymization.strategy=POST_TRADE with dealer-feedback=NONE for instrument "
                        + "UST10Y"));

        warnings.clear();
        anonymization = new RfqProperties.Anonymization(RfqDisclosure.FULL_DISCLOSURE);
        run();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("anonymization.strategy=FULL_DISCLOSURE with dealer-feedback=NONE"));
    }

    @Test
    @DisplayName("auto best with dealer quantity warns")
    void autoBestWithDealerQuantityWarns() {
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        quantity = RfqProperties.QuantityMatching.DEALER_QUANTITY;
        rfqInstrument("UST10Y", List.of("D1"), null, null);
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("execution-mode=AUTO_BEST with quantity-matching=DEALER_QUANTITY for instrument UST10Y"));
    }

    @Test
    @DisplayName("a min dealer threshold above the eligible dealers warns counting the groups list")
    void aMinDealerThresholdAboveTheEligibleDealersWarnsCountingTheGroupsList() {
        groups.add(new InstrumentGroupsProperties.GroupConfig("G1", "G1", null, null, Set.of("D1", "D2"),
                null, null, null, null, null));
        window = new RfqProperties.QuoteWindow(RfqProperties.QuoteWindow.WindowType.MIN_DEALER, 0, 3);
        rfqInstrument("UST10Y", null, null, "G1");
        run();

        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("quote-window.min-dealers=3 for instrument UST10Y (id 1) with 2 eligible dealers"));
    }

    @Test
    @DisplayName("a min dealer threshold of one with several dealers warns counting every dealer when no list is given")
    void aMinDealerThresholdOfOneWithSeveralDealersWarnsCountingEveryDealerWhenNoListIsGiven() {
        window = new RfqProperties.QuoteWindow(RfqProperties.QuoteWindow.WindowType.MIN_DEALER, 0, 1);
        dealerSession("D1");
        dealerSession("D2");
        sessions.add(new SessionsProperties.SessionConfig(null, "BUYSIDE", 30, true, null, null, null, null,
                RfqRole.REQUESTER));
        rfqInstrument("UST10Y", null, null, null);
        run();

        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("quote-window.min-dealers=1 for instrument UST10Y (id 1) with 2 eligible dealers"));
    }

    @Test
    @DisplayName("an instrument that does not trade by rfq is not warned of")
    void anInstrumentThatDoesNotTradeByRfqIsNotWarnedOf() {
        feedback = RfqDealerFeedback.NONE;
        instruments.add(new InstrumentsProperties.InstrumentConfig(1, "AAPL", 1, null, null, null, null, null,
                null, null, 0, "ORDER", new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(
                        List.of("D1", "D2")), null, null, null, null, null, null, null, null, null));
        run();

        assertThat(warnings).isEmpty();
    }

    // --- T-0311: dealer selection ---

    private void boundedInstrument(final String symbol, final String tradingMode, final @Nullable Integer min,
                                   final @Nullable Integer max, final @Nullable RfqWindowType windowType,
                                   final @Nullable String group) {
        instruments.add(new InstrumentsProperties.InstrumentConfig(instruments.size() + 1, symbol, 1, null, null,
                null, null, null, null, null, 0, tradingMode,
                new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(null, null, null, windowType, min, max),
                group, null, null, null, null, null, null, null, null));
    }

    private static InstrumentGroupsProperties.GroupConfig boundedGroup(final String id, final @Nullable Integer min,
                                                                      final @Nullable Integer max) {
        return new InstrumentGroupsProperties.GroupConfig(id, id, null, null, null, null, null, null, null, null, null,
                min, max);
    }

    @Test
    @DisplayName("dealers per request set at the venue is no longer refused and starts")
    void dealersPerRequestSetAtTheVenueIsNoLongerRefusedAndStarts() {
        keys.put("market.rfq.dealers-per-request.min", "2");
        keys.put("market.rfq.dealers-per-request.max", "5");
        run();

        assertThat(errors).isEmpty();
    }

    /// T-0309 (Rule BX-4): the best-execution record lists at most 1,024 dealers and quotes, and never
    /// fewer quotes than dealers; unset, the cap follows max-dealers.
    @Test
    @DisplayName("the best execution caps are refused outside their range and unset the quotes follow max dealers")
    void theBestExecutionCapsAreRefusedOutsideTheirRangeAndUnsetTheQuotesFollowMaxDealers() {
        maxDealers = 2_000;
        keys.put("market.rfq.best-execution.max-quotes", "32");
        run();

        assertThat(errors).contains(
                "market.rfq.max-dealers=2000 is above 1024, the most dealers an RFQ's best-execution record lists",
                "market.rfq.best-execution.max-quotes=32 is below market.rfq.max-dealers (2000): every quote "
                        + "standing at once must be listed");

        errors.clear();
        maxDealers = 0;
        keys.put("market.rfq.best-execution.max-quotes", "2048");
        run();
        assertThat(errors).containsExactly("market.rfq.best-execution.max-quotes=2048 is above 1024, the most "
                + "quotes an RFQ's best-execution record lists");

        errors.clear();
        keys.put("market.rfq.best-execution.max-quotes", "64");
        run();
        assertThat(errors).isEmpty();
        assertThat(RfqProperties.bestExecutionMaxQuotes(10, 0)).isEqualTo(64);
        assertThat(RfqProperties.bestExecutionMaxQuotes(200, 0)).isEqualTo(200);
        assertThat(RfqProperties.bestExecutionMaxQuotes(10, 100)).isEqualTo(100);
    }

    @Test
    @DisplayName("a bound below one or a maximum above max dealers is refused at each level")
    void aBoundBelowOneOrAMaximumAboveMaxDealersIsRefusedAtEachLevel() {
        keys.put("market.rfq.dealers-per-request.min", "0");
        keys.put("market.rfq.dealers-per-request.max", "65");
        groups.add(boundedGroup("G", 0, null));
        boundedInstrument("I", "RFQ", null, 100, null, null);
        run();

        assertThat(errors).contains(
                "market.rfq.dealers-per-request.min=0 must be 1 or more",
                "market.rfq.dealers-per-request.max=65 is above market.rfq.max-dealers (64)",
                "market.instrument-groups.groups[G].rfq-dealers-per-request-min=0 must be 1 or more",
                "market.instruments[I].rfq.dealers-per-request-max=100 is above market.rfq.max-dealers (64)");
    }

    /// The bounds as they resolve (instrument, group, venue), on every instrument whatever its
    /// trading mode, so that a later change of mode can't expose a bad pair.
    @Test
    @DisplayName("an instrument whose resolved minimum is above its maximum is refused even in order mode")
    void anInstrumentWhoseResolvedMinimumIsAboveItsMaximumIsRefusedEvenInOrderMode() {
        groups.add(boundedGroup("G", 3, null));
        boundedInstrument("ORD", "ORDER", null, 2, null, "G");
        run();

        assertThat(errors).containsExactly("instrument ORD (id 1): dealers-per-request min 3 is above its max 2");
    }

    @Test
    @DisplayName("a minimum above one under first response is refused")
    void aMinimumAboveOneUnderFirstResponseIsRefused() {
        keys.put("market.rfq.dealers-per-request.min", "2");
        boundedInstrument("W4", "RFQ", null, null, RfqWindowType.FIRST_RESPONSE, null);
        run();

        assertThat(errors).singleElement().asString().startsWith(
                "instrument W4 (id 1): dealers-per-request min 2 with a FIRST_RESPONSE window");
    }

    @Test
    @DisplayName("a relationship naming no firm or the firm itself is refused")
    void aRelationshipNamingNoFirmOrTheFirmItselfIsRefused() {
        firms = new FirmsProperties(List.of(
                new FirmsProperties.Firm("A", 1, false, null, List.of(2, 9)),
                new FirmsProperties.Firm("B", 2, false, null, List.of(2))));
        run();

        assertThat(errors).containsExactlyInAnyOrder(
                "market.firms[A].rfq-dealer-firms names firm 9, which no firm has",
                "market.firms[B].rfq-dealer-firms names the firm itself (2)");
    }

    @Test
    @DisplayName("a minimum no request could reach and a multi firm first response list are warned of")
    void aMinimumNoRequestCouldReachAndAMultiFirmFirstResponseListAreWarnedOf() {
        firms = new FirmsProperties(List.of(
                new FirmsProperties.Firm("A", 1, false, List.of(session("A1"), session("A2")), null),
                new FirmsProperties.Firm("B", 2, false, List.of(session("B1")), null)));
        boundedInstrument("SEF", "RFQ", 3, null, null, null);
        rfqInstrument("W4", List.of("A1", "B1"), RfqWindowType.FIRST_RESPONSE, null);
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("dealers-per-request min 3 for RFQ instrument SEF (id 1) with 2 dealer firms"));
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("FIRST_RESPONSE RFQ instrument W4 (id 2) lists 2 dealer firms"));
    }

    // --- T-0313: disclosure models ---

    private void disclosedInstrument(final String symbol, final String tradingMode,
                                     final @Nullable RfqDisclosure model, final @Nullable Integer anonymousMin,
                                     final @Nullable Integer perRequestMax, final @Nullable List<String> dealers,
                                     final @Nullable RfqWindowType windowType, final @Nullable String group) {
        instruments.add(new InstrumentsProperties.InstrumentConfig(instruments.size() + 1, symbol, 1, null, null,
                null, null, null, null, null, 0, tradingMode,
                new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(dealers, null, null, windowType, null,
                        perRequestMax, model, anonymousMin),
                group, null, null, null, null, null, null, null, null));
    }

    private static InstrumentGroupsProperties.GroupConfig disclosedGroup(final String id,
                                                                        final @Nullable RfqDisclosure model,
                                                                        final @Nullable Integer anonymousMin) {
        return new InstrumentGroupsProperties.GroupConfig(id, id, null, null, null, null, null, null, null, null, null,
                null, null, model, anonymousMin);
    }

    /// T-0314: the NONE warning follows each instrument's resolved level: its own, its group's, then the
    /// venue's.
    @Test
    @DisplayName("the dealer feedback none warning follows each instruments resolved level")
    void theDealerFeedbackNoneWarningFollowsEachInstrumentsResolvedLevel() {
        groups.add(new InstrumentGroupsProperties.GroupConfig("SILENT", "SILENT", null, null, null, null, null, null,
                null, null, null, null, null, null, null, RfqDealerFeedback.NONE));
        feedbackInstrument("VENUE", null, null);
        feedbackInstrument("GROUP", null, "SILENT");
        feedbackInstrument("OWN", RfqDealerFeedback.COVER, "SILENT");
        run();

        assertThat(warnings).filteredOn(w -> w.startsWith("dealer-feedback=NONE")).singleElement()
                .satisfies(w -> assertThat(w).contains("GROUP (id 2)"));

        warnings.clear();
        feedback = RfqDealerFeedback.NONE;
        run();
        assertThat(warnings).filteredOn(w -> w.startsWith("dealer-feedback=NONE"))
                .hasSize(2)
                .noneSatisfy(w -> assertThat(w).contains("OWN (id 3)"));
    }

    /// T-0312: the hidden-size warning under EXACT follows each instrument's resolved setting: its own, its
    /// group's, then the venue's; none under DEALER_QUANTITY. The venue key is taken.
    @Test
    @DisplayName("the hidden size warning under exact follows each instruments resolved setting")
    void theHiddenSizeWarningUnderExactFollowsEachInstrumentsResolvedSetting() {
        keys.put("market.rfq.show-size-to-dealers", "false");
        groups.add(new InstrumentGroupsProperties.GroupConfig("HIDDEN", "HIDDEN", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, Boolean.FALSE));
        sizeInstrument("VENUE", null, null);
        sizeInstrument("GROUP", null, "HIDDEN");
        sizeInstrument("OWN", Boolean.TRUE, "HIDDEN");
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).filteredOn(w -> w.startsWith("show-size-to-dealers=false")).singleElement()
                .satisfies(w -> assertThat(w)
                        .startsWith("show-size-to-dealers=false with quantity-matching=EXACT for instrument GROUP"));

        warnings.clear();
        showSize = Boolean.FALSE;
        run();
        assertThat(warnings).filteredOn(w -> w.startsWith("show-size-to-dealers=false"))
                .hasSize(2)
                .noneSatisfy(w -> assertThat(w).contains("OWN (id 3)"));

        warnings.clear();
        quantity = RfqProperties.QuantityMatching.DEALER_QUANTITY;
        run();
        assertThat(warnings).noneSatisfy(w -> assertThat(w).startsWith("show-size-to-dealers=false"));
    }

    /// T-0358: a negative minimum quote size is refused at the venue, a group and an instrument, each naming
    /// its key, whether or not RFQ is enabled; 0 and above pass, with no warning.
    @Test
    @DisplayName("a negative minimum quote size is refused at every tier")
    void aNegativeMinimumQuoteSizeIsRefusedAtEveryTier() {
        minQuoteSize = -1L;
        groups.add(new InstrumentGroupsProperties.GroupConfig("SMALL", "SMALL", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, -5L));
        groups.add(new InstrumentGroupsProperties.GroupConfig("ZERO", "ZERO", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, 0L));
        minQuoteSizeInstrument("NEG", -10L, "SMALL");
        minQuoteSizeInstrument("POS", 100L, "ZERO");
        minQuoteSizeInstrument("NONE", null, null);
        enabled = false;
        run();

        assertThat(errors).containsExactlyInAnyOrder(
                "market.rfq.min-quote-size=-1 must be 0 or more",
                "market.instrument-groups.groups[SMALL].rfq-min-quote-size=-5 must be 0 or more",
                "market.instruments[NEG].rfq.min-quote-size=-10 must be 0 or more");

        errors.clear();
        enabled = true;
        run();
        assertThat(errors).filteredOn(e -> e.contains("min-quote-size")).hasSize(3);

        errors.clear();
        warnings.clear();
        minQuoteSize = 0L;
        groups.clear();
        instruments.clear();
        minQuoteSizeInstrument("POS", 100L, null);
        run();
        assertThat(errors).isEmpty();
        assertThat(warnings).noneSatisfy(w -> assertThat(w).contains("min-quote-size"));
    }

    /// T-0361 (Rule W-1): the window minimum is 0 or more and no more than the maximum in effect, and a list's
    /// own window is at least it; each refused naming its key.
    @Test
    @DisplayName("a window minimum below 0, above the maximum or above a list's window is refused")
    void aWindowMinimumBelowZeroAboveTheMaximumOrAboveAListsWindowIsRefused() {
        keys.put("market.rfq.quote-window.min-timer-seconds", "-1");
        run();
        assertThat(errors).contains("market.rfq.quote-window.min-timer-seconds=-1 must be 0 or more");

        errors.clear();
        keys.put("market.rfq.quote-window.min-timer-seconds", "200");
        run();
        assertThat(errors).contains("market.rfq.quote-window.min-timer-seconds=200 must be no more than "
                + "market.rfq.quote-window.max-timer-seconds (120)");

        errors.clear();
        keys.put("market.rfq.quote-window.max-timer-seconds", "300");
        keys.put("market.rfq.list.quote-window-seconds", "100");
        run();
        assertThat(errors).filteredOn(e -> e.contains("min-timer-seconds")).containsExactly(
                "market.rfq.list.quote-window-seconds=100 must be at least "
                        + "market.rfq.quote-window.min-timer-seconds (200)");

        errors.clear();
        keys.put("market.rfq.list.quote-window-seconds", "200");
        run();
        assertThat(errors).noneSatisfy(e -> assertThat(e).contains("min-timer-seconds"));
    }

    private void minQuoteSizeInstrument(final String symbol, final @Nullable Long minimum,
                                        final @Nullable String group) {
        instruments.add(new InstrumentsProperties.InstrumentConfig(instruments.size() + 1, symbol, 1, null, null,
                null, null, null, null, null, 0, "RFQ",
                new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(List.of("D1", "D2"), null, null, null,
                        null, null, null, null, null, null, minimum),
                group, null, null, null, null, null, null, null, null));
    }

    private void sizeInstrument(final String symbol, final @Nullable Boolean shown, final @Nullable String group) {
        instruments.add(new InstrumentsProperties.InstrumentConfig(instruments.size() + 1, symbol, 1, null, null,
                null, null, null, null, null, 0, "RFQ",
                new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(List.of("D1", "D2"), null, null, null,
                        null, null, null, null, null, shown),
                group, null, null, null, null, null, null, null, null));
    }

    private void feedbackInstrument(final String symbol, final @Nullable RfqDealerFeedback level,
                                    final @Nullable String group) {
        instruments.add(new InstrumentsProperties.InstrumentConfig(instruments.size() + 1, symbol, 1, null, null,
                null, null, null, null, null, 0, "RFQ",
                new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(List.of("D1", "D2"), null, null, null,
                        null, null, null, null, level),
                group, null, null, null, null, null, null, null, null));
    }

    /// The dealer-feedback warnings follow each instrument's resolved model, not the venue's.
    @Test
    @DisplayName("the dealer feedback warnings follow each instruments resolved model")
    void theDealerFeedbackWarningsFollowEachInstrumentsResolvedModel() {
        feedback = RfqDealerFeedback.NONE;
        anonymization = new RfqProperties.Anonymization(RfqDisclosure.FULL_DISCLOSURE);
        groups.add(disclosedGroup("PT", RfqDisclosure.POST_TRADE, null));
        disclosedInstrument("VENUE", "RFQ", null, null, null, List.of("D1", "D2"), null, null);
        disclosedInstrument("GROUP", "RFQ", null, null, null, List.of("D1", "D2"), null, "PT");
        disclosedInstrument("OWN", "RFQ", RfqDisclosure.ANONYMOUS, null, null, List.of("D1", "D2"), null, "PT");
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("anonymization.strategy=FULL_DISCLOSURE with dealer-feedback=NONE for "
                        + "instrument VENUE (id 1)"));
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("anonymization.strategy=POST_TRADE with dealer-feedback=NONE for "
                        + "instrument GROUP (id 2)"));
        assertThat(warnings).noneSatisfy(w -> assertThat(w).startsWith("anonymization.strategy=")
                .contains("OWN (id 3)"));
        assertThat(warnings).filteredOn(w -> w.startsWith("anonymization.strategy=")).hasSize(2);
    }

    @Test
    @DisplayName("an anonymous minimum below one or above max dealers is refused at each level")
    void anAnonymousMinimumBelowOneOrAboveMaxDealersIsRefusedAtEachLevel() {
        anonymization = new RfqProperties.Anonymization(RfqDisclosure.ANONYMOUS, 0);
        groups.add(disclosedGroup("G", null, 65));
        disclosedInstrument("I", "RFQ", null, 0, null, null, null, null);
        run();

        assertThat(errors).contains(
                "market.rfq.anonymization.min-dealers=0 must be 1 or more",
                "market.instrument-groups.groups[G].rfq-anonymization-min-dealers=65 is above "
                        + "market.rfq.max-dealers (64)",
                "market.instruments[I].rfq.anonymization-min-dealers=0 must be 1 or more");
    }

    @Test
    @DisplayName("an anonymous minimum above one under first response is refused only when anonymous")
    void anAnonymousMinimumAboveOneUnderFirstResponseIsRefusedOnlyWhenAnonymous() {
        anonymization = new RfqProperties.Anonymization(RfqDisclosure.ANONYMOUS, 2);
        groups.add(disclosedGroup("OPEN", RfqDisclosure.FULL_DISCLOSURE, null));
        disclosedInstrument("W4", "ORDER", null, null, null, null, RfqWindowType.FIRST_RESPONSE, null);
        disclosedInstrument("OPEN", "RFQ", null, null, null, null, RfqWindowType.FIRST_RESPONSE, "OPEN");
        run();

        assertThat(errors).singleElement().asString().startsWith(
                "instrument W4 (id 1): anonymization min-dealers 2 for an ANONYMOUS model with a FIRST_RESPONSE "
                        + "window");
    }

    @Test
    @DisplayName("an anonymous minimum no request could reach is warned of only when anonymous")
    void anAnonymousMinimumNoRequestCouldReachIsWarnedOfOnlyWhenAnonymous() {
        firms = new FirmsProperties(List.of(
                new FirmsProperties.Firm("A", 1, false, List.of(session("A1"), session("A2")), null),
                new FirmsProperties.Firm("B", 2, false, List.of(session("B1")), null)));
        disclosedInstrument("ANON", "RFQ", null, 3, null, null, null, null);
        disclosedInstrument("PT", "RFQ", RfqDisclosure.POST_TRADE, 3, null, null, null, null);
        disclosedInstrument("TWO", "RFQ", null, 2, null, null, null, null);
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("anonymization.min-dealers 3 for ANONYMOUS RFQ instrument ANON (id 1) with 2 dealer "
                        + "firms it could reach"));
    }

    @Test
    @DisplayName("an anonymous minimum above the dealers per request max is warned of")
    void anAnonymousMinimumAboveTheDealersPerRequestMaxIsWarnedOf() {
        anonymization = new RfqProperties.Anonymization(RfqDisclosure.ANONYMOUS, 4);
        disclosedInstrument("ABOVE", "RFQ", null, null, 3, null, null, null);
        disclosedInstrument("FULL", "RFQ", RfqDisclosure.FULL_DISCLOSURE, null, 3, null, null, null);
        disclosedInstrument("AT", "RFQ", null, null, 4, null, null, null);
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("anonymization.min-dealers 4 for ANONYMOUS RFQ instrument ABOVE (id 1) is above its "
                        + "dealers-per-request max 3"));
    }

    private static SessionsProperties.SessionConfig session(final String compId) {
        return new SessionsProperties.SessionConfig(null, compId, 30, true, null, null, null, null, RfqRole.BOTH);
    }
}
