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
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0311 (RQ-11): the RFQ dealers-per-request bounds as group-able fields: their resolution
/// instrument → group → venue, their change events, and the checks every instrument and group
/// change must pass.
@Tag("unit")
class RfqDealerBoundsCheckTest {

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
    @SuppressWarnings("NullAway")
    private InstrumentEffectiveConfigResolver.VenueDefaultsLookup venue;

    @BeforeEach
    void setUp() {
        instruments = new InMemoryInstrumentService();
        groups = new InMemoryInstrumentGroupService();
        instruments.onInstrumentCreated((inst, by) -> groups.applyAssignment(inst.id(), null, inst.groupId()));
        instruments.onInstrumentUpdated((prev, curr, by) ->
                groups.applyAssignment(curr.id(), prev.groupId(), curr.groupId()));
        wire(venue(2, 8, RfqWindowType.TIMER));
    }

    private void wire(final InstrumentEffectiveConfigResolver.VenueDefaultsLookup venueArg) {
        venue = venueArg;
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

    private static InstrumentEffectiveConfigResolver.VenueDefaultsLookup venue(final int min, final int max,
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
            @Override public int rfqDealersPerRequestMin() { return min; }
            @Override public int rfqDealersPerRequestMax() { return max; }
        };
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static NewInstrumentRequest instrument(final int id, final String symbol, final @Nullable String group,
                                                   final @Nullable Integer min, final @Nullable Integer max) {
        InstrumentConfigOverrides overrides = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, min, max);
        return new NewInstrumentRequest(id, symbol, 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L, 0L, false, null, 0,
                0L, group, null, overrides);
    }

    private static NewGroupRequest group(final String id, final @Nullable RfqWindowType type,
                                         final @Nullable Integer min, final @Nullable Integer max) {
        return new NewGroupRequest(id, id, null, null, null, null, null, null, type, null, null, null, null, min, max);
    }

    private static InstrumentUpdate update(final @Nullable String groupId, final @Nullable TradingMode mode,
                                           final FieldOverride<RfqWindowType> type,
                                           final FieldOverride<Integer> min, final FieldOverride<Integer> max) {
        return new InstrumentUpdate(null, null, null, null, null, mode, null, null, null, null, null, null, groupId,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), type, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), min, max);
    }

    private static GroupUpdate groupUpdate(final FieldOverride<RfqWindowType> type,
                                           final FieldOverride<Integer> min, final FieldOverride<Integer> max) {
        return new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), type, FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), min, max);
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
    void resolvesEachBoundInstrumentThenGroupThenVenue() throws Exception {
        join(groups.createGroup(group("G", null, 3, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "VENUE", null, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(2, "GROUP", "G", null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(3, "INST", "G", null, 5), OPERATOR, REASON));

        InstrumentEffectiveConfig venueTier = resolver.effective(1);
        assertThat(venueTier.rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(venueTier.rfqDealersPerRequestMax()).isEqualTo(8);
        assertThat(venueTier.sourceTier().get(GroupableField.RFQ_DEALERS_PER_REQUEST_MIN))
                .isEqualTo(ResolutionTier.VENUE);

        InstrumentEffectiveConfig groupTier = resolver.effective(2);
        assertThat(groupTier.rfqDealersPerRequestMin()).isEqualTo(3);
        assertThat(groupTier.rfqDealersPerRequestMax()).isEqualTo(8);
        assertThat(groupTier.sourceTier().get(GroupableField.RFQ_DEALERS_PER_REQUEST_MIN))
                .isEqualTo(ResolutionTier.GROUP);
        assertThat(groupTier.sourceTier().get(GroupableField.RFQ_DEALERS_PER_REQUEST_MAX))
                .isEqualTo(ResolutionTier.VENUE);

        InstrumentEffectiveConfig instTier = resolver.effective(3);
        assertThat(instTier.rfqDealersPerRequestMin()).isEqualTo(3);
        assertThat(instTier.rfqDealersPerRequestMax()).isEqualTo(5);
        assertThat(instTier.sourceTier().get(GroupableField.RFQ_DEALERS_PER_REQUEST_MAX))
                .isEqualTo(ResolutionTier.INSTRUMENT);
        assertThat(resolver.effectiveValue(3, GroupableField.RFQ_DEALERS_PER_REQUEST_MAX)).isEqualTo(5);
        assertThat(resolver.effectiveValue(3, GroupableField.RFQ_DEALERS_PER_REQUEST_MIN)).isEqualTo(3);
    }

    @Test
    void instrumentUpdateKeepsClearsAndSetsTheBoundsAndFiresChanges() throws Exception {
        join(instruments.createInstrument(instrument(1, "A", null, 3, 6), OPERATOR, REASON));
        resolver.effective(1);
        List<String> changes = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldValue, newValue, src) ->
                changes.add(field.name() + ":" + oldValue + "->" + newValue));

        Instrument kept = join(instruments.updateInstrument(1, update(null, TradingMode.BOTH, FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()), OPERATOR, REASON));
        assertThat(kept.configOverrides().rfqDealersPerRequestMin()).isEqualTo(3);
        assertThat(kept.configOverrides().rfqDealersPerRequestMax()).isEqualTo(6);
        assertThat(changes).isEmpty();

        Instrument changed = join(instruments.updateInstrument(1, update(null, null, FieldOverride.keep(),
                FieldOverride.clear(), FieldOverride.set(7)), OPERATOR, REASON));
        assertThat(changed.configOverrides().rfqDealersPerRequestMin()).isNull();
        assertThat(changed.configOverrides().rfqDealersPerRequestMax()).isEqualTo(7);
        assertThat(resolver.effective(1).rfqDealersPerRequestMin()).isEqualTo(2);
        assertThat(changes).containsExactlyInAnyOrder(
                "RFQ_DEALERS_PER_REQUEST_MIN:3->2", "RFQ_DEALERS_PER_REQUEST_MAX:6->7");
    }

    @Test
    void groupUpdateKeepsClearsAndSetsTheBoundsAndFiresChanges() throws Exception {
        join(groups.createGroup(group("G", null, 3, 4), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", "G", null, null), OPERATOR, REASON));
        resolver.effective(1);
        List<String> changes = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldValue, newValue, src) ->
                changes.add(field.name() + ":" + oldValue + "->" + newValue));

        var post = join(groups.updateGroup("G", groupUpdate(FieldOverride.keep(), FieldOverride.clear(),
                FieldOverride.set(9)), OPERATOR, REASON));
        assertThat(post.rfqDealersPerRequestMin()).isNull();
        assertThat(post.rfqDealersPerRequestMax()).isEqualTo(9);
        assertThat(changes).containsExactlyInAnyOrder(
                "RFQ_DEALERS_PER_REQUEST_MIN:3->2", "RFQ_DEALERS_PER_REQUEST_MAX:4->9");
        assertThat(groups.findGroup("G").orElseThrow().rfqDealersPerRequestMax()).isEqualTo(9);
    }

    // ------------------------------------------------------------------
    // Checks: instrument create and update
    // ------------------------------------------------------------------

    @Test
    void instrumentCreateRefusesABoundBelowOne() {
        assertRefused(instruments.createInstrument(instrument(1, "A", null, 0, null), OPERATOR, REASON),
                "rfqDealersPerRequestMin must be 1 or more: 0");
        assertRefused(instruments.createInstrument(instrument(1, "A", null, null, -1), OPERATOR, REASON),
                "rfqDealersPerRequestMax must be 1 or more: -1");
        assertThat(instruments.findInstrument(1)).isEmpty();
    }

    @Test
    void instrumentCreateRefusesAMinAboveItsMaxAcrossTiers() throws Exception {
        join(groups.createGroup(group("G", null, null, 3), OPERATOR, REASON));
        assertRefused(instruments.createInstrument(instrument(1, "A", "G", 4, null), OPERATOR, REASON),
                "Instrument 1 (A): rfq dealers-per-request min 4 is above its max 3");
    }

    @Test
    void instrumentCreateRefusesAMaxAboveMaxDealers() {
        assertRefused(instruments.createInstrument(instrument(1, "A", null, null, 11), OPERATOR, REASON),
                "Instrument 1 (A): rfq dealers-per-request max 11 is above market.rfq.max-dealers (10)");
    }

    @Test
    void instrumentCreateRefusesAMinAboveOneUnderAGroupsFirstResponseWindow() throws Exception {
        join(groups.createGroup(group("FR", RfqWindowType.FIRST_RESPONSE, 1, null), OPERATOR, REASON));
        assertRefused(instruments.createInstrument(instrument(1, "A", "FR", 2, null), OPERATOR, REASON),
                "Instrument 1 (A): rfq dealers-per-request min 2 with a FIRST_RESPONSE window: "
                        + "Rule W-4 allows one dealer");
        join(instruments.createInstrument(instrument(1, "A", "FR", null, null), OPERATOR, REASON));
    }

    @Test
    void instrumentUpdateRefusesBoundsItWouldLeave() throws Exception {
        join(instruments.createInstrument(instrument(1, "A", null, null, null), OPERATOR, REASON));
        assertRefused(instruments.updateInstrument(1, update(null, null, FieldOverride.keep(),
                FieldOverride.set(9), FieldOverride.keep()), OPERATOR, REASON),
                "Instrument 1 (A): rfq dealers-per-request min 9 is above its max 8");
        assertRefused(instruments.updateInstrument(1, update(null, null, FieldOverride.keep(),
                FieldOverride.set(0), FieldOverride.keep()), OPERATOR, REASON),
                "rfqDealersPerRequestMin must be 1 or more: 0");
        assertThat(instruments.findInstrument(1).orElseThrow().configOverrides().rfqDealersPerRequestMin())
                .isNull();
    }

    @Test
    void instrumentUpdateRefusesAWindowTypeChangeToFirstResponseOverAMinAboveOne() throws Exception {
        // The venue's min is 2, so a FIRST_RESPONSE window would refuse every request.
        join(instruments.createInstrument(instrument(1, "A", null, null, null), OPERATOR, REASON));
        assertRefused(instruments.updateInstrument(1, update(null, null,
                FieldOverride.set(RfqWindowType.FIRST_RESPONSE), FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, REASON), "min 2 with a FIRST_RESPONSE window");
        // With its own min of 1 it is taken.
        join(instruments.updateInstrument(1, update(null, null, FieldOverride.set(RfqWindowType.FIRST_RESPONSE),
                FieldOverride.set(1), FieldOverride.keep()), OPERATOR, REASON));
    }

    @Test
    void instrumentUpdateRefusesAGroupChangeThatBreaksTheBounds() throws Exception {
        join(groups.createGroup(group("SMALL", null, null, 2), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", null, 3, null), OPERATOR, REASON));
        assertRefused(instruments.updateInstrument(1, update("SMALL", null, FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()), OPERATOR, REASON),
                "Instrument 1 (A): rfq dealers-per-request min 3 is above its max 2");
        assertThat(instruments.findInstrument(1).orElseThrow().groupId()).isEqualTo("DEFAULT");
    }

    @Test
    void instrumentUpdateChecksATradingModeChangeToo() throws Exception {
        // Seeded past the check (as start-up seeding is), then any change is checked.
        instruments.applyInstrumentCreated(InMemoryInstrumentService.buildInstrument(
                instrument(1, "A", null, 9, null), 0L), OPERATOR);
        assertRefused(instruments.updateInstrument(1, update(null, TradingMode.ORDER, FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()), OPERATOR, REASON), "min 9 is above its max 8");
    }

    // ------------------------------------------------------------------
    // Checks: group create, update and delete
    // ------------------------------------------------------------------

    @Test
    void groupCreateRefusesABoundBelowOne() {
        assertRefused(groups.createGroup(group("G", null, 0, null), OPERATOR, REASON),
                "rfq dealers-per-request min must be 1 or more; got 0");
        assertRefused(groups.createGroup(group("G", null, null, 0), OPERATOR, REASON),
                "rfq dealers-per-request max must be 1 or more; got 0");
    }

    @Test
    void groupCreateChecksTheInstrumentsThatAlreadyNameIt() throws Exception {
        join(instruments.createInstrument(instrument(1, "A", "LATER", null, null), OPERATOR, REASON));
        assertRefused(groups.createGroup(group("LATER", null, null, 1), OPERATOR, REASON),
                "Instrument 1 (A): rfq dealers-per-request min 2 is above its max 1");
        assertThat(groups.findGroup("LATER")).isEmpty();
    }

    @Test
    void groupUpdateRefusesBoundsItWouldLeaveOnAnyOfItsInstruments() throws Exception {
        join(groups.createGroup(group("G", null, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", "G", null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(2, "B", "G", 5, null), OPERATOR, REASON));

        assertRefused(groups.updateGroup("G", groupUpdate(FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(4)), OPERATOR, REASON),
                "Instrument 2 (B): rfq dealers-per-request min 5 is above its max 4");
        assertRefused(groups.updateGroup("G", groupUpdate(FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(MAX_DEALERS + 1)), OPERATOR, REASON),
                "is above market.rfq.max-dealers (10)");
        assertRefused(groups.updateGroup("G", groupUpdate(FieldOverride.set(RfqWindowType.FIRST_RESPONSE),
                FieldOverride.keep(), FieldOverride.keep()), OPERATOR, REASON),
                "with a FIRST_RESPONSE window: Rule W-4 allows one dealer");
        assertThat(groups.findGroup("G").orElseThrow().rfqDealersPerRequestMax()).isNull();

        join(groups.updateGroup("G", groupUpdate(FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(5)), OPERATOR, REASON));
        assertThat(resolver.effective(1).rfqDealersPerRequestMax()).isEqualTo(5);
    }

    @Test
    void groupDeleteChecksWhatItsInstrumentsWouldFallBackTo() throws Exception {
        join(groups.createGroup(group("G", null, null, 4), OPERATOR, REASON));
        assertThat(check.checkGroup("G", null)).isNull();
        join(groups.deleteGroup("G", OPERATOR, REASON));
        assertThat(groups.findGroup("G")).isEmpty();
    }

    @Test
    void groupDeleteIsRefusedWhenAnInstrumentWouldBreakItsBoundsOnTheVenueTier() throws Exception {
        // Under a FIRST_RESPONSE venue window, an instrument's min of 3 holds only through its group's TIMER.
        wire(venue(1, 8, RfqWindowType.FIRST_RESPONSE));
        join(groups.createGroup(group("TIMER", RfqWindowType.TIMER, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "A", "TIMER", 3, null), OPERATOR, REASON));
        assertRefused(groups.deleteGroup("TIMER", OPERATOR, REASON),
                "Instrument 1 (A): rfq dealers-per-request min 3 with a FIRST_RESPONSE window");
        assertThat(groups.findGroup("TIMER")).isPresent();
    }

    // ------------------------------------------------------------------
    // Start-up
    // ------------------------------------------------------------------

    @Test
    void checkAllListsEveryInstrumentsProblemInIdOrder() throws Exception {
        instruments.applyInstrumentCreated(InMemoryInstrumentService.buildInstrument(
                instrument(3, "C", null, null, 20), 0L), OPERATOR);
        instruments.applyInstrumentCreated(InMemoryInstrumentService.buildInstrument(
                instrument(1, "A", null, 9, null), 0L), OPERATOR);
        join(instruments.createInstrument(instrument(2, "B", null, null, null), OPERATOR, REASON));

        assertThat(check.checkAll()).containsExactly(
                "Instrument 1 (A): rfq dealers-per-request min 9 is above its max 8",
                "Instrument 3 (C): rfq dealers-per-request max 20 is above market.rfq.max-dealers (10)");
        assertThat(RfqDealerBoundsCheck.problems(instruments.allInstruments(), groups.catalog(), venue,
                MAX_DEALERS)).isEqualTo(check.checkAll());
        assertThat(check.maxDealers()).isEqualTo(MAX_DEALERS);
    }

    @Test
    void venueBoundsAreCheckedToo() throws Exception {
        wire(venue(1, 64, RfqWindowType.TIMER));
        assertRefused(instruments.createInstrument(instrument(1, "A", null, null, null), OPERATOR, REASON),
                "max 64 is above market.rfq.max-dealers (10)");
        wire(venue(0, 8, RfqWindowType.TIMER));
        assertRefused(instruments.createInstrument(instrument(1, "A", null, null, null), OPERATOR, REASON),
                "rfq dealers-per-request min must be 1 or more: 0");
    }

    @Test
    void withoutACheckOnlyTheFieldRangesAreRefused() throws Exception {
        InMemoryInstrumentService bare = new InMemoryInstrumentService();
        join(bare.createInstrument(instrument(1, "A", null, 9, 2), OPERATOR, REASON));
        assertRefused(bare.createInstrument(instrument(2, "B", null, 0, null), OPERATOR, REASON),
                "must be 1 or more");
    }
}
