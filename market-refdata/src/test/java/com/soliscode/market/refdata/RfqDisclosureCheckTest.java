/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentEffectiveConfig;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.ResolutionTier;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0313 (RQ-13): the RFQ disclosure model and anonymous minimum as group-able fields: their
/// resolution instrument → group → venue, their change events, and the checks every instrument and
/// group change must pass.
@Tag("unit")
class RfqDisclosureCheckTest {

    private static final Principal OPERATOR =
            new Principal("op", Set.of(ConfigRole.VENUE_OPERATOR.name()), "test");
    private static final String REASON = "test";
    private static final int MAX_DEALERS = 10;

    @SuppressWarnings("NullAway")
    private InMemoryInstrumentService instruments;
    @SuppressWarnings("NullAway")
    private InMemoryInstrumentGroupService groups;
    @SuppressWarnings("NullAway")
    private InstrumentEffectiveConfigResolver resolver;
    @SuppressWarnings("NullAway")
    private RfqDealerBoundsCheck check;

    @BeforeEach
    void setUp() {
        instruments = new InMemoryInstrumentService();
        groups = new InMemoryInstrumentGroupService();
        instruments.onInstrumentCreated((inst, by) -> groups.applyAssignment(inst.id(), null, inst.groupId()));
        instruments.onInstrumentUpdated((prev, curr, by) ->
                groups.applyAssignment(curr.id(), prev.groupId(), curr.groupId()));
        wire(venue(RfqDisclosure.ANONYMOUS, 2, RfqWindowType.TIMER));
    }

    private void wire(final InstrumentEffectiveConfigResolver.VenueDefaultsLookup venue) {
        resolver = new InstrumentEffectiveConfigResolver(
                id -> instruments.findInstrument(id)
                        .map(InstrumentEffectiveConfigResolver.InstrumentOverrides::of).orElse(null),
                groups.catalog(), venue);
        groups.onGroupUpdated((prev, curr, by, src) -> resolver.rebuildForGroup(curr.groupId(), src));
        instruments.onInstrumentUpdated((prev, curr, by) ->
                resolver.rebuildForInstrument(curr.id(), ChangeSource.REST));
        check = new RfqDealerBoundsCheck(instruments::allInstruments, groups.catalog(), resolver.venueDefaults(),
                MAX_DEALERS);
        instruments.setRfqDealerBoundsCheck(check);
        groups.setRfqDealerBoundsCheck(check);
    }

    private static InstrumentEffectiveConfigResolver.VenueDefaultsLookup venue(final RfqDisclosure model,
                                                                              final int anonymousMin,
                                                                              final RfqWindowType type) {
        return new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
            @Override public @Nullable String tradingScheduleJson() { return null; }
            @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(15); }
            @Override public Set<String> rfqDealers() { return Set.of(); }
            @Override public @Nullable String priceBandJson() { return null; }
            @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
            @Override public Set<TradingMode> sessionTypeEligibility() { return Set.of(TradingMode.values()); }
            @Override public RfqWindowType rfqQuoteWindowType() { return type; }
            @Override public int rfqMinDealers() { return 1; }
            @Override public int rfqDealersPerRequestMax() { return 8; }
            @Override public RfqDisclosure rfqDisclosure() { return model; }
            @Override public int rfqAnonymousMinDealers() { return anonymousMin; }
        };
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static NewInstrumentRequest instrument(final int id, final String symbol, final @Nullable String group,
                                                   final @Nullable RfqDisclosure model,
                                                   final @Nullable Integer anonymousMin) {
        InstrumentConfigOverrides overrides = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, model, anonymousMin);
        return new NewInstrumentRequest(id, symbol, 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L, 0L, false, null, 0,
                0L, group, null, overrides);
    }

    private static NewGroupRequest group(final String id, final @Nullable RfqWindowType type,
                                         final @Nullable RfqDisclosure model, final @Nullable Integer anonymousMin) {
        return new NewGroupRequest(id, id, null, null, null, null, null, null, type, null, null, null, null, null,
                null, model, anonymousMin);
    }

    private static InstrumentUpdate update(final @Nullable String groupId, final FieldOverride<RfqWindowType> type,
                                           final FieldOverride<RfqDisclosure> model,
                                           final FieldOverride<Integer> anonymousMin) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, groupId,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), type, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), model, anonymousMin);
    }

    private static GroupUpdate groupUpdate(final FieldOverride<RfqWindowType> type,
                                           final FieldOverride<RfqDisclosure> model,
                                           final FieldOverride<Integer> anonymousMin) {
        return new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), type, FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), model, anonymousMin);
    }

    private static <T> T join(final CompletableFuture<T> future) throws Exception {
        return future.get();
    }

    private static void assertRefused(final CompletableFuture<?> future, final String message) {
        assertThatThrownBy(future::get).isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    // ------------------------------------------------------------------
    // Resolution and change events
    // ------------------------------------------------------------------

    @Test
    void resolvesEachFieldInstrumentThenGroupThenVenue() throws Exception {
        join(groups.createGroup(group("G", null, RfqDisclosure.POST_TRADE, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "VENUE", null, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(2, "GROUP", "G", null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(3, "INST", "G", RfqDisclosure.FULL_DISCLOSURE, 4),
                OPERATOR, REASON));

        InstrumentEffectiveConfig venueTier = resolver.effective(1);
        assertThat(venueTier.rfqDisclosure()).isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(venueTier.rfqAnonymousMinDealers()).isEqualTo(2);
        assertThat(venueTier.sourceTier().get(GroupableField.RFQ_DISCLOSURE)).isEqualTo(ResolutionTier.VENUE);

        InstrumentEffectiveConfig groupTier = resolver.effective(2);
        assertThat(groupTier.rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(groupTier.rfqAnonymousMinDealers()).isEqualTo(2);
        assertThat(groupTier.sourceTier().get(GroupableField.RFQ_DISCLOSURE)).isEqualTo(ResolutionTier.GROUP);
        assertThat(groupTier.sourceTier().get(GroupableField.RFQ_ANONYMOUS_MIN_DEALERS))
                .isEqualTo(ResolutionTier.VENUE);

        InstrumentEffectiveConfig instTier = resolver.effective(3);
        assertThat(instTier.rfqDisclosure()).isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(instTier.rfqAnonymousMinDealers()).isEqualTo(4);
        assertThat(instTier.sourceTier().get(GroupableField.RFQ_ANONYMOUS_MIN_DEALERS))
                .isEqualTo(ResolutionTier.INSTRUMENT);
        assertThat(resolver.effectiveValue(3, GroupableField.RFQ_DISCLOSURE))
                .isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
        assertThat(resolver.effectiveValue(3, GroupableField.RFQ_ANONYMOUS_MIN_DEALERS)).isEqualTo(4);
    }

    @Test
    void theDefaultVenueTierIsAnonymousWithAMinimumOfOne() {
        InstrumentEffectiveConfigResolver.VenueDefaultsLookup defaults =
                new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
                    @Override public @Nullable String tradingScheduleJson() { return null; }
                    @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(15); }
                    @Override public Set<String> rfqDealers() { return Set.of(); }
                    @Override public @Nullable String priceBandJson() { return null; }
                    @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
                    @Override public Set<TradingMode> sessionTypeEligibility() { return Set.of(); }
                    @Override public RfqWindowType rfqQuoteWindowType() { return RfqWindowType.TIMER; }
                    @Override public int rfqMinDealers() { return 1; }
                };
        assertThat(defaults.rfqDisclosure()).isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(defaults.rfqAnonymousMinDealers()).isEqualTo(1);
    }

    @Test
    void instrumentUpdateKeepsClearsAndSetsTheFieldsAndFiresChanges() throws Exception {
        join(instruments.createInstrument(instrument(1, "A", null, RfqDisclosure.POST_TRADE, 3), OPERATOR, REASON));
        resolver.effective(1);
        List<String> changes = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldValue, newValue, src) ->
                changes.add(field.name() + ":" + oldValue + "->" + newValue));

        Instrument kept = join(instruments.updateInstrument(1, update(null, FieldOverride.set(RfqWindowType.TIMER),
                FieldOverride.keep(), FieldOverride.keep()), OPERATOR, REASON));
        assertThat(kept.configOverrides().rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        assertThat(kept.configOverrides().rfqAnonymousMinDealers()).isEqualTo(3);
        assertThat(changes).isEmpty();

        Instrument changed = join(instruments.updateInstrument(1, update(null, FieldOverride.keep(),
                FieldOverride.clear(), FieldOverride.set(5)), OPERATOR, REASON));
        assertThat(changed.configOverrides().rfqDisclosure()).isNull();
        assertThat(changed.configOverrides().rfqAnonymousMinDealers()).isEqualTo(5);
        assertThat(resolver.effective(1).rfqDisclosure()).isEqualTo(RfqDisclosure.ANONYMOUS);
        assertThat(changes).containsExactlyInAnyOrder(
                "RFQ_DISCLOSURE:POST_TRADE->ANONYMOUS", "RFQ_ANONYMOUS_MIN_DEALERS:3->5");
    }

    @Test
    void groupUpdateKeepsClearsAndSetsTheFieldsAndFiresChanges() throws Exception {
        join(groups.createGroup(group("G", null, RfqDisclosure.FULL_DISCLOSURE, 3), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", "G", null, null), OPERATOR, REASON));
        resolver.effective(1);
        List<String> changes = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldValue, newValue, src) ->
                changes.add(field.name() + ":" + oldValue + "->" + newValue));

        var post = join(groups.updateGroup("G", groupUpdate(FieldOverride.keep(), FieldOverride.clear(),
                FieldOverride.set(6)), OPERATOR, REASON));
        assertThat(post.rfqDisclosure()).isNull();
        assertThat(post.rfqAnonymousMinDealers()).isEqualTo(6);
        assertThat(changes).containsExactlyInAnyOrder(
                "RFQ_DISCLOSURE:FULL_DISCLOSURE->ANONYMOUS", "RFQ_ANONYMOUS_MIN_DEALERS:3->6");
    }

    // ------------------------------------------------------------------
    // Checks: instrument create and update
    // ------------------------------------------------------------------

    @Test
    void instrumentCreateRefusesAMinimumBelowOne() {
        assertRefused(instruments.createInstrument(instrument(1, "A", null, null, 0), OPERATOR, REASON),
                "rfqAnonymizationMinDealers must be 1 or more: 0");
        assertThat(instruments.findInstrument(1)).isEmpty();
    }

    @Test
    void instrumentCreateRefusesAMinimumAboveMaxDealers() {
        assertRefused(instruments.createInstrument(instrument(1, "A", null, null, 11), OPERATOR, REASON),
                "Instrument 1 (A): rfq anonymization min-dealers 11 is above market.rfq.max-dealers (10)");
    }

    @Test
    void instrumentCreateAllowsAMinimumAboveItsDealersPerRequestMax() throws Exception {
        // The maximum bounds only the dealers a request names; an ask-all request can still reach 9.
        join(instruments.createInstrument(instrument(1, "A", null, null, 9), OPERATOR, REASON));
        assertThat(resolver.effective(1).rfqAnonymousMinDealers()).isEqualTo(9);
    }

    @Test
    void instrumentCreateRefusesAnAnonymousMinimumUnderAGroupsFirstResponseWindow() throws Exception {
        join(groups.createGroup(group("FR", RfqWindowType.FIRST_RESPONSE, null, 1), OPERATOR, REASON));
        assertRefused(instruments.createInstrument(instrument(1, "A", "FR", null, 2), OPERATOR, REASON),
                "Instrument 1 (A): rfq anonymization min-dealers 2 for an ANONYMOUS model with a FIRST_RESPONSE "
                        + "window: Rule W-4 allows one dealer");
        // Under another model the minimum doesn't apply, so it is taken.
        join(instruments.createInstrument(instrument(1, "A", "FR", RfqDisclosure.POST_TRADE, 2), OPERATOR, REASON));
    }

    @Test
    void instrumentUpdateRefusesAModelChangeThatExposesAMinimum() throws Exception {
        join(groups.createGroup(group("FR", RfqWindowType.FIRST_RESPONSE, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", "FR", RfqDisclosure.FULL_DISCLOSURE, 3),
                OPERATOR, REASON));
        assertRefused(instruments.updateInstrument(1, update(null, FieldOverride.keep(),
                FieldOverride.set(RfqDisclosure.ANONYMOUS), FieldOverride.keep()), OPERATOR, REASON),
                "min-dealers 3 for an ANONYMOUS model with a FIRST_RESPONSE window");
        assertRefused(instruments.updateInstrument(1, update(null, FieldOverride.keep(),
                FieldOverride.clear(), FieldOverride.keep()), OPERATOR, REASON),
                "min-dealers 3 for an ANONYMOUS model");
        assertThat(instruments.findInstrument(1).orElseThrow().configOverrides().rfqDisclosure())
                .isEqualTo(RfqDisclosure.FULL_DISCLOSURE);
    }

    @Test
    void instrumentUpdateRefusesAWindowOrGroupChangeThatBreaksTheMinimum() throws Exception {
        // The venue's anonymous minimum is 2, under the venue's ANONYMOUS model.
        join(groups.createGroup(group("FR", RfqWindowType.FIRST_RESPONSE, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", null, null, null), OPERATOR, REASON));
        assertRefused(instruments.updateInstrument(1, update(null, FieldOverride.set(RfqWindowType.FIRST_RESPONSE),
                FieldOverride.keep(), FieldOverride.keep()), OPERATOR, REASON),
                "min-dealers 2 for an ANONYMOUS model with a FIRST_RESPONSE window");
        assertRefused(instruments.updateInstrument(1, update("FR", FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep()), OPERATOR, REASON), "min-dealers 2 for an ANONYMOUS model");
        assertRefused(instruments.updateInstrument(1, update(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(0)), OPERATOR, REASON), "rfqAnonymizationMinDealers must be 1 or more: 0");
        // With its own minimum of 1 it is taken.
        join(instruments.updateInstrument(1, update("FR", FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(1)), OPERATOR, REASON));
        assertThat(instruments.findInstrument(1).orElseThrow().groupId()).isEqualTo("FR");
    }

    // ------------------------------------------------------------------
    // Checks: group create, update and delete
    // ------------------------------------------------------------------

    @Test
    void groupCreateRefusesAMinimumBelowOne() {
        assertRefused(groups.createGroup(group("G", null, null, 0), OPERATOR, REASON),
                "rfq anonymization min-dealers must be 1 or more; got 0");
    }

    @Test
    void groupCreateChecksTheInstrumentsThatAlreadyNameIt() throws Exception {
        join(instruments.createInstrument(instrument(1, "A", "LATER", null, null), OPERATOR, REASON));
        assertRefused(groups.createGroup(group("LATER", RfqWindowType.FIRST_RESPONSE, null, null), OPERATOR,
                REASON), "Instrument 1 (A): rfq anonymization min-dealers 2 for an ANONYMOUS model");
        assertThat(groups.findGroup("LATER")).isEmpty();
    }

    @Test
    void groupUpdateRefusesAMinimumItWouldLeaveOnAnyOfItsInstruments() throws Exception {
        join(groups.createGroup(group("G", null, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", "G", null, 1), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(2, "B", "G", null, null), OPERATOR, REASON));

        assertRefused(groups.updateGroup("G", groupUpdate(FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(MAX_DEALERS + 1)), OPERATOR, REASON),
                "Instrument 2 (B): rfq anonymization min-dealers 11 is above market.rfq.max-dealers (10)");
        assertRefused(groups.updateGroup("G", groupUpdate(FieldOverride.set(RfqWindowType.FIRST_RESPONSE),
                FieldOverride.keep(), FieldOverride.keep()), OPERATOR, REASON),
                "Instrument 2 (B): rfq anonymization min-dealers 2 for an ANONYMOUS model");
        assertThat(groups.findGroup("G").orElseThrow().rfqQuoteWindowType()).isNull();

        // Under POST_TRADE the minimum doesn't apply to a FIRST_RESPONSE window.
        join(groups.updateGroup("G", groupUpdate(FieldOverride.set(RfqWindowType.FIRST_RESPONSE),
                FieldOverride.set(RfqDisclosure.POST_TRADE), FieldOverride.keep()), OPERATOR, REASON));
        assertThat(resolver.effective(2).rfqDisclosure()).isEqualTo(RfqDisclosure.POST_TRADE);
        // Then a model change back to ANONYMOUS is checked.
        assertRefused(groups.updateGroup("G", groupUpdate(FieldOverride.keep(),
                FieldOverride.set(RfqDisclosure.ANONYMOUS), FieldOverride.keep()), OPERATOR, REASON),
                "Instrument 2 (B): rfq anonymization min-dealers 2 for an ANONYMOUS model");
    }

    @Test
    void groupDeleteIsRefusedWhenAnInstrumentWouldBreakItsMinimumOnTheVenueTier() throws Exception {
        // Under a FIRST_RESPONSE venue window, the venue's minimum of 2 holds only through the group's model.
        wire(venue(RfqDisclosure.ANONYMOUS, 2, RfqWindowType.FIRST_RESPONSE));
        join(groups.createGroup(group("OPEN", null, RfqDisclosure.FULL_DISCLOSURE, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", "OPEN", null, null), OPERATOR, REASON));
        assertRefused(groups.deleteGroup("OPEN", OPERATOR, REASON),
                "Instrument 1 (A): rfq anonymization min-dealers 2 for an ANONYMOUS model with a FIRST_RESPONSE");
        assertThat(groups.findGroup("OPEN")).isPresent();
    }

    // ------------------------------------------------------------------
    // Start-up
    // ------------------------------------------------------------------

    @Test
    void checkAllListsEveryInstrumentsProblemInIdOrder() throws Exception {
        instruments.applyInstrumentCreated(InMemoryInstrumentService.buildInstrument(
                instrument(3, "C", null, null, 20), 0L), OPERATOR);
        instruments.applyInstrumentCreated(InMemoryInstrumentService.buildInstrument(
                instrument(1, "A", null, null, 0), 0L), OPERATOR);
        join(instruments.createInstrument(instrument(2, "B", null, null, null), OPERATOR, REASON));

        assertThat(check.checkAll()).containsExactly(
                "Instrument 1 (A): rfq anonymization min-dealers must be 1 or more: 0",
                "Instrument 3 (C): rfq anonymization min-dealers 20 is above market.rfq.max-dealers (10)");
    }

    @Test
    void theVenueMinimumIsCheckedToo() {
        wire(venue(RfqDisclosure.POST_TRADE, 11, RfqWindowType.TIMER));
        assertRefused(instruments.createInstrument(instrument(1, "A", null, null, null), OPERATOR, REASON),
                "rfq anonymization min-dealers 11 is above market.rfq.max-dealers (10)");
        wire(venue(RfqDisclosure.ANONYMOUS, 2, RfqWindowType.FIRST_RESPONSE));
        assertRefused(instruments.createInstrument(instrument(1, "A", null, null, null), OPERATOR, REASON),
                "min-dealers 2 for an ANONYMOUS model with a FIRST_RESPONSE window");
    }
}
