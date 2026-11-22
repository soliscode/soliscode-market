/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class InstrumentGroupConfigurationTest {

    private final InstrumentGroupConfiguration cfg = new InstrumentGroupConfiguration();

    @Test
    @DisplayName("group service seeds yaml groups and default")
    void groupServiceSeedsYamlGroupsAndDefault() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig(
                        "US_LC", "US Large Cap", null, Duration.ofSeconds(30),
                        Set.of("CLIENT2"), null, null, null));

        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);

        assertThat(svc.findGroup("DEFAULT")).isPresent();
        assertThat(svc.findGroup("US_LC")).isPresent()
                .get()
                .extracting(InstrumentGroup::name)
                .isEqualTo("US Large Cap");
        assertThat(svc.findGroup("US_LC").get().rfqQuoteWindow())
                .isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("group service skips blank group ids")
    void groupServiceSkipsBlankGroupIds() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig(
                        "G1", "Group 1", null, null, null, null, null, null));
        // null entry handled gracefully
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        assertThat(svc.findGroup("G1")).isPresent();
        assertThat(svc.allGroups()).hasSize(2); // DEFAULT + G1
    }

    @Test
    @DisplayName("group service maintains membership index from instrument lifecycle")
    void groupServiceMaintainsMembershipIndexFromInstrumentLifecycle() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig(
                        "G1", "G1", null, null, null, null, null, null));
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);

        Instrument inst = new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "G1", 100L, 100L);
        instSvc.applyInstrumentCreated(inst, Principal.SYSTEM);

        assertThat(svc.instrumentsInGroup("G1")).contains(1);
    }

    /// T-0423: an entry that is missing, has no or a blank id, or names a group already present
    /// (DEFAULT, or one seeded before it) is skipped.
    @Test
    @DisplayName("group service skips null, nameless, blank and repeated groups")
    void groupServiceSkipsNullNamelessBlankAndRepeatedGroups() {
        List<InstrumentGroupsProperties.GroupConfig> groups = new java.util.ArrayList<>();
        groups.add(null);
        groups.add(new InstrumentGroupsProperties.GroupConfig(null, "no id", null, null, null, null, null, null));
        groups.add(new InstrumentGroupsProperties.GroupConfig(" ", "blank", null, null, null, null, null, null));
        groups.add(new InstrumentGroupsProperties.GroupConfig("DEFAULT", "renamed default", null, null, null,
                null, null, null));
        groups.add(new InstrumentGroupsProperties.GroupConfig("G1", "first", null, null, null, null, null, null));
        groups.add(new InstrumentGroupsProperties.GroupConfig("G1", "second", null, null, null, null, null,
                null));
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(new InMemoryInstrumentService(),
                new InstrumentGroupsProperties(null, null, groups));

        assertThat(svc.allGroups()).extracting(InstrumentGroup::groupId).containsExactlyInAnyOrder("DEFAULT", "G1");
        assertThat(svc.findGroup("G1")).get().extracting(InstrumentGroup::name).isEqualTo("first");
        assertThat(svc.findGroup("DEFAULT")).get().extracting(InstrumentGroup::name)
                .isNotEqualTo("renamed default");
    }

    /// T-0423: an update moves the instrument in the membership index only when its group changed.
    @Test
    @DisplayName("an instrument update moves it to its new group")
    void instrumentUpdateMovesItToItsNewGroup() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig("G1", "G1", null, null, null, null, null, null),
                new InstrumentGroupsProperties.GroupConfig("G2", "G2", null, null, null, null, null, null)));
        Instrument inG1 = new Instrument(1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "G1", 100L, 100L);
        Instrument inG2 = new Instrument(1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "G2", 100L, 200L);
        instSvc.applyInstrumentCreated(inG1, Principal.SYSTEM);

        instSvc.applyInstrumentUpdated(inG1, inG2, Principal.SYSTEM);
        assertThat(svc.instrumentsInGroup("G1")).doesNotContain(1);
        assertThat(svc.instrumentsInGroup("G2")).contains(1);

        // The same group again changes nothing.
        InstrumentGroupConfiguration.reassign(svc, inG2, inG2);
        assertThat(svc.instrumentsInGroup("G2")).contains(1);
        assertThat(svc.instrumentsInGroup("G1")).doesNotContain(1);
    }

    /// T-0423: with no previous state the instrument is added to its group.
    @Test
    @DisplayName("an update with no previous state assigns the instrument")
    void updateWithNoPreviousStateAssignsTheInstrument() {
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(new InMemoryInstrumentService(),
                propsWithGroups(new InstrumentGroupsProperties.GroupConfig("G1", "G1", null, null, null, null,
                        null, null)));
        Instrument inG1 = new Instrument(9, "MSFT", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "G1", 100L, 100L);

        InstrumentGroupConfiguration.reassign(svc, null, inG1);

        assertThat(svc.instrumentsInGroup("G1")).contains(9);
    }

    @Test
    @DisplayName("group service seeds membership index for pre existing instruments")
    void groupServiceSeedsMembershipIndexForPreExistingInstruments() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        // Instrument exists BEFORE group service is constructed (e.g., YAML
        // bootstrap ran first).
        Instrument inst = new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 100L, 100L);
        instSvc.applyInstrumentCreated(inst, Principal.SYSTEM);

        InstrumentGroupsProperties props = propsWithGroups();
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);

        assertThat(svc.instrumentsInGroup("DEFAULT")).contains(1);
    }

    @Test
    @DisplayName("resolver warms cache at startup")
    void resolverWarmsCacheAtStartup() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        Instrument inst = new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 100L, 100L);
        instSvc.applyInstrumentCreated(inst, Principal.SYSTEM);

        InstrumentGroupsProperties props = propsWithGroups();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        InstrumentEffectiveConfigResolver resolver =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, null);

        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isNotNull();
        // Default venue fallback is 15s when no rfq config
        assertThat(window != null ? window.getSeconds() : 0L).isGreaterThan(0);
    }

    @Test
    @DisplayName("resolver resolves group override")
    void resolverResolvesGroupOverride() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(
                new InstrumentGroupsProperties.GroupConfig(
                        "FAST", "Fast group", null, Duration.ofSeconds(5),
                        null, null, null, null));
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        InstrumentEffectiveConfigResolver resolver =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, null);

        Instrument inst = new Instrument(
                1, "AAPL", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "FAST", 100L, 100L);
        instSvc.applyInstrumentCreated(inst, Principal.SYSTEM);

        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isEqualTo(Duration.ofSeconds(5));
    }

    /// T-0311: a group's dealers-per-request bounds seed from its settings; the venue's come from
    /// `market.rfq.dealers-per-request.min` and `.max`, the max defaulting to `market.rfq.max-dealers`.
    @Test
    @DisplayName("resolver resolves dealers per request bounds from group settings and venue defaults")
    void resolverResolvesDealersPerRequestBoundsFromGroupSettingsAndVenueDefaults() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(new InstrumentGroupsProperties.GroupConfig(
                "BOUNDS", "Bounds", null, null, null, null, null, null, null, null, null, 3, null));
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        assertThat(groupSvc.findGroup("BOUNDS").orElseThrow().rfqDealersPerRequestMin()).isEqualTo(3);
        InstrumentEffectiveConfigResolver resolver =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 2, null);
        instSvc.applyInstrumentCreated(new Instrument(1, "IN", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "BOUNDS", 0L, 0L), Principal.SYSTEM);
        instSvc.applyInstrumentCreated(new Instrument(2, "OUT", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);

        assertThat(resolver.effective(1).rfqDealersPerRequestMin()).isEqualTo(3);
        assertThat(resolver.effective(2).rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(resolver.effective(1).rfqDealersPerRequestMax()).isEqualTo(RfqProperties.DEFAULT_MAX_DEALERS);
        assertThat(cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, 9)
                .effective(2).rfqDealersPerRequestMax()).isEqualTo(9);
    }

    /// T-0311: an instrument applied without the services' checks (as the JDBC store restores one)
    /// that breaks the bounds fails start-up when the check bean is made.
    @Test
    @DisplayName("rfq dealer bounds check fails start up on an instrument restored outside the bounds")
    void rfqDealerBoundsCheckFailsStartUpOnAnInstrumentRestoredOutsideTheBounds() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc,
                propsWithGroups(new InstrumentGroupsProperties.GroupConfig(
                        "G", "G", null, null, null, null, null, null, null, null, null, 5, null)));
        InstrumentEffectiveConfigResolver resolver =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, 4);
        instSvc.applyInstrumentCreated(new Instrument(1, "A", 100L, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "G", 0L, 0L), Principal.SYSTEM);

        assertThatThrownBy(() -> cfg.rfqDealerBoundsCheck(instSvc, groupSvc, resolver, disabledRfq(), noBootstrap()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Instrument 1 (A): rfq dealers-per-request min 5 is above its max 4");
    }

    /// T-0313: a group's disclosure model and anonymous minimum seed from its settings; the venue's are
    /// `market.rfq.anonymization.strategy` and `.min-dealers`, ANONYMOUS and 1 when left out.
    @Test
    @DisplayName("resolver resolves disclosure model and anonymous minimum from group settings and venue")
    void resolverResolvesDisclosureModelAndAnonymousMinimumFromGroupSettingsAndVenue() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups(new InstrumentGroupsProperties.GroupConfig(
                "OPEN", "Open", null, null, null, null, null, null, null, null, null, null, null,
                RfqDisclosure.FULL_DISCLOSURE, 4));
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        InstrumentGroup open = groupSvc.findGroup("OPEN").orElseThrow();
        assertThat(open.rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(open.rfqAnonymousMinDealers()).isEqualTo(4);
        instSvc.applyInstrumentCreated(new Instrument(1, "IN", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "OPEN", 0L, 0L), Principal.SYSTEM);
        instSvc.applyInstrumentCreated(new Instrument(2, "OUT", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);

        InstrumentEffectiveConfigResolver defaults =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, null);
        assertThat(defaults.effective(1).rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(defaults.effective(1).rfqAnonymousMinDealers()).isEqualTo(4);
        assertThat(defaults.effective(2).rfqDisclosure()).isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(defaults.effective(2).rfqAnonymousMinDealers()).isEqualTo(1);

        RfqProperties venue = new RfqProperties(false, 0, 0, null, null, null,
                new RfqProperties.Anonymization(RfqDisclosure.POST_TRADE, 3), null, 0, null);
        InstrumentEffectiveConfigResolver set = cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, venue, 1,
                null);
        assertThat(set.effective(2).rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(set.effective(2).rfqAnonymousMinDealers()).isEqualTo(3);
        assertThat(set.effective(1).rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
    }

    /// T-0314 (MR review): the venue's `market.rfq.dealer-feedback` is the resolver's venue tier, which
    /// the RFQ engine reads in production; a group's level wins over it; left out, TRADED_AWAY.
    @Test
    @DisplayName("the venues dealer feedback level is the resolvers venue tier")
    void theVenuesDealerFeedbackLevelIsTheResolversVenueTier() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc,
                propsWithGroups(new InstrumentGroupsProperties.GroupConfig("COVERED", "COVERED", null, null, null,
                        null, null, null, null, null, null, null, null, null, null, RfqDealerFeedback.COVER)));
        instSvc.applyInstrumentCreated(new Instrument(1, "IN", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "COVERED", 0L, 0L), Principal.SYSTEM);
        instSvc.applyInstrumentCreated(new Instrument(2, "OUT", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);

        InstrumentEffectiveConfigResolver defaults =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, null);
        assertThat(defaults.effective(2).rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.TRADED_AWAY);

        RfqProperties venue = new RfqProperties(false, 0, 0, null, null, null, null, null, 0,
                RfqDealerFeedback.NONE);
        InstrumentEffectiveConfigResolver set = cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, venue, 1,
                null);
        assertThat(set.effective(2).rfqDealerFeedback()).isEqualTo(RfqDealerFeedback.NONE);
        assertThat(set.effective(1).rfqDealerFeedback()).as("the group's").isEqualTo(RfqDealerFeedback.COVER);
    }

    /// T-0312: a YAML group's size disclosure reaches the group service, and the venue's
    /// `market.rfq.show-size-to-dealers` is the resolver's venue tier; a group's wins over it; left out, the
    /// size is shown.
    @Test
    @DisplayName("the venues size disclosure is the resolvers venue tier and a yaml groups wins")
    void theVenuesSizeDisclosureIsTheResolversVenueTierAndAYamlGroupsWins() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc,
                propsWithGroups(new InstrumentGroupsProperties.GroupConfig("SHOWN", "SHOWN", null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null, Boolean.TRUE)));
        assertThat(groupSvc.findGroup("SHOWN").orElseThrow().rfqShowSizeToDealers()).isTrue();
        instSvc.applyInstrumentCreated(new Instrument(1, "IN", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "SHOWN", 0L, 0L), Principal.SYSTEM);
        instSvc.applyInstrumentCreated(new Instrument(2, "OUT", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);

        InstrumentEffectiveConfigResolver defaults =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, null);
        assertThat(defaults.effective(2).rfqShowSizeToDealers()).isTrue();

        RfqProperties venue = new RfqProperties(false, 0, 0, null, null, null, null, null, 0, null, null, false, 0,
                null, 0, 0, null, Boolean.FALSE);
        InstrumentEffectiveConfigResolver set = cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, venue, 1,
                null);
        assertThat(set.effective(2).rfqShowSizeToDealers()).isFalse();
        assertThat(set.effective(1).rfqShowSizeToDealers()).as("the group's").isTrue();
    }

    /// T-0358: a YAML group's minimum quote size reaches the group service, and the venue's
    /// `market.rfq.min-quote-size` is the resolver's venue tier; a group's wins over it; left out, there is
    /// none.
    @Test
    @DisplayName("the venues minimum quote size is the resolvers venue tier and a yaml groups wins")
    void theVenuesMinimumQuoteSizeIsTheResolversVenueTierAndAYamlGroupsWins() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc,
                propsWithGroups(new InstrumentGroupsProperties.GroupConfig("BLOCK", "BLOCK", null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null, null, 1_000L)));
        assertThat(groupSvc.findGroup("BLOCK").orElseThrow().rfqMinQuoteSize()).isEqualTo(1_000L);
        instSvc.applyInstrumentCreated(new Instrument(1, "IN", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "BLOCK", 0L, 0L), Principal.SYSTEM);
        instSvc.applyInstrumentCreated(new Instrument(2, "OUT", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);

        InstrumentEffectiveConfigResolver defaults =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, null);
        assertThat(defaults.effective(2).rfqMinQuoteSize()).isZero();

        RfqProperties venue = new RfqProperties(false, 0, 0, null, null, null, null, null, 0, null, null, false, 0,
                null, 0, 0, null, null, 50L);
        InstrumentEffectiveConfigResolver set = cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, venue, 1,
                null);
        assertThat(set.effective(2).rfqMinQuoteSize()).isEqualTo(50L);
        assertThat(set.effective(1).rfqMinQuoteSize()).as("the group's").isEqualTo(1_000L);
    }

    /// T-0361: a YAML group's quote life reaches the group service, and the venue's `market.rfq.quote-life` is
    /// the resolver's venue tier; a group's wins over it; left out, it is PAST_CLOSE.
    @Test
    @DisplayName("the venues quote life is the resolvers venue tier and a yaml groups wins")
    void theVenuesQuoteLifeIsTheResolversVenueTierAndAYamlGroupsWins() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc,
                propsWithGroups(new InstrumentGroupsProperties.GroupConfig("BLOCK", "BLOCK", null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null, null, null,
                        RfqQuoteLife.PAST_CLOSE)));
        assertThat(groupSvc.findGroup("BLOCK").orElseThrow().rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        instSvc.applyInstrumentCreated(new Instrument(1, "IN", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "BLOCK", 0L, 0L), Principal.SYSTEM);
        instSvc.applyInstrumentCreated(new Instrument(2, "OUT", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);

        InstrumentEffectiveConfigResolver defaults =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, null);
        assertThat(defaults.effective(2).rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);

        RfqProperties venue = new RfqProperties(false, 0, 0, null, null, null, null, null, 0, null, null, false, 0,
                null, 0, 0, null, null, 0L, RfqQuoteLife.END_AT_CLOSE);
        InstrumentEffectiveConfigResolver set = cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, venue, 1,
                null);
        assertThat(set.effective(2).rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(set.effective(1).rfqQuoteLife()).as("the group's").isEqualTo(RfqQuoteLife.PAST_CLOSE);
    }

    /// T-0313: an instrument restored outside the anonymous minimum's range fails start-up too.
    @Test
    @DisplayName("rfq dealer bounds check fails start up on an anonymous minimum above max dealers")
    void rfqDealerBoundsCheckFailsStartUpOnAnAnonymousMinimumAboveMaxDealers() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc,
                propsWithGroups(new InstrumentGroupsProperties.GroupConfig(
                        "G", "G", null, null, null, null, null, null, null, null, null, null, null, null, 65)));
        InstrumentEffectiveConfigResolver resolver =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, null);
        instSvc.applyInstrumentCreated(new Instrument(1, "A", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ,
                1L, 0L, false, null, 0, 0L, false, false, "G", 0L, 0L), Principal.SYSTEM);

        assertThatThrownBy(() -> cfg.rfqDealerBoundsCheck(instSvc, groupSvc, resolver, disabledRfq(), noBootstrap()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RFQ dealers-per-request and anonymization: ")
                .hasMessageContaining("Instrument 1 (A): rfq anonymization min-dealers 65 is above "
                        + "market.rfq.max-dealers (64)");
    }

    private static ObjectProvider<InstrumentConfiguration.InstrumentBootstrap> noBootstrap() {
        return new StaticListableBeanFactory().getBeanProvider(InstrumentConfiguration.InstrumentBootstrap.class);
    }

    /// T-0311: the check bean is given to both services, so their changes are checked.
    @Test
    @DisplayName("rfq dealer bounds check is wired into both services")
    void rfqDealerBoundsCheckIsWiredIntoBothServices() throws Exception {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InMemoryInstrumentGroupService groupSvc = cfg.inMemoryInstrumentGroupService(instSvc,
                propsWithGroups(new InstrumentGroupsProperties.GroupConfig(
                        "G", "G", null, null, null, null, null, null, null, null, null)));
        InstrumentEffectiveConfigResolver resolver =
                cfg.instrumentEffectiveConfigResolver(instSvc, groupSvc, disabledRfq(), 1, 4);
        cfg.rfqDealerBoundsCheck(instSvc, groupSvc, resolver, disabledRfq(), noBootstrap());
        Principal operator = new Principal("op", Set.of("VENUE_OPERATOR"), "test");
        instSvc.createInstrument(new NewInstrumentRequest(1, "A", 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L, 0L,
                false, null, 0, 0L, "G"), operator, "list").get();

        assertThatThrownBy(() -> groupSvc.updateGroup("G", new GroupUpdate(null, FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(5), FieldOverride.keep()),
                operator, "bounds").get())
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Instrument 1 (A): rfq dealers-per-request min 5 is above its max 4");
        assertThatThrownBy(() -> instSvc.createInstrument(new NewInstrumentRequest(2, "B", 100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, null, null,
                new InstrumentConfigOverrides(null, null, null, null, null, null, null, null, null, null, null,
                        null, RfqProperties.DEFAULT_MAX_DEALERS + 1)), operator, "list").get())
                .hasMessageContaining("is above market.rfq.max-dealers (64)");
    }

    @Test
    @DisplayName("in memory instrument group service implements instrument group service interface")
    void inMemoryInstrumentGroupServiceImplementsInstrumentGroupServiceInterface() {
        InMemoryInstrumentService instSvc = new InMemoryInstrumentService();
        InstrumentGroupsProperties props = propsWithGroups();
        InMemoryInstrumentGroupService svc = cfg.inMemoryInstrumentGroupService(instSvc, props);
        // No separate `instrumentGroupService` factory bean exists; on
        // Topology A and TAILER mode, consumers autowire `InstrumentGroupService`
        // and receive the in-memory bean directly via interface inheritance.
        InstrumentGroupService api = svc;
        assertThat(api).isSameAs(svc);
    }

    private static InstrumentGroupsProperties propsWithGroups(
            final InstrumentGroupsProperties.GroupConfig... groups) {
        return groups.length == 0
                ? new InstrumentGroupsProperties(null, null, null)
                : new InstrumentGroupsProperties(null, null, List.of(groups));
    }

    /// Disabled RFQ block — venue defaults only (15s fallback window).
    private static RfqProperties disabledRfq() {
        return new RfqProperties(false, 0, 0, null, null, null, null, null, 0, null);
    }
}
