/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.InstrumentEffectiveConfig;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.ResolutionTier;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class InstrumentEffectiveConfigResolverTest {

    private static final Principal OPERATOR =
            new Principal("op", Set.of(ConfigRole.VENUE_OPERATOR.name()), "test");

    @SuppressWarnings("NullAway")
    private InMemoryInstrumentGroupService groupService;

    private final AtomicReference<InstrumentEffectiveConfigResolver.InstrumentOverrides> overridesA =
            new AtomicReference<>();

    private final InstrumentEffectiveConfigResolver.VenueDefaultsLookup venueDefaults =
            new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
                @Override public @Nullable String tradingScheduleJson() { return null; }
                @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(15); }
                @Override public Set<String> rfqDealers() { return Set.of(); }
                @Override public @Nullable String priceBandJson() { return null; }
                @Override public RiskLimitsConfig riskLimits() {
                    return new RiskLimitsConfig(1_000_000L, null, null);
                }
                @Override public Set<TradingMode> sessionTypeEligibility() {
                    return Set.of(TradingMode.ORDER, TradingMode.RFQ);
                }
                @Override public RfqWindowType rfqQuoteWindowType() {
                    return RfqWindowType.TIMER;
                }
                @Override public int rfqMinDealers() {
                    return 1;
                }
            };

    @SuppressWarnings("NullAway")
    private InstrumentEffectiveConfigResolver resolver;

    @BeforeEach
    void setUp() {
        groupService = new InMemoryInstrumentGroupService();
        resolver = new InstrumentEffectiveConfigResolver(
                id -> id == 1 ? overridesA.get() : null,
                groupService.catalog(),
                venueDefaults);
    }

    @Test
    @DisplayName("resolve no override at any tier returns venue default")
    void resolveNoOverrideAtAnyTierReturnsVenueDefault() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        InstrumentEffectiveConfig ec = resolver.effective(1);
        assertThat(ec.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(15));
        assertThat(ec.sourceTier().get(GroupableField.RFQ_QUOTE_WINDOW))
                .isEqualTo(ResolutionTier.VENUE);
    }

    @Test
    @DisplayName("resolve group override only returns group value")
    void resolveGroupOverrideOnlyReturnsGroupValue() {
        groupService.createGroup(new NewGroupRequest(
                "US_LC", "US LC", null, Duration.ofSeconds(30), null, null, null, null),
                OPERATOR, "create");
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "US_LC", null, null, null, null, null, null));
        InstrumentEffectiveConfig ec = resolver.effective(1);
        assertThat(ec.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(30));
        assertThat(ec.sourceTier().get(GroupableField.RFQ_QUOTE_WINDOW))
                .isEqualTo(ResolutionTier.GROUP);
    }

    @Test
    @DisplayName("resolve instrument window type and min dealers win over group and venue")
    void resolveInstrumentWindowTypeAndMinDealersWinOverGroupAndVenue() {
        // Group tier: MIN_DEALER with threshold 3.
        groupService.createGroup(new NewGroupRequest(
                "MD", "MD", null, null, null, null, null, null,
                RfqWindowType.MIN_DEALER, 3),
                OPERATOR, "create");
        // Instrument tier (T-0162): MIN_DEALER threshold 2 — must win over the
        // group's 3 and the venue's TIMER/1.
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "MD", null, null, null, null, null, null,
                RfqWindowType.MIN_DEALER, 2));

        InstrumentEffectiveConfig ec = resolver.effective(1);
        assertThat(ec.rfqQuoteWindowType()).isEqualTo(RfqWindowType.MIN_DEALER);
        assertThat(ec.rfqMinDealers()).isEqualTo(2);
        assertThat(ec.sourceTier().get(GroupableField.RFQ_QUOTE_WINDOW_TYPE))
                .isEqualTo(ResolutionTier.INSTRUMENT);
        assertThat(ec.sourceTier().get(GroupableField.RFQ_MIN_DEALERS))
                .isEqualTo(ResolutionTier.INSTRUMENT);
    }

    @Test
    @DisplayName("notional basis is per unit times one when no tier sets it")
    void notionalBasisIsPerUnitTimesOneWhenNoTierSetsIt() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        assertThat(resolver.notionalBasis(1)).isSameAs(NotionalBasis.DEFAULT);
        assertThat(resolver.effective(1).sourceTier().get(GroupableField.PRICE_BASIS)).isEqualTo(ResolutionTier.VENUE);
    }

    @Test
    @DisplayName("notional basis comes from the group and the instrument wins")
    void notionalBasisComesFromTheGroupAndTheInstrumentWins() {
        // T-0289: a Treasury group, percent of par; one instrument in it sets its own multiplier.
        groupService.createGroup(new NewGroupRequest(
                "UST", "Treasuries", null, null, null, null, null, null, null, null,
                PriceBasis.PERCENT_OF_PAR, null), OPERATOR, "create");
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "UST", null, null, null, null, null, null, null, null, null, 10L));

        InstrumentEffectiveConfig ec = resolver.effective(1);
        assertThat(ec.priceBasis()).isEqualTo(PriceBasis.PERCENT_OF_PAR);
        assertThat(ec.contractMultiplier()).isEqualTo(10L);
        assertThat(ec.sourceTier().get(GroupableField.PRICE_BASIS)).isEqualTo(ResolutionTier.GROUP);
        assertThat(ec.sourceTier().get(GroupableField.CONTRACT_MULTIPLIER)).isEqualTo(ResolutionTier.INSTRUMENT);
        assertThat(resolver.notionalBasis(1)).isEqualTo(new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 10L));
        assertThat(resolver.effectiveValue(1, GroupableField.CONTRACT_MULTIPLIER)).isEqualTo(10L);
    }

    @Test
    @DisplayName("notional basis follows a rebuild")
    void notionalBasisFollowsARebuild() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        assertThat(resolver.notionalBasis(1)).isSameAs(NotionalBasis.DEFAULT);
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null, null, null, PriceBasis.PERCENT_OF_PAR, null));
        resolver.rebuildForInstrument(1, ChangeSource.REST);
        assertThat(resolver.notionalBasis(1).priceBasis()).isEqualTo(PriceBasis.PERCENT_OF_PAR);
    }

    @Test
    @DisplayName("a group with a multiplier below one is refused")
    void aGroupWithAMultiplierBelowOneIsRefused() {
        Throwable refused = groupService.validateCreateGroup(new NewGroupRequest(
                "BAD", "Bad", null, null, null, null, null, null, null, null, null, 0L), OPERATOR, "create");
        assertThat(refused).hasMessageContaining("contract multiplier must be 1 or more");
    }

    @Test
    @DisplayName("resolve instrument min dealers only window type still falls to group")
    void resolveInstrumentMinDealersOnlyWindowTypeStillFallsToGroup() {
        // Group sets the window-type; the instrument overrides only min-dealers.
        groupService.createGroup(new NewGroupRequest(
                "MD", "MD", null, null, null, null, null, null,
                RfqWindowType.MIN_DEALER, 5),
                OPERATOR, "create");
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "MD", null, null, null, null, null, null,
                null, 2));

        InstrumentEffectiveConfig ec = resolver.effective(1);
        assertThat(ec.rfqMinDealers()).isEqualTo(2);
        assertThat(ec.sourceTier().get(GroupableField.RFQ_MIN_DEALERS))
                .isEqualTo(ResolutionTier.INSTRUMENT);
        // window-type has no instrument override → falls to the group tier
        assertThat(ec.rfqQuoteWindowType()).isEqualTo(RfqWindowType.MIN_DEALER);
        assertThat(ec.sourceTier().get(GroupableField.RFQ_QUOTE_WINDOW_TYPE))
                .isEqualTo(ResolutionTier.GROUP);
    }

    @Test
    @DisplayName("rebuild for instrument fires for changed window type and min dealers")
    void rebuildForInstrumentFiresForChangedWindowTypeAndMinDealers() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        resolver.effective(1); // warm cache

        List<GroupableField<?>> fired = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldV, newV, source) -> fired.add(field));

        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null,
                RfqWindowType.MIN_DEALER, 4));
        resolver.rebuildForInstrument(1, ChangeSource.REST);

        assertThat(fired).containsExactlyInAnyOrder(
                GroupableField.RFQ_QUOTE_WINDOW_TYPE, GroupableField.RFQ_MIN_DEALERS);
    }

    @Test
    @DisplayName("resolve instrument and group override returns instrument value")
    void resolveInstrumentAndGroupOverrideReturnsInstrumentValue() {
        groupService.createGroup(new NewGroupRequest(
                "US_LC", "US LC", null, Duration.ofSeconds(30), null, null, null, null),
                OPERATOR, "create");
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "US_LC", null, Duration.ofSeconds(45), null, null, null, null));
        InstrumentEffectiveConfig ec = resolver.effective(1);
        assertThat(ec.rfqQuoteWindow()).isEqualTo(Duration.ofSeconds(45));
        assertThat(ec.sourceTier().get(GroupableField.RFQ_QUOTE_WINDOW))
                .isEqualTo(ResolutionTier.INSTRUMENT);
    }

    /// T-0304: an empty RFQ dealer list counts as none, so it does not hide the group's list.
    @Test
    @DisplayName("an empty instrument dealer list falls through to the groups")
    void anEmptyInstrumentDealerListFallsThroughToTheGroups() {
        groupService.createGroup(new NewGroupRequest(
                "US_LC", "US LC", null, null, Set.of("D1", "D2"), null, null, null),
                OPERATOR, "create");
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "US_LC", null, null, Set.of(), null, null, null));
        InstrumentEffectiveConfig ec = resolver.effective(1);
        assertThat(ec.rfqDealers()).containsExactlyInAnyOrder("D1", "D2");
        assertThat(ec.sourceTier().get(GroupableField.RFQ_DEALERS)).isEqualTo(ResolutionTier.GROUP);

        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "US_LC", null, null, Set.of("D3"), null, null, null));
        resolver.rebuildForInstrument(1, ChangeSource.REST);
        assertThat(resolver.effective(1).rfqDealers()).containsExactly("D3");
    }

    @Test
    @DisplayName("effective value typed accessor returns field")
    void effectiveValueTypedAccessorReturnsField() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        Duration window = resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW);
        assertThat(window).isEqualTo(Duration.ofSeconds(15));
        Set<String> dealers = resolver.effectiveValue(1, GroupableField.RFQ_DEALERS);
        assertThat(dealers).isEmpty();
        RiskLimitsConfig risk = Objects.requireNonNull(
                resolver.effectiveValue(1, GroupableField.RISK_LIMITS));
        assertThat(risk.maxOrderNotional()).isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("rebuild for instrument fires only for changed fields")
    void rebuildForInstrumentFiresOnlyForChangedFields() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        resolver.effective(1); // warm cache

        List<GroupableField<?>> firedFields = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldV, newV, source) -> firedFields.add(field));

        // No tier change → rebuild should fire nothing
        resolver.rebuildForInstrument(1, ChangeSource.REST);
        assertThat(firedFields).isEmpty();

        // Add an instrument-level RFQ_QUOTE_WINDOW override → only that field fires
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, Duration.ofSeconds(99), null, null, null, null));
        resolver.rebuildForInstrument(1, ChangeSource.REST);
        assertThat(firedFields).containsExactly(GroupableField.RFQ_QUOTE_WINDOW);
    }

    @Test
    @DisplayName("rebuild for group fires for all instruments in group")
    void rebuildForGroupFiresForAllInstrumentsInGroup() {
        groupService.createGroup(new NewGroupRequest(
                "G1", "G1", null, Duration.ofSeconds(30), null, null, null, null),
                OPERATOR, "create");
        groupService.applyAssignment(1, null, "G1");
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "G1", null, null, null, null, null, null));
        resolver.effective(1); // warm

        List<Integer> fired = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldV, newV, source) -> {
            if (field == GroupableField.RFQ_QUOTE_WINDOW) {
                fired.add(id);
            }
        });

        groupService.updateGroup("G1", new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.set(Duration.ofSeconds(60)),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "bump");
        resolver.rebuildForGroup("G1", ChangeSource.REST);

        assertThat(fired).containsExactly(1);
        assertThat(resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW))
                .isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    @DisplayName("rebuild for group does not fire for instrument with own override")
    void rebuildForGroupDoesNotFireForInstrumentWithOwnOverride() {
        groupService.createGroup(new NewGroupRequest(
                "G1", "G1", null, Duration.ofSeconds(30), null, null, null, null),
                OPERATOR, "create");
        groupService.applyAssignment(1, null, "G1");
        // Instrument has its OWN override that masks the group value
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "G1", null, Duration.ofSeconds(45), null, null, null, null));
        resolver.effective(1);

        List<GroupableField<?>> fired = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldV, newV, source) -> fired.add(field));

        // Update the group's window — the instrument's effective value
        // is still 45s (its own override wins) so no event fires.
        groupService.updateGroup("G1", new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.set(Duration.ofSeconds(60)),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "bump");
        resolver.rebuildForGroup("G1", ChangeSource.REST);

        assertThat(fired).isEmpty();
        assertThat(resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW))
                .isEqualTo(Duration.ofSeconds(45));
    }

    @Test
    @DisplayName("rebuild all rebuilds every cached entry")
    void rebuildAllRebuildsEveryCachedEntry() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        resolver.effective(1);
        resolver.rebuildAll(ChangeSource.REST);
        assertThat(resolver.effective(1).groupId()).isEqualTo("DEFAULT");
    }

    @Test
    @DisplayName("evict removes cache entry")
    void evictRemovesCacheEntry() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        resolver.effective(1);
        resolver.evict(1);
        // Re-warm — should hit cold path and rebuild
        InstrumentEffectiveConfig ec = resolver.effective(1);
        assertThat(ec).isNotNull();
    }

    @Test
    @DisplayName("listener throws does not prevent other listeners")
    void listenerThrowsDoesNotPreventOtherListeners() {
        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, null, null, null, null, null));
        resolver.effective(1);

        resolver.onEffectiveConfigChanged((id, f, o, n, s) -> {
            throw new RuntimeException("boom");
        });
        List<GroupableField<?>> fired = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, f, o, n, s) -> fired.add(f));

        overridesA.set(new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "DEFAULT", null, Duration.ofSeconds(99), null, null, null, null));
        resolver.rebuildForInstrument(1, ChangeSource.REST);

        assertThat(fired).containsExactly(GroupableField.RFQ_QUOTE_WINDOW);
    }
}
