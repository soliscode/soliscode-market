/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.DealerPolicy;
import com.soliscode.market.session.DealerListLoader;
import com.soliscode.market.session.SessionRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0311 (RQ-11): the venue's dealer policy finds a dealer's firm the first time it meets its id,
/// a dealer given its id at a logon after other requests included, and draws the dealer firms again
/// after the session registry changes.
@Tag("unit")
class RfqDealerPolicyTest {

    private final SessionRegistry registry = new SessionRegistry();
    private final ConcurrentHashMap<String, Integer> dealerIds = new ConcurrentHashMap<>();

    private void register(final String compId, final int firm, final RfqRole role) {
        registry.register(new SessionRegistry.SessionInfo("MARKET", compId, firm,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true, role, true));
    }

    private RfqDealerPolicy policy(final RfqDealerRelationships relationships) {
        return new RfqDealerPolicy(registry, dealerIds, relationships, null, 2, 5, RfqWindowType.TIMER,
                RfqDisclosure.POST_TRADE, 3);
    }

    @Test
    @DisplayName("an id the map does not name and a dealer with no session have no firm until the registry changes")
    void anIdTheMapDoesNotNameAndADealerWithNoSessionHaveNoFirmUntilTheRegistryChanges() {
        RfqDealerPolicy policy = policy(RfqDealerRelationships.NONE);
        int ghost = DealerListLoader.dealerIdFor(dealerIds, "GHOST");

        assertThat(policy.firmOf(DealerListLoader.DEALER_ID_BASE + 500)).isEqualTo(DealerPolicy.NO_FIRM);
        assertThat(policy.firmOf(ghost)).isEqualTo(DealerPolicy.NO_FIRM);
        assertThat(policy.firmOf(ghost)).as("the answer kept").isEqualTo(DealerPolicy.NO_FIRM);

        register("GHOST", 6, RfqRole.DEALER);
        assertThat(policy.firmOf(ghost)).as("drawn again after the registry changed").isEqualTo(6);
        assertThat(policy.firmOf(ghost)).isEqualTo(6);
    }

    @Test
    @DisplayName("a dealers firm is found even when its id is given after the policy has answered")
    void aDealersFirmIsFoundEvenWhenItsIdIsGivenAfterThePolicyHasAnswered() {
        register("D2", 2, RfqRole.DEALER);
        register("D5", 5, RfqRole.BOTH);
        RfqDealerPolicy policy = policy(RfqDealerRelationships.NONE);
        int d2 = DealerListLoader.dealerIdFor(dealerIds, "D2");
        assertThat(policy.firmOf(d2)).isEqualTo(2);
        assertThat(policy.isDealerFirm(5)).isTrue();

        // D5 is given its dealer id only at its first logon, after the policy has answered.
        int d5 = DealerListLoader.dealerIdFor(dealerIds, "D5");

        assertThat(policy.firmOf(d5)).isEqualTo(5);
    }

    @Test
    @DisplayName("a session with no firm is no firm and a requester only firm is no dealer firm")
    void aSessionWithNoFirmIsNoFirmAndARequesterOnlyFirmIsNoDealerFirm() {
        register("LONE", 0, RfqRole.BOTH);
        register("R7", 7, RfqRole.REQUESTER);
        RfqDealerPolicy policy = policy(RfqDealerRelationships.NONE);

        assertThat(policy.firmOf(DealerListLoader.dealerIdFor(dealerIds, "LONE"))).isEqualTo(DealerPolicy.NO_FIRM);
        assertThat(policy.isDealerFirm(7)).isFalse();
        assertThat(policy.isDealerFirm(0)).isFalse();
    }

    @Test
    @DisplayName("T-0439: a firm whose only quoting session is FIXP is no dealer firm (Feature 042 SET-4)")
    void aFixpSessionIsNoDealer() {
        registry.register(new SessionRegistry.SessionInfo("MARKET", "BIN8", 8, SessionRegistry.SessionType.ORDER_ENTRY,
                java.util.Set.of(), true, RfqRole.BOTH, true, com.soliscode.market.api.SessionProtocol.FIXP));
        RfqDealerPolicy policy = policy(RfqDealerRelationships.NONE);
        assertThat(policy.isDealerFirm(8)).isFalse();
    }

    @Test
    @DisplayName("the dealer firms are drawn again after the registry changes")
    void theDealerFirmsAreDrawnAgainAfterTheRegistryChanges() {
        RfqDealerPolicy policy = policy(RfqDealerRelationships.NONE);
        assertThat(policy.isDealerFirm(3)).isFalse();

        register("D3", 3, RfqRole.DEALER);
        assertThat(policy.isDealerFirm(3)).isTrue();

        registry.unregister("MARKET", "D3");
        assertThat(policy.isDealerFirm(3)).isFalse();
    }

    @Test
    @DisplayName("without the resolver the venues bounds and window apply")
    void withoutTheResolverTheVenuesBoundsAndWindowApply() {
        RfqDealerPolicy policy = policy(RfqDealerRelationships.NONE);

        assertThat(policy.minDealers(1)).isEqualTo(2);
        assertThat(policy.maxDealers(1)).isEqualTo(5);
        assertThat(policy.singleDealerWindow(1)).isFalse();
        assertThat(new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, null, 1, 5,
                RfqWindowType.FIRST_RESPONSE, RfqDisclosure.ANONYMOUS, 1).singleDealerWindow(1)).isTrue();
    }

    /// T-0313: without the resolver the venue's model and anonymous minimum apply.
    @Test
    @DisplayName("without the resolver the venues disclosure model and anonymous minimum apply")
    void withoutTheResolverTheVenuesDisclosureModelAndAnonymousMinimumApply() {
        RfqDealerPolicy policy = policy(RfqDealerRelationships.NONE);

        assertThat(policy.disclosure(1)).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(policy.anonymousMinDealers(1)).isEqualTo(3);
    }

    /// T-0313: with the resolver each instrument's resolved model and anonymous minimum apply, read
    /// at each call so a change applies to the next RFQ.
    @Test
    @DisplayName("with the resolver each instruments resolved disclosure model and anonymous minimum apply")
    void withTheResolverEachInstrumentsResolvedDisclosureModelAndAnonymousMinimumApply() {
        InstrumentEffectiveConfigResolver resolver = new InstrumentEffectiveConfigResolver(
                id -> id == 1 ? new InstrumentEffectiveConfigResolver.InstrumentOverrides("DEFAULT", null, null,
                        null, null, null, null, null, null, null, null, null, null, null,
                        RfqDisclosure.FULL_DISCLOSURE, 4) : null,
                new InMemoryInstrumentGroupService().catalog(), venue());
        RfqDealerPolicy policy = new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, resolver,
                1, 5, RfqWindowType.TIMER, RfqDisclosure.FULL_DISCLOSURE, 9);

        assertThat(policy.disclosure(1)).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(policy.anonymousMinDealers(1)).isEqualTo(4);
        assertThat(policy.disclosure(2)).as("the resolver's venue tier").isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(policy.anonymousMinDealers(2)).isEqualTo(2);
    }

    /// T-0314: the dealer-feedback level, the venue's without the resolver, each instrument's resolved one
    /// with it.
    @Test
    @DisplayName("the dealer feedback level is the venues without the resolver and each instruments with it")
    void theDealerFeedbackLevelIsTheVenuesWithoutTheResolverAndEachInstrumentsWithIt() {
        assertThat(new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, null, 1, 5,
                RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE).dealerFeedback(1))
                .isEqualTo(RfqDealerFeedback.NONE);
        assertThat(policy(RfqDealerRelationships.NONE).dealerFeedback(1)).as("the venue's default")
                .isEqualTo(RfqDealerFeedback.TRADED_AWAY);

        InstrumentEffectiveConfigResolver resolver = new InstrumentEffectiveConfigResolver(
                id -> id == 1 ? new InstrumentEffectiveConfigResolver.InstrumentOverrides("DEFAULT", null, null,
                        null, null, null, null, null, null, null, null, null, null, null, null, null,
                        RfqDealerFeedback.BEST) : null,
                new InMemoryInstrumentGroupService().catalog(), venue());
        RfqDealerPolicy policy = new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, resolver,
                1, 5, RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE);

        assertThat(policy.dealerFeedback(1)).isEqualTo(RfqDealerFeedback.BEST);
        assertThat(policy.dealerFeedback(2)).as("the resolver's venue tier").isEqualTo(RfqDealerFeedback.TRADED_AWAY);
    }

    /// T-0312: size disclosure, the venue's without the resolver, each instrument's resolved one with it.
    @Test
    @DisplayName("size disclosure is the venues without the resolver and each instruments with it")
    void sizeDisclosureIsTheVenuesWithoutTheResolverAndEachInstrumentsWithIt() {
        assertThat(new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, null, 1, 5,
                RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE, false).showsSize(1))
                .isFalse();
        assertThat(policy(RfqDealerRelationships.NONE).showsSize(1)).as("the venue's default").isTrue();

        InstrumentEffectiveConfigResolver resolver = new InstrumentEffectiveConfigResolver(
                id -> id == 1 ? new InstrumentEffectiveConfigResolver.InstrumentOverrides("DEFAULT", null, null,
                        null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                        Boolean.FALSE) : null,
                new InMemoryInstrumentGroupService().catalog(), venue());
        RfqDealerPolicy policy = new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, resolver,
                1, 5, RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE, false);

        assertThat(policy.showsSize(1)).isFalse();
        assertThat(policy.showsSize(2)).as("the resolver's venue tier, not the policy's own").isTrue();
    }

    /// T-0358: the minimum quote size, the venue's without the resolver, each instrument's resolved one with it.
    @Test
    @DisplayName("the minimum quote size is the venues without the resolver and each instruments with it")
    void theMinimumQuoteSizeIsTheVenuesWithoutTheResolverAndEachInstrumentsWithIt() {
        assertThat(new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, null, 1, 5,
                RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE, true, 75L).minQuoteSize(1))
                .isEqualTo(75L);
        assertThat(policy(RfqDealerRelationships.NONE).minQuoteSize(1)).as("the venue's default").isZero();
        assertThat(new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, null, 1, 5,
                RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE, false).minQuoteSize(1))
                .as("the form before T-0358").isZero();

        InstrumentEffectiveConfigResolver resolver = new InstrumentEffectiveConfigResolver(
                id -> id == 1 ? new InstrumentEffectiveConfigResolver.InstrumentOverrides("DEFAULT", null, null,
                        null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                        null, 40L) : null,
                new InMemoryInstrumentGroupService().catalog(), venue());
        RfqDealerPolicy policy = new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, resolver,
                1, 5, RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE, true, 75L);

        assertThat(policy.minQuoteSize(1)).isEqualTo(40L);
        assertThat(policy.minQuoteSize(2)).as("the resolver's venue tier, not the policy's own").isZero();
    }

    /// T-0361: the quote life, the venue's without the resolver, each instrument's resolved one with it.
    @Test
    @DisplayName("the quote life is the venues without the resolver and each instruments with it")
    void theQuoteLifeIsTheVenuesWithoutTheResolverAndEachInstrumentsWithIt() {
        assertThat(new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, null, 1, 5,
                RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE, true, 0L,
                RfqQuoteLife.END_AT_CLOSE).quoteLife(1)).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, null, 1, 5,
                RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE, true, 0L).quoteLife(1))
                .as("the form before T-0361").isEqualTo(RfqQuoteLife.PAST_CLOSE);

        InstrumentEffectiveConfigResolver resolver = new InstrumentEffectiveConfigResolver(
                id -> id == 1 ? new InstrumentEffectiveConfigResolver.InstrumentOverrides("DEFAULT", null, null,
                        null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, RfqQuoteLife.END_AT_CLOSE) : null,
                new InMemoryInstrumentGroupService().catalog(), venue());
        RfqDealerPolicy policy = new RfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE, resolver,
                1, 5, RfqWindowType.TIMER, RfqDisclosure.ANONYMOUS, 1, RfqDealerFeedback.NONE, true, 0L,
                RfqQuoteLife.END_AT_CLOSE);

        assertThat(policy.quoteLife(1)).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(policy.quoteLife(2)).as("the resolver's venue tier, not the policy's own")
                .isEqualTo(RfqQuoteLife.PAST_CLOSE);
    }

    private static InstrumentEffectiveConfigResolver.VenueDefaultsLookup venue() {
        return new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
            @Override public @Nullable String tradingScheduleJson() { return null; }
            @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(15); }
            @Override public Set<String> rfqDealers() { return Set.of(); }
            @Override public @Nullable String priceBandJson() { return null; }
            @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
            @Override public Set<TradingMode> sessionTypeEligibility() { return Set.of(TradingMode.values()); }
            @Override public RfqWindowType rfqQuoteWindowType() { return RfqWindowType.TIMER; }
            @Override public int rfqMinDealers() { return 1; }
            @Override public int rfqAnonymousMinDealers() { return 2; }
        };
    }

    @Test
    @DisplayName("relationships limit whom a firm may ask and never a session with no firm")
    void relationshipsLimitWhomAFirmMayAskAndNeverASessionWithNoFirm() {
        RfqDealerRelationships relationships = RfqDealerRelationships.fromSettings(new FirmsProperties(List.of(
                new FirmsProperties.Firm("A", 1, false, null, List.of(2, 3)),
                new FirmsProperties.Firm("B", 2, false, null, List.of()),
                new FirmsProperties.Firm("C", null, false, null, List.of(1)))));
        RfqDealerPolicy policy = policy(relationships);

        assertThat(policy.mayAsk(1, 2)).isTrue();
        assertThat(policy.mayAsk(1, 5)).isFalse();
        assertThat(policy.mayAsk(1, DealerPolicy.NO_FIRM)).isFalse();
        assertThat(policy.mayAsk(2, 5)).as("an empty list: any").isTrue();
        assertThat(policy.mayAsk(3, 2)).as("C, given id 3 in order, asks only 1").isFalse();
        assertThat(policy.mayAsk(3, 1)).isTrue();
        assertThat(policy.mayAsk(DealerPolicy.NO_FIRM, 5)).as("no firm: no relationships").isTrue();
    }
}
