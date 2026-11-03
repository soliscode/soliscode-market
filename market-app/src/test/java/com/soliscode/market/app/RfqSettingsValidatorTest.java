package com.soliscode.market.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.RfqWindowType;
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
    private RfqProperties.@Nullable QuoteWindow window;
    private RfqProperties.@Nullable QuoteType quoteType;
    private RfqProperties.@Nullable QuoteSelection selection;
    private RfqProperties.@Nullable Anonymization anonymization;
    private RfqProperties.ExecutionMode mode = RfqProperties.ExecutionMode.EXPLICIT;
    private boolean doneAway = true;
    private boolean negotiation;
    private int negotiationTimeout;
    private RfqProperties.QuantityMatching quantity = RfqProperties.QuantityMatching.EXACT;
    private RfqProperties.NoDealerList noDealerList = RfqProperties.NoDealerList.EVERYONE;
    private final List<InstrumentsProperties.InstrumentConfig> instruments = new ArrayList<>();
    private final List<InstrumentGroupsProperties.GroupConfig> groups = new ArrayList<>();
    private final List<SessionsProperties.SessionConfig> sessions = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    private void run() {
        RfqProperties rfq = new RfqProperties(enabled, 0, 0, window, quoteType, selection, anonymization, mode, 0,
                doneAway, null, negotiation, negotiationTimeout, quantity, 0, 0, noDealerList);
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        new RfqSettingsValidator(rfq, new InstrumentsProperties(instruments),
                new InstrumentGroupsProperties(null, null, groups),
                new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", sessions, null),
                null, env).validate(errors, warnings);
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
    void eachRetiredOrUnbuiltKey_isRefused_namingIt() {
        for (String key : List.of("market.rfq.fix-port", "market.artio.session.rfq-port",
                "market.rfq.quote-window.min-dealer-count", "market.rfq.id-retention",
                "market.rfq.recovery-timeout-seconds", "market.rfq.dealer-feedback",
                "market.rfq.show-size-to-dealers", "market.rfq.dealers-per-request.min",
                "market.rfq.dealers-per-request.max", "market.rfq.lease.etcd.lease-key",
                "market.rfq.window-timeout-max-seconds")) {
            keys.put(key, "1");
        }
        enabled = false;
        run();

        assertThat(errors).hasSize(11);
        assertThat(errors).anySatisfy(e -> assertThat(e).startsWith("market.rfq.fix-port was retired by ADR 047")
                .contains("market.artio.session.order-entry-port"));
        assertThat(errors).anySatisfy(e -> assertThat(e)
                .startsWith("market.rfq.quote-window.min-dealer-count is not a setting")
                .contains("market.rfq.quote-window.min-dealers"));
        assertThat(errors).anySatisfy(e -> assertThat(e)
                .startsWith("market.rfq.dealer-feedback is not built until RQ-14 (T-0314)"));
    }

    @Test
    void aNegotiationTimeout_isRefused_untilTheTimerIsBuilt() {
        negotiationTimeout = 5;
        run();

        assertThat(errors).singleElement().satisfies(e -> assertThat(e)
                .startsWith("market.rfq.negotiation-timeout-seconds=5 is not built until RQ-18 (T-0318)"));
    }

    @Test
    void rejectingUnlistedInstruments_warnsOfEachRfqInstrumentNamingNoList() {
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
    void theDefaults_startWithNoRefusal() {
        rfqInstrument("UST10Y", null, null, null);
        run();

        assertThat(errors).isEmpty();
    }

    // --- FATAL rules ---

    /// T-0342: `quote-type.request-default` is TRADEABLE or INDICATIVE; any other value is refused.
    @Test
    void aRequestDefaultThatIsNotAQuoteType_isRefused_andEitherQuoteTypeStarts() {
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

    /// ADR 048 (T-0306): `restart.open-rfqs` END (the default) starts; REBUILD is refused until #310, and
    /// any other value is refused.
    @Test
    void restartOpenRfqs_endStarts_rebuildAndOthersAreRefused() {
        run();
        keys.put("market.rfq.restart.open-rfqs", "END");
        run();
        assertThat(errors).isEmpty();

        keys.put("market.rfq.restart.open-rfqs", "REBUILD");
        run();
        assertThat(errors).singleElement().asString()
                .startsWith("market.rfq.restart.open-rfqs=REBUILD is not built").contains("#310");

        errors.clear();
        keys.put("market.rfq.restart.open-rfqs", "KEEP");
        run();
        assertThat(errors).singleElement().asString()
                .startsWith("market.rfq.restart.open-rfqs=KEEP is not a choice");
    }

    /// T-0342: an indicative default for quotes with a tradeable default for requests refuses every
    /// quote without QuoteType on a request that names none: warned.
    @Test
    void anIndicativeQuoteDefault_withATradeableRequestDefault_warns() {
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
    void autoBest_withAnIndicativeDefault_isRefused() {
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        quoteType = new RfqProperties.QuoteType(RfqProperties.QuoteType.QuoteTypeDefault.INDICATIVE);
        run();

        assertThat(errors).singleElement().satisfies(e -> assertThat(e)
                .startsWith("execution-mode=AUTO_BEST requires at least one tradeable quote"));
    }

    @Test
    void autoBest_withNegotiation_isRefused() {
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        negotiation = true;
        run();

        assertThat(errors).singleElement().satisfies(e -> assertThat(e)
                .startsWith("market.rfq.allow-negotiation=true is incompatible with execution-mode=AUTO_BEST"));
    }

    @Test
    void autoBest_withARequesterCloseWindow_isRefused_namingWhereItIsSet() {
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
    void explicit_withARequesterCloseWindow_starts() {
        rfqInstrument("UST10Y", null, RfqWindowType.REQUESTER_CLOSE, null);
        run();

        assertThat(errors).isEmpty();
    }

    @Test
    void weighted_withoutItsWeights_isRefused() {
        selection = new RfqProperties.QuoteSelection(RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED);
        keys.put("market.rfq.quote-selection.weighted.price-weight", "0.7");
        run();

        assertThat(errors).singleElement().isEqualTo("market.rfq.quote-selection.weighted.price-weight and "
                + "size-weight are required when strategy=WEIGHTED");
    }

    @Test
    void weighted_withAWeightOutsideZeroToOne_isRefused_andWithBoth_starts() {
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

    @Test
    void theFatalRules_applyOnlyWhenRfqIsEnabled() {
        enabled = false;
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        negotiation = true;
        run();

        assertThat(errors).isEmpty();
    }

    // --- WARN rules ---

    @Test
    void noDoneAwayNotices_onAMultiDealerInstrument_warns_naming_it() {
        doneAway = false;
        rfqInstrument("UST10Y", List.of("D1", "D2"), null, null);
        rfqInstrument("UST2Y", List.of("D1"), null, null);
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("done-away-notification=false for multi-dealer RFQ instrument UST10Y (id 1)"));
    }

    @Test
    void noDoneAwayNotices_withPostTradeOrFullDisclosure_warnsOfThatToo() {
        doneAway = false;
        anonymization = new RfqProperties.Anonymization(
                RfqProperties.Anonymization.AnonymizationStrategy.POST_TRADE);
        rfqInstrument("UST10Y", List.of("D1", "D2"), null, null);
        run();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("anonymization.strategy=POST_TRADE with done-away-notification=false for instrument "
                        + "UST10Y"));

        warnings.clear();
        anonymization = new RfqProperties.Anonymization(
                RfqProperties.Anonymization.AnonymizationStrategy.FULL_DISCLOSURE);
        run();
        assertThat(warnings).anySatisfy(w -> assertThat(w)
                .startsWith("anonymization.strategy=FULL_DISCLOSURE with done-away-notification=false"));
    }

    @Test
    void autoBest_withDealerQuantity_warns() {
        mode = RfqProperties.ExecutionMode.AUTO_BEST;
        quantity = RfqProperties.QuantityMatching.DEALER_QUANTITY;
        rfqInstrument("UST10Y", List.of("D1"), null, null);
        run();

        assertThat(errors).isEmpty();
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("execution-mode=AUTO_BEST with quantity-matching=DEALER_QUANTITY for instrument UST10Y"));
    }

    @Test
    void aMinDealerThreshold_aboveTheEligibleDealers_warns_countingTheGroupsList() {
        groups.add(new InstrumentGroupsProperties.GroupConfig("G1", "G1", null, null, Set.of("D1", "D2"),
                null, null, null, null, null));
        window = new RfqProperties.QuoteWindow(RfqProperties.QuoteWindow.WindowType.MIN_DEALER, 0, 3);
        rfqInstrument("UST10Y", null, null, "G1");
        run();

        assertThat(warnings).singleElement().satisfies(w -> assertThat(w)
                .startsWith("quote-window.min-dealers=3 for instrument UST10Y (id 1) with 2 eligible dealers"));
    }

    @Test
    void aMinDealerThresholdOfOne_withSeveralDealers_warns_countingEveryDealerWhenNoListIsGiven() {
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
    void anInstrumentThatDoesNotTradeByRfq_isNotWarnedOf() {
        doneAway = false;
        instruments.add(new InstrumentsProperties.InstrumentConfig(1, "AAPL", 1, null, null, null, null, null,
                null, null, 0, "ORDER", new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(
                        List.of("D1", "D2")), null, null, null, null, null, null, null, null, null));
        run();

        assertThat(warnings).isEmpty();
    }
}
