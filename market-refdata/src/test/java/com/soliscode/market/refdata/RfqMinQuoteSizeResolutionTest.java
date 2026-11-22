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

/// T-0358: the RFQ minimum quote size as a group-able field: its resolution instrument → group → venue,
/// its source tier, the services keeping, clearing and setting it, and its change events.
@Tag("unit")
class RfqMinQuoteSizeResolutionTest {

    private static final Principal OPERATOR =
            new Principal("op", Set.of(ConfigRole.VENUE_OPERATOR.name()), "test");
    private static final String REASON = "test";

    private final InMemoryInstrumentService instruments = new InMemoryInstrumentService();
    private final InMemoryInstrumentGroupService groups = new InMemoryInstrumentGroupService();
    @SuppressWarnings("NullAway")
    private InstrumentEffectiveConfigResolver resolver;

    @BeforeEach
    void setUp() {
        instruments.onInstrumentCreated((inst, by) -> groups.applyAssignment(inst.id(), null, inst.groupId()));
        instruments.onInstrumentUpdated((prev, curr, by) ->
                groups.applyAssignment(curr.id(), prev.groupId(), curr.groupId()));
        resolver = new InstrumentEffectiveConfigResolver(
                id -> instruments.findInstrument(id)
                        .map(InstrumentEffectiveConfigResolver.InstrumentOverrides::of).orElse(null),
                groups.catalog(), venue(10L));
        groups.onGroupUpdated((prev, curr, by, src) -> resolver.rebuildForGroup(curr.groupId(), src));
        instruments.onInstrumentUpdated((prev, curr, by) ->
                resolver.rebuildForInstrument(curr.id(), ChangeSource.REST));
    }

    private static InstrumentEffectiveConfigResolver.VenueDefaultsLookup venue(final long minimum) {
        return new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
            @Override public @Nullable String tradingScheduleJson() { return null; }
            @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(15); }
            @Override public Set<String> rfqDealers() { return Set.of(); }
            @Override public @Nullable String priceBandJson() { return null; }
            @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
            @Override public Set<TradingMode> sessionTypeEligibility() { return Set.of(TradingMode.values()); }
            @Override public RfqWindowType rfqQuoteWindowType() { return RfqWindowType.TIMER; }
            @Override public int rfqMinDealers() { return 1; }
            @Override public long rfqMinQuoteSize() { return minimum; }
        };
    }

    private static NewInstrumentRequest instrument(final int id, final @Nullable String group,
                                                   final @Nullable Long minimum) {
        InstrumentConfigOverrides overrides = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, minimum);
        return new NewInstrumentRequest(id, "I" + id, 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L, 0L, false, null, 0,
                0L, group, null, overrides);
    }

    private static NewGroupRequest group(final String id, final @Nullable Long minimum) {
        return new NewGroupRequest(id, id, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, minimum);
    }

    private static InstrumentUpdate update(final FieldOverride<Long> minimum) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), minimum);
    }

    private static GroupUpdate groupUpdate(final FieldOverride<Long> minimum) {
        return new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), minimum);
    }

    private static <T> T join(final CompletableFuture<T> future) throws Exception {
        return future.get();
    }

    @Test
    @DisplayName("resolves instrument then group then venue")
    void resolvesInstrumentThenGroupThenVenue() throws Exception {
        join(groups.createGroup(group("G", 200L), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(2, "G", null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(3, "G", 0L), OPERATOR, REASON));

        InstrumentEffectiveConfig venueTier = resolver.effective(1);
        assertThat(venueTier.rfqMinQuoteSize()).isEqualTo(10L);
        assertThat(venueTier.sourceTier().get(GroupableField.RFQ_MIN_QUOTE_SIZE))
                .isEqualTo(ResolutionTier.VENUE);
        InstrumentEffectiveConfig groupTier = resolver.effective(2);
        assertThat(groupTier.rfqMinQuoteSize()).isEqualTo(200L);
        assertThat(groupTier.sourceTier().get(GroupableField.RFQ_MIN_QUOTE_SIZE))
                .isEqualTo(ResolutionTier.GROUP);
        assertThat(resolver.effectiveValue(3, GroupableField.RFQ_MIN_QUOTE_SIZE)).as("0 at the instrument")
                .isEqualTo(0L);
        assertThat(resolver.effective(3).sourceTier().get(GroupableField.RFQ_MIN_QUOTE_SIZE))
                .isEqualTo(ResolutionTier.INSTRUMENT);
    }

    @Test
    @DisplayName("the default venue tier has no minimum")
    void theDefaultVenueTierHasNoMinimum() {
        InstrumentEffectiveConfigResolver.VenueDefaultsLookup bare =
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
        assertThat(bare.rfqMinQuoteSize()).isZero();
    }

    @Test
    @DisplayName("an instrument update keeps clears and sets the minimum and fires changes")
    void instrumentUpdateKeepsClearsAndSetsTheMinimumAndFiresChanges() throws Exception {
        join(instruments.createInstrument(instrument(1, null, 50L), OPERATOR, REASON));
        resolver.effective(1);
        List<String> changes = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldValue, newValue, src) ->
                changes.add(field.name() + ":" + oldValue + "->" + newValue));

        Instrument kept = join(instruments.updateInstrument(1, new InstrumentUpdate(5L, null, null, null, null, null,
                null, null, null, null, null, null, null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep()), OPERATOR, REASON));
        assertThat(kept.configOverrides().rfqMinQuoteSize()).isEqualTo(50L);
        assertThat(changes).isEmpty();

        Instrument cleared = join(instruments.updateInstrument(1, update(FieldOverride.clear()), OPERATOR, REASON));
        assertThat(cleared.configOverrides().rfqMinQuoteSize()).isNull();
        assertThat(resolver.effective(1).rfqMinQuoteSize()).as("the venue's").isEqualTo(10L);

        join(instruments.updateInstrument(1, update(FieldOverride.set(75L)), OPERATOR, REASON));
        assertThat(resolver.effective(1).rfqMinQuoteSize()).isEqualTo(75L);
        assertThat(changes).containsExactly("RFQ_MIN_QUOTE_SIZE:50->10", "RFQ_MIN_QUOTE_SIZE:10->75");
    }

    @Test
    @DisplayName("a group update keeps clears and sets the minimum and fires changes")
    void groupUpdateKeepsClearsAndSetsTheMinimumAndFiresChanges() throws Exception {
        join(groups.createGroup(group("G", 300L), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "G", null), OPERATOR, REASON));
        resolver.effective(1);
        List<String> changes = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldValue, newValue, src) ->
                changes.add(field.name() + ":" + oldValue + "->" + newValue));

        var kept = join(groups.updateGroup("G", new GroupUpdate("Renamed", FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep()), OPERATOR,
                REASON));
        assertThat(kept.rfqMinQuoteSize()).isEqualTo(300L);
        var cleared = join(groups.updateGroup("G", groupUpdate(FieldOverride.clear()), OPERATOR, REASON));
        assertThat(cleared.rfqMinQuoteSize()).isNull();
        var set = join(groups.updateGroup("G", groupUpdate(FieldOverride.set(400L)), OPERATOR, REASON));
        assertThat(set.rfqMinQuoteSize()).isEqualTo(400L);
        assertThat(changes).containsExactly("RFQ_MIN_QUOTE_SIZE:300->10", "RFQ_MIN_QUOTE_SIZE:10->400");
    }

    @Test
    @DisplayName("both services refuse a negative minimum on create and update")
    void bothServicesRefuseANegativeMinimum() throws Exception {
        assertThat(groups.validateCreateGroup(group("N", -1L), OPERATOR, REASON))
                .hasMessageContaining("RFQ minimum quote size must be 0 or more; got -1");
        join(groups.createGroup(group("G", 5L), OPERATOR, REASON));
        assertThat(groups.validateUpdateGroup("G", groupUpdate(FieldOverride.set(-2L)), OPERATOR, REASON))
                .hasMessageContaining("got -2");
        assertThat(groups.validateUpdateGroup("G", groupUpdate(FieldOverride.set(0L)), OPERATOR, REASON))
                .as("0, none, is taken").isNull();

        assertThat(instruments.validateCreateInstrument(instrument(1, null, -3L), OPERATOR, REASON))
                .hasMessageContaining("rfqMinQuoteSize must be 0 or more: -3");
        join(instruments.createInstrument(instrument(2, null, 0L), OPERATOR, REASON));
        assertThat(instruments.validateUpdateInstrument(2, update(FieldOverride.set(-4L)), OPERATOR, REASON))
                .hasMessageContaining("rfqMinQuoteSize must be 0 or more: -4");
    }
}
