package com.soliscode.market.app.config;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.RfqWindowType;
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
        return new RfqDealerPolicy(registry, dealerIds, relationships, null, 2, 5, RfqWindowType.TIMER);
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
                RfqWindowType.FIRST_RESPONSE).singleDealerWindow(1)).isTrue();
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
