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
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0361: the RFQ quote life as a group-able field: its resolution instrument → group → venue, its source
/// tier, the services keeping, clearing and setting it, and its change events.
@Tag("unit")
class RfqQuoteLifeResolutionTest {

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
                groups.catalog(), venue(RfqQuoteLife.END_AT_CLOSE));
        groups.onGroupUpdated((prev, curr, by, src) -> resolver.rebuildForGroup(curr.groupId(), src));
        instruments.onInstrumentUpdated((prev, curr, by) ->
                resolver.rebuildForInstrument(curr.id(), ChangeSource.REST));
    }

    private static InstrumentEffectiveConfigResolver.VenueDefaultsLookup venue(final RfqQuoteLife life) {
        return new InstrumentEffectiveConfigResolver.VenueDefaultsLookup() {
            @Override public @Nullable String tradingScheduleJson() { return null; }
            @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(15); }
            @Override public Set<String> rfqDealers() { return Set.of(); }
            @Override public @Nullable String priceBandJson() { return null; }
            @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
            @Override public Set<TradingMode> sessionTypeEligibility() { return Set.of(TradingMode.values()); }
            @Override public RfqWindowType rfqQuoteWindowType() { return RfqWindowType.TIMER; }
            @Override public int rfqMinDealers() { return 1; }
            @Override public RfqQuoteLife rfqQuoteLife() { return life; }
        };
    }

    private static NewInstrumentRequest instrument(final int id, final @Nullable String group,
                                                   final @Nullable RfqQuoteLife life) {
        InstrumentConfigOverrides overrides = new InstrumentConfigOverrides(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, life);
        return new NewInstrumentRequest(id, "I" + id, 100L, 0L, 0L, 1L, 0L, TradingMode.RFQ, 1L, 0L, false, null, 0,
                0L, group, null, overrides);
    }

    private static NewGroupRequest group(final String id, final @Nullable RfqQuoteLife life) {
        return new NewGroupRequest(id, id, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, life);
    }

    private static InstrumentUpdate update(final FieldOverride<RfqQuoteLife> life) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), life);
    }

    private static GroupUpdate groupUpdate(final FieldOverride<RfqQuoteLife> life) {
        return new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), life);
    }

    private static <T> T join(final CompletableFuture<T> future) throws Exception {
        return future.get();
    }

    @Test
    void resolvesInstrumentThenGroupThenVenue() throws Exception {
        join(groups.createGroup(group("G", RfqQuoteLife.PAST_CLOSE), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, null, null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(2, "G", null), OPERATOR, REASON));
        join(groups.createGroup(group("H", null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(3, "H", RfqQuoteLife.PAST_CLOSE), OPERATOR, REASON));

        InstrumentEffectiveConfig venueTier = resolver.effective(1);
        assertThat(venueTier.rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
        assertThat(venueTier.sourceTier().get(GroupableField.RFQ_QUOTE_LIFE)).isEqualTo(ResolutionTier.VENUE);
        InstrumentEffectiveConfig groupTier = resolver.effective(2);
        assertThat(groupTier.rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        assertThat(groupTier.sourceTier().get(GroupableField.RFQ_QUOTE_LIFE)).isEqualTo(ResolutionTier.GROUP);
        assertThat(resolver.effectiveValue(3, GroupableField.RFQ_QUOTE_LIFE)).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        assertThat(resolver.effective(3).sourceTier().get(GroupableField.RFQ_QUOTE_LIFE))
                .isEqualTo(ResolutionTier.INSTRUMENT);
    }

    @Test
    void theDefaultVenueTierIsPastClose() {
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
        assertThat(bare.rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
    }

    @Test
    void instrumentUpdateKeepsClearsAndSetsTheQuoteLifeAndFiresChanges() throws Exception {
        join(instruments.createInstrument(instrument(1, null, RfqQuoteLife.PAST_CLOSE), OPERATOR, REASON));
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
                FieldOverride.keep(), FieldOverride.keep()), OPERATOR, REASON));
        assertThat(kept.configOverrides().rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        assertThat(changes).isEmpty();

        Instrument cleared = join(instruments.updateInstrument(1, update(FieldOverride.clear()), OPERATOR, REASON));
        assertThat(cleared.configOverrides().rfqQuoteLife()).isNull();
        assertThat(resolver.effective(1).rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);

        join(instruments.updateInstrument(1, update(FieldOverride.set(RfqQuoteLife.PAST_CLOSE)), OPERATOR, REASON));
        assertThat(resolver.effective(1).rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        assertThat(changes).containsExactly("RFQ_QUOTE_LIFE:PAST_CLOSE->END_AT_CLOSE",
                "RFQ_QUOTE_LIFE:END_AT_CLOSE->PAST_CLOSE");
    }

    @Test
    void groupUpdateKeepsClearsAndSetsTheQuoteLifeAndFiresChanges() throws Exception {
        join(groups.createGroup(group("G", null), OPERATOR, REASON));
        join(instruments.createInstrument(instrument(1, "G", null), OPERATOR, REASON));
        resolver.effective(1);
        List<String> changes = new ArrayList<>();
        resolver.onEffectiveConfigChanged((id, field, oldValue, newValue, src) ->
                changes.add(field.name() + ":" + oldValue + "->" + newValue));

        var set = join(groups.updateGroup("G", groupUpdate(FieldOverride.set(RfqQuoteLife.PAST_CLOSE)), OPERATOR,
                REASON));
        assertThat(set.rfqQuoteLife()).isEqualTo(RfqQuoteLife.PAST_CLOSE);
        var cleared = join(groups.updateGroup("G", groupUpdate(FieldOverride.clear()), OPERATOR, REASON));
        assertThat(cleared.rfqQuoteLife()).isNull();
        assertThat(changes).containsExactly("RFQ_QUOTE_LIFE:END_AT_CLOSE->PAST_CLOSE",
                "RFQ_QUOTE_LIFE:PAST_CLOSE->END_AT_CLOSE");
    }
}
