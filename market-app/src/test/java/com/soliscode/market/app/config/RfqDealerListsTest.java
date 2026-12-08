/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0304 (Features 033, 039): an RFQ's dealers are the instrument's list, else the database's,
/// else its group's, else every dealer; resolved when each RFQ opens, so a change made at runtime
/// takes effect for the next RFQ.
@Tag("unit")
class RfqDealerListsTest {

    private static final Principal OPERATOR =
            new Principal("op", Set.of(ConfigRole.VENUE_OPERATOR.name()), "test");
    private static final int INSTRUMENT = 1;

    private final InMemoryInstrumentGroupService groups = new InMemoryInstrumentGroupService();
    private final AtomicReference<InstrumentEffectiveConfigResolver.InstrumentOverrides> overrides =
            new AtomicReference<>(overrides(null));
    private final InstrumentEffectiveConfigResolver resolver = new InstrumentEffectiveConfigResolver(
            id -> id == INSTRUMENT ? overrides.get() : null, groups.catalog(), new VenueDefaults());
    private RfqDealerLists lists(final Map<Integer, List<String>> database) {
        return new RfqDealerLists(resolver, database, RfqProperties.NoDealerList.EVERYONE);
    }

    /// ADR 065: an instrument's listed dealers, as the QuoteRequest's entry carries them: their CompIDs.
    private static List<String> compIds(final RfqDealerLists.Dealers dealers) {
        assertThat(dealers.kind()).isEqualTo(RfqInstrumentTerms.LISTED);
        return dealers.compIds();
    }

    private static InstrumentEffectiveConfigResolver.InstrumentOverrides overrides(
            final @Nullable Set<String> dealers) {
        return new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                "G1", null, null, dealers, null, null, null);
    }

    private void groupDealers(final Set<String> dealers) {
        groups.applyAssignment(INSTRUMENT, null, "G1");
        groups.updateGroup("G1", new GroupUpdate(
                null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(dealers),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep()), OPERATOR, "dealers").join();
        resolver.rebuildForGroup("G1", ChangeSource.REST);
    }

    @Test
    @DisplayName("an instrument naming no list is quoted by every dealer")
    void anInstrumentNamingNoListIsQuotedByEveryDealer() {
        groups.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null), OPERATOR, "c");

        assertThat(lists(Map.of()).dealersFor(INSTRUMENT).kind()).isEqualTo(RfqInstrumentTerms.EVERY_DEALER);
    }

    @Test
    @DisplayName("an instrument naming no list is refused when the venue is set to reject")
    void anInstrumentNamingNoListIsRefusedWhenTheVenueIsSetToReject() {
        groups.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null), OPERATOR, "c");
        RfqDealerLists lists =
                new RfqDealerLists(resolver, Map.of(), RfqProperties.NoDealerList.REJECT);

        assertThat(lists.dealersFor(INSTRUMENT).kind()).isEqualTo(RfqInstrumentTerms.NO_LIST);

        // A list named later is used for the next RFQ.
        groupDealers(Set.of("D1"));
        assertThat(compIds(lists.dealersFor(INSTRUMENT))).containsExactly("D1");
    }

    @Test
    @DisplayName("the groups list is used and a change takes effect for the next rfq")
    void theGroupsListIsUsedAndAChangeTakesEffectForTheNextRfq() {
        groups.createGroup(new NewGroupRequest("G1", "G1", null, null, Set.of("D1", "D2"), null, null, null),
                OPERATOR, "c");
        RfqDealerLists lists = lists(Map.of());
        assertThat(compIds(lists.dealersFor(INSTRUMENT))).containsExactly("D1", "D2");

        groupDealers(Set.of("D3"));
        assertThat(compIds(lists.dealersFor(INSTRUMENT))).containsExactly("D3");
    }

    @Test
    @DisplayName("the instruments list wins over the groups and a change takes effect for the next rfq")
    void theInstrumentsListWinsOverTheGroupsAndAChangeTakesEffectForTheNextRfq() {
        groups.createGroup(new NewGroupRequest("G1", "G1", null, null, Set.of("D1"), null, null, null),
                OPERATOR, "c");
        overrides.set(overrides(Set.of("D2")));
        RfqDealerLists lists = lists(Map.of());
        assertThat(compIds(lists.dealersFor(INSTRUMENT))).containsExactly("D2");

        overrides.set(overrides(null));
        resolver.rebuildForInstrument(INSTRUMENT, ChangeSource.REST);
        assertThat(compIds(lists.dealersFor(INSTRUMENT))).containsExactly("D1");
    }

    @Test
    @DisplayName("the databases list wins over the groups but not over the instruments own")
    void theDatabasesListWinsOverTheGroupsButNotOverTheInstrumentsOwn() {
        groups.createGroup(new NewGroupRequest("G1", "G1", null, null, Set.of("D1"), null, null, null),
                OPERATOR, "c");
        List<String> database = List.of("DB1");
        assertThat(compIds(lists(Map.of(INSTRUMENT, database)).dealersFor(INSTRUMENT))).containsExactly("DB1");

        overrides.set(overrides(Set.of("D2")));
        resolver.rebuildForInstrument(INSTRUMENT, ChangeSource.REST);
        assertThat(compIds(lists(Map.of(INSTRUMENT, database)).dealersFor(INSTRUMENT))).containsExactly("D2");
    }

    @Test
    @DisplayName("ADR 065: a list's CompIDs are sorted and given once")
    void aListsCompIdsAreSortedAndGivenOnce() {
        assertThat(RfqDealerLists.listed(List.of("D2", "D1", "D2")).compIds()).containsExactly("D1", "D2");
    }

    @Test
    @DisplayName("an unchanged configuration returns the same list")
    void anUnchangedConfigurationReturnsTheSameList() {
        groups.createGroup(new NewGroupRequest("G1", "G1", null, null, Set.of("D1"), null, null, null),
                OPERATOR, "c");
        RfqDealerLists lists = lists(Map.of());
        RfqDealerLists.Dealers first = lists.dealersFor(INSTRUMENT);

        assertThat(lists.dealersFor(INSTRUMENT)).isSameAs(first);
    }

    private static final class VenueDefaults implements InstrumentEffectiveConfigResolver.VenueDefaultsLookup {
        @Override public @Nullable String tradingScheduleJson() { return null; }
        @Override public Duration rfqQuoteWindow() { return Duration.ofSeconds(30); }
        @Override public Set<String> rfqDealers() { return Set.of(); }
        @Override public @Nullable String priceBandJson() { return null; }
        @Override public RiskLimitsConfig riskLimits() { return RiskLimitsConfig.EMPTY; }
        @Override public Set<TradingMode> sessionTypeEligibility() { return Set.of(TradingMode.RFQ); }
        @Override public RfqWindowType rfqQuoteWindowType() { return RfqWindowType.TIMER; }
        @Override public int rfqMinDealers() { return 2; }
    }
}
