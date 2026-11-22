/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntPredicate;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.FirstResponseStrategy;
import com.soliscode.market.rfq.strategy.MinDealerWindowStrategy;
import com.soliscode.market.rfq.strategy.PerInstrumentWindowStrategy;
import com.soliscode.market.rfq.strategy.RequesterControlledStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;
import com.soliscode.market.session.DealerListLoader;
import com.soliscode.market.session.FirmConfigLoader;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqPreTradeRisk;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// T-0423: the decisions `RfqConfiguration` makes when it wires the RFQ engine: the stores, the dealer
/// lists, a dealer's session and firm, the venue's window type, the strategies, the presentation and the
/// instrument-state commands.
@Tag("unit")
class RfqConfigurationWiringTest {

    private final RfqConfiguration configuration = new RfqConfiguration();
    private final SessionRegistry registry = new SessionRegistry();
    private final ConcurrentHashMap<String, Integer> dealerIds = new ConcurrentHashMap<>();

    private SessionRegistry.SessionInfo dealer(final String compId, final int firm) {
        SessionRegistry.SessionInfo info = new SessionRegistry.SessionInfo("MARKET", compId, firm,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), false, RfqRole.DEALER);
        registry.register(info);
        return info;
    }

    private static RfqProperties rfq(final RfqProperties.@Nullable QuoteWindow window,
            final RfqProperties.@Nullable QuoteSelection selection) {
        return new RfqProperties(true, 0, 8, window, null, selection, null, null, 0, null);
    }

    private static InstrumentsProperties instrumentWithDealers(final List<String> dealers) {
        List<InstrumentsProperties.InstrumentConfig> instruments = new ArrayList<>();
        instruments.add(new InstrumentsProperties.InstrumentConfig(1, "BOND", 1, null, null,
                null, null, null, null, null, 0, "RFQ",
                new InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig(dealers, null, null, null),
                null, null, null, null, null, null, null, null, null));
        instruments.add(new InstrumentsProperties.InstrumentConfig(2, "ORDERS", 1, null, null,
                null, null, null, null, null, 0, "ORDER", null,
                null, null, null, null, null, null, null, null, null));
        return new InstrumentsProperties(instruments);
    }

    private DealerListLoader loader(final ConfigSourceProperties.Source source, final @Nullable DataSource dataSource,
            final @Nullable InstrumentEffectiveConfigResolver resolver) {
        return configuration.dealerListLoader(new ConfigSourceProperties(source, null),
                instrumentWithDealers(List.of("DEALER_A", "UNKNOWN")), registry, mock(FirmConfigLoader.class),
                dataSource, dealerIds, resolver);
    }

    @Test
    void theStoresAreDurableOnlyWithPersistenceAndAnEventLogPath(@TempDir final Path dir) {
        String path = dir.resolve("events").toString();
        try (RfqStores off = configuration.rfqStores(new PersistenceProperties(false, 0, null, path, null), 64);
             RfqStores blank = configuration.rfqStores(new PersistenceProperties(true, 0, null, " ", null), 64);
             RfqStores none = configuration.rfqStores(new PersistenceProperties(true, 0, null, null, null), 64);
             RfqStores on = configuration.rfqStores(new PersistenceProperties(true, 0, null, path, null), 64)) {
            assertThat(off.isDurable()).isFalse();
            assertThat(off.contextLog()).isNull();
            assertThat(blank.isDurable()).isFalse();
            assertThat(none.isDurable()).isFalse();
            assertThat(on.isDurable()).isTrue();
            assertThat(on.contextLog()).isNotNull();
        }
    }

    @Test
    void theContextLogIsReplayedIntoTheRfqIdsOnlyWhenThereIsOne(@TempDir final Path dir) {
        RfqIds inMemoryIds = mock(RfqIds.class);
        try (RfqStores inMemory = RfqStores.inMemory(64)) {
            RfqConfiguration.replayContextLog(inMemory, inMemoryIds);
        }
        verifyNoInteractions(inMemoryIds);

        RfqIds durableIds = mock(RfqIds.class);
        try (RfqStores durable = RfqStores.durable(dir.resolve("events").toString())) {
            RfqConfiguration.replayContextLog(durable, durableIds);
            verify(durableIds).setContextLog(durable.contextLog());
        }
    }

    @Test
    void theSettingsDealerListsAreLoadedOnTheYamlSourceWithoutTheResolver() {
        dealer("DEALER_A", 3);

        DealerListLoader loader = loader(ConfigSourceProperties.Source.YAML, null, null);

        int dealerA = dealerIds.get("DEALER_A");
        assertThat(loader.buildInstrumentDealerMap()).containsOnlyKeys(1);
        assertThat(loader.buildInstrumentDealerMap().get(1)).containsExactly(dealerA);
    }

    @Test
    void theSettingsDealerListsAreLeftToTheResolverWhenItIsWired() {
        dealer("DEALER_A", 3);

        DealerListLoader loader = loader(ConfigSourceProperties.Source.YAML, null,
                mock(InstrumentEffectiveConfigResolver.class));

        assertThat(loader.buildInstrumentDealerMap()).isEmpty();
    }

    @Test
    void noInstrumentsMeansNoDealerLists() {
        DealerListLoader loader = new DealerListLoader(registry, dealerIds);

        RfqConfiguration.addSettingsDealers(loader, new InstrumentsProperties(null));

        assertThat(loader.buildAllDealers()).isEmpty();
    }

    @Test
    void theJdbcSourceLoadsTheDatabasesListsAndNotTheSettings() throws SQLException {
        dealer("DEALER_A", 3);
        dealer("DEALER_B", 4);
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getInt("instrument_id")).thenReturn(7);
        when(rows.getString("dealer_comp_id")).thenReturn("DEALER_B");

        DealerListLoader loader = loader(ConfigSourceProperties.Source.JDBC, dataSource, null);

        assertThat(loader.buildInstrumentDealerMap()).containsOnlyKeys(7);
        verify(connection).close();
        // Without a database the JDBC source loads nothing, the settings' lists neither.
        assertThat(loader(ConfigSourceProperties.Source.JDBC, null, null).buildInstrumentDealerMap()).isEmpty();
    }

    @Test
    void aDatabaseThatCannotBeReadFailsTheStart() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("down"));

        assertThatThrownBy(() -> loader(ConfigSourceProperties.Source.JDBC, dataSource, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Failed to load RFQ dealer lists from JDBC")
                .hasCauseInstanceOf(SQLException.class);
    }

    @Test
    void aDealersSessionIsItsCompIdsOrItsOwnIdBelowTheDealerIdBase() {
        SessionRegistry.SessionInfo info = dealer("DEALER_A", 3);
        registry.bindSessionId(42, info);
        int dealerA = DealerListLoader.dealerIdFor(dealerIds, "DEALER_A");
        dealer("DEALER_OFF", 3);
        int dealerOff = DealerListLoader.dealerIdFor(dealerIds, "DEALER_OFF");

        assertThat(RfqConfiguration.sessionOfDealer(dealerIds, registry, dealerA)).isEqualTo(42);
        assertThat(RfqConfiguration.sessionOfDealer(dealerIds, registry, dealerOff))
                .as("named, but not logged on").isEqualTo(RfqPreTradeRisk.NO_SESSION);
        assertThat(RfqConfiguration.sessionOfDealer(dealerIds, registry, 17))
                .as("a session id").isEqualTo(17);
        assertThat(RfqConfiguration.sessionOfDealer(dealerIds, registry, DealerListLoader.DEALER_ID_BASE + 99))
                .isEqualTo(RfqPreTradeRisk.NO_SESSION);
    }

    @Test
    void aDealersCompIdAndAParticipantsFirmAreLookedUp() {
        dealer("DEALER_A", 3);
        int dealerA = DealerListLoader.dealerIdFor(dealerIds, "DEALER_A");

        assertThat(RfqConfiguration.compIdOfDealer(dealerIds, dealerA)).isEqualTo("DEALER_A");
        assertThat(RfqConfiguration.compIdOfDealer(dealerIds, dealerA + 1)).isNull();
        assertThat(RfqConfiguration.firmOfCompId(registry, "DEALER_A")).isEqualTo(3);
        assertThat(RfqConfiguration.firmOfCompId(registry, "NOBODY")).isZero();
        assertThat(RfqConfiguration.firmOfCompId(registry, null)).isZero();
    }

    @Test
    void theVenuesWindowTypeIsTimerUnlessSet() {
        assertThat(RfqConfiguration.venueWindowType(null)).isEqualTo(RfqWindowType.TIMER);
        assertThat(RfqConfiguration.venueWindowType(new RfqProperties.QuoteWindow(
                RfqProperties.QuoteWindow.WindowType.FIRST_RESPONSE, 30, 2))).isEqualTo(RfqWindowType.FIRST_RESPONSE);
    }

    @Test
    void theDealerPolicyTakesTheVenuesSettings() {
        RfqProperties firstResponse = rfq(new RfqProperties.QuoteWindow(
                RfqProperties.QuoteWindow.WindowType.FIRST_RESPONSE, 30, 2), null);

        RfqDealerPolicy capped = configuration.rfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE,
                null, firstResponse, 2, 5);
        RfqDealerPolicy uncapped = configuration.rfqDealerPolicy(registry, dealerIds, RfqDealerRelationships.NONE,
                null, rfq(null, null), 1, 0);

        assertThat(capped.minDealers(1)).isEqualTo(2);
        assertThat(capped.maxDealers(1)).isEqualTo(5);
        assertThat(capped.singleDealerWindow(1)).isTrue();
        assertThat(uncapped.maxDealers(1)).as("max-dealers").isEqualTo(8);
        assertThat(uncapped.singleDealerWindow(1)).isFalse();
    }

    @Test
    void eachWindowTypeHasItsStrategyAndTheResolverChoosesPerInstrument() {
        VenueClock clock = VenueClock.SYSTEM;
        assertThat(RfqConfiguration.resolveWindowStrategy(null, null, clock)).isInstanceOf(TimerWindowStrategy.class);
        assertThat(RfqConfiguration.resolveWindowStrategy(rfq(null, null), null, clock))
                .isInstanceOf(TimerWindowStrategy.class);
        assertThat(window(RfqProperties.QuoteWindow.WindowType.TIMER)).isInstanceOf(TimerWindowStrategy.class);
        assertThat(window(RfqProperties.QuoteWindow.WindowType.MIN_DEALER))
                .isInstanceOf(MinDealerWindowStrategy.class);
        assertThat(window(RfqProperties.QuoteWindow.WindowType.REQUESTER_CLOSE))
                .isInstanceOf(RequesterControlledStrategy.class);
        assertThat(window(RfqProperties.QuoteWindow.WindowType.FIRST_RESPONSE))
                .isInstanceOf(FirstResponseStrategy.class);
        assertThat(RfqConfiguration.resolveWindowStrategy(rfq(null, null),
                mock(InstrumentEffectiveConfigResolver.class), clock)).isInstanceOf(PerInstrumentWindowStrategy.class);
    }

    private static Object window(final RfqProperties.QuoteWindow.WindowType type) {
        return RfqConfiguration.resolveWindowStrategy(rfq(new RfqProperties.QuoteWindow(type, 30, 2), null), null,
                VenueClock.SYSTEM);
    }

    @Test
    void eachSelectionStrategyIsBuiltAndWeightedNeedsBothWeights() {
        assertThat(RfqConfiguration.resolveSelectionStrategy(null, null, null)).isInstanceOf(BestPriceStrategy.class);
        assertThat(RfqConfiguration.resolveSelectionStrategy(rfq(null, null), null, null))
                .isInstanceOf(BestPriceStrategy.class);
        assertThat(selection(RfqProperties.QuoteSelection.SelectionStrategy.BEST_PRICE, null, null))
                .isInstanceOf(BestPriceStrategy.class);
        assertThat(selection(RfqProperties.QuoteSelection.SelectionStrategy.BEST_PRICE_AND_SIZE, null, null))
                .isInstanceOf(BestPriceAndSizeStrategy.class);
        assertThat(selection(RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED, 0.6, 0.4))
                .isInstanceOf(WeightedStrategy.class);
        assertThatThrownBy(() -> selection(RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED, 0.6, null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("strategy=WEIGHTED");
        assertThatThrownBy(() -> selection(RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED, null, 0.4))
                .isInstanceOf(IllegalStateException.class);
    }

    private static Object selection(final RfqProperties.QuoteSelection.SelectionStrategy strategy,
            final @Nullable Double price, final @Nullable Double size) {
        return RfqConfiguration.resolveSelectionStrategy(rfq(null, new RfqProperties.QuoteSelection(strategy)),
                price, size);
    }

    @Test
    void theEnginesCodesForItsSettings() {
        assertThat(RfqConfiguration.quantityMatchingPolicy(RfqProperties.QuantityMatching.EXACT)).isZero();
        assertThat(RfqConfiguration.quantityMatchingPolicy(RfqProperties.QuantityMatching.DEALER_QUANTITY))
                .isEqualTo(1);
        assertThat(RfqConfiguration.quantityMatchingPolicy(RfqProperties.QuantityMatching.MINIMUM)).isEqualTo(2);
        assertThat(RfqConfiguration.executionModeCode(RfqProperties.ExecutionMode.AUTO_BEST)).isEqualTo(1);
        assertThat(RfqConfiguration.executionModeCode(RfqProperties.ExecutionMode.EXPLICIT)).isZero();
        assertThat(RfqConfiguration.executionModeCode(null)).isZero();
        assertThat(RfqConfiguration.selectionStrategyName(null)).isEqualTo("BEST_PRICE");
        assertThat(RfqConfiguration.selectionStrategyName(new RfqProperties.QuoteSelection(
                RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED))).isEqualTo("WEIGHTED");
    }

    @Test
    void quotesAreSealedByTheInstrumentsPresentationElseTheVenuesElseLive() {
        assertThat(RfqConfiguration.sealedPresentation(null, null).test(1)).isFalse();
        assertThat(RfqConfiguration.sealedPresentation(null, QuotePresentation.SEALED).test(1)).isTrue();

        InstrumentEffectiveConfigResolver resolver = mock(InstrumentEffectiveConfigResolver.class);
        when(resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_PRESENTATION)).thenReturn(QuotePresentation.SEALED);
        when(resolver.effectiveValue(2, GroupableField.RFQ_QUOTE_PRESENTATION)).thenReturn(QuotePresentation.LIVE);
        IntPredicate sealed = RfqConfiguration.sealedPresentation(resolver, QuotePresentation.LIVE);
        assertThat(sealed.test(1)).isTrue();
        assertThat(sealed.test(2)).isFalse();
        assertThat(sealed.test(3)).as("no value resolved: the venue's").isFalse();
        assertThat(RfqConfiguration.sealedPresentation(resolver, QuotePresentation.SEALED).test(3)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theEngineIsToldOfEachInstrumentStateChange() {
        SessionTradingStateCache cache = mock(SessionTradingStateCache.class);
        Transport<RfqCommand, RfqEvent> transport = mock(Transport.class);
        when(transport.send(any())).thenReturn(true, true, true, false);

        SessionTradingStateCache.TransitionListener listener =
                configuration.rfqInstrumentStateListener(cache, transport);
        verify(cache).addTransitionListener(listener);
        listener.onTransition(1, TradingState.CONTINUOUS, 0, 0L);
        listener.onTransition(2, TradingState.HALTED, 0, 0L);
        listener.onTransition(3, TradingState.CLOSED, 0, 0L);
        // A full queue is logged, not thrown.
        listener.onTransition(4, TradingState.SUSPENDED, 0, 0L);

        ArgumentCaptor<RfqCommand> sent = ArgumentCaptor.forClass(RfqCommand.class);
        verify(transport, org.mockito.Mockito.times(4)).send(sent.capture());
        List<RfqCommand> commands = sent.getAllValues();
        assertThat(commands).extracting(RfqCommand::commandType).containsExactly(11, 9, 9, 9);
        assertThat(commands).extracting(RfqCommand::instrumentId).containsExactly(1, 2, 3, 4);
        // A halt or suspension is marked (side 1); a close is not.
        assertThat(commands.subList(1, 4)).extracting(RfqCommand::side).containsExactly(1, 0, 1);
    }

    @Test
    void theDealerIdMapIsShared() {
        Map<String, Integer> shared = dealerIds;
        dealer("DEALER_A", 3);

        loader(ConfigSourceProperties.Source.YAML, null, null);

        assertThat(shared).containsKey("DEALER_A").doesNotContainKey("UNKNOWN");
    }
}
