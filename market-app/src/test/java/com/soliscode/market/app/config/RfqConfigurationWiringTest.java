/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.rfq.QuoteTypeEnforcer;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;
import com.soliscode.market.session.ArtioFixTranslator;
import com.soliscode.market.session.DealerListLoader;
import com.soliscode.market.session.FirmConfigLoader;
import com.soliscode.market.session.RfqCommandOutbox;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0423: the decisions `RfqConfiguration` makes when it wires the RFQ engine: the stores, the dealer
/// lists, a participant's firm, the venue's window type, the strategies, the presentation, the
/// instrument-state commands, and (ADR 065) the facts each QuoteRequest opens under.
@Tag("unit")
class RfqConfigurationWiringTest {

    private final RfqConfiguration configuration = new RfqConfiguration();
    private final SessionRegistry registry = new SessionRegistry();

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
                dataSource, resolver);
    }

    /// T-0617 (ADR 067, section 7): Topology A's RFQ journal is in memory; none is kept on disk.
    @Test
    void topologyAsJournalIsInMemory() {
        assertThat(configuration.rfqEventJournal(64))
                .isInstanceOf(com.soliscode.market.transport.inprocess.InMemoryRfqEventJournal.class);
    }

    /// T-0617 (ADR 067, section 2): the poller reads RFQ's output where the gateway has a reader of it, else Topology
    /// A's journal.
    @Test
    void thePollerReadsTheOutputElseTheJournal(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path dir) {
        org.springframework.beans.factory.support.StaticListableBeanFactory beans =
                new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("rfqEventJournal", configuration.rfqEventJournal(64));
        try (RfqOutputEvents output = new RfqOutputEvents(RfqGatewayDir.open(dir.toString()),
                com.soliscode.market.rfq.RfqTradeReporter.none(), 0L)) {
            assertThat(RfqConfiguration.pollerReader(output,
                    beans.getBeanProvider(com.soliscode.market.api.RfqEventJournal.class))).isSameAs(output);
        }
        assertThat(RfqConfiguration.pollerReader(null,
                beans.getBeanProvider(com.soliscode.market.api.RfqEventJournal.class))).isNotNull();
    }

    @Test
    void theSettingsDealerListsAreLoadedOnTheYamlSourceWithoutTheResolver() {
        dealer("DEALER_A", 3);

        DealerListLoader loader = loader(ConfigSourceProperties.Source.YAML, null, null);

        assertThat(loader.buildInstrumentDealerMap()).containsOnlyKeys(1);
        assertThat(loader.buildInstrumentDealerMap().get(1)).as("by CompID; one the registry does not know left out")
                .containsExactly("DEALER_A");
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
        DealerListLoader loader = new DealerListLoader(registry);

        RfqConfiguration.addSettingsDealers(loader, new InstrumentsProperties(null));

        assertThat(loader.buildInstrumentDealerMap()).isEmpty();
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
    void aParticipantsFirmIsLookedUp() {
        dealer("DEALER_A", 3);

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

        RfqDealerPolicy capped = configuration.rfqDealerPolicy(registry, RfqDealerRelationships.NONE,
                null, firstResponse, 2, 5);
        RfqDealerPolicy uncapped = configuration.rfqDealerPolicy(registry, RfqDealerRelationships.NONE,
                null, rfq(null, null), 1, 0);

        assertThat(capped.minDealers(1)).isEqualTo(2);
        assertThat(capped.maxDealers(1)).isEqualTo(5);
        assertThat(capped.singleDealerWindow(1)).isTrue();
        assertThat(uncapped.maxDealers(1)).as("max-dealers").isEqualTo(8);
        assertThat(uncapped.singleDealerWindow(1)).isFalse();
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
        when(transport.send(any())).thenReturn(true, true, true, false, true);
        RfqCommandOutbox outbox = configuration.rfqVenueCommands(transport);

        SessionTradingStateCache.TransitionListener listener =
                configuration.rfqInstrumentStateListener(cache, outbox, new StandardEnvironment());
        verify(cache).addTransitionListener(listener);
        listener.onTransition(1, TradingState.CONTINUOUS, 0, 0L);
        listener.onTransition(2, TradingState.HALTED, 0, 0L);
        listener.onTransition(3, TradingState.CLOSED, 0, 0L);
        // ADR 065: a full queue keeps the command, offered again at the next pass, never dropped.
        listener.onTransition(4, TradingState.SUSPENDED, 0, 0L);
        assertThat(outbox.keptNow()).isEqualTo(1);
        assertThat(outbox.flush()).isTrue();

        ArgumentCaptor<RfqCommand> sent = ArgumentCaptor.forClass(RfqCommand.class);
        verify(transport, org.mockito.Mockito.times(5)).send(sent.capture());
        List<RfqCommand> commands = sent.getAllValues().subList(0, 4);
        assertThat(commands).extracting(RfqCommand::commandType).containsExactly(11, 9, 9, 9);
        assertThat(commands).extracting(RfqCommand::instrumentId).containsExactly(1, 2, 3, 4);
        // A halt or suspension is marked (side 1); a close is not.
        assertThat(commands.subList(1, 4)).extracting(RfqCommand::side).containsExactly(1, 0, 1);
    }

    // ------------------------------------------------- ADR 065: the run's settings, in its start command

    private static RfqRunSettings settings(final RfqProperties.@Nullable QuoteSelection selection,
            final RfqProperties.@Nullable ExecutionMode mode, final @Nullable Double price,
            final @Nullable Double size, final String restart, final String dealerLimit) {
        RfqProperties rfq = new RfqProperties(true, 4, 8, null, null, selection, null, mode, 7, null, null, true, 9,
                null, 0, 0);
        return RfqConfiguration.runSettings(rfq, new QuoteTypeEnforcer(true, 1, 0),
                new RfqConfiguration.RunValues(2, false, 60L, 5L, price, size, restart, dealerLimit, 0, 1_500L),
                RfqListConfig.DEFAULTS);
    }

    @Test
    void theRunsSettingsCarryEveryVenueSetting() {
        RfqRunSettings plain = settings(null, null, null, null, "END", "KEEP_QUOTE");
        assertThat(plain.restartMode()).isEqualTo(RfqRunSettings.RESTART_END);
        assertThat(plain.selectionStrategy()).isEqualTo(RfqRunSettings.SELECTION_BEST_PRICE);
        assertThat(plain.dealerLimitAction()).isEqualTo(RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE);
        assertThat(plain.executionMode()).isZero();
        assertThat(plain.maxConcurrentRfqs()).isEqualTo(4);
        assertThat(plain.maxPerRequesterInstrument()).isEqualTo(2);
        assertThat(plain.quoteTimerHorizonMs()).isEqualTo(60_000L);
        assertThat(plain.selectionTimeoutSeconds()).isEqualTo(7);
        assertThat(plain.negotiationTimeoutSeconds()).isEqualTo(9);
        assertThat(plain.riskAnswerTimeoutMs()).isEqualTo(1_500L);
        assertThat(plain.requireQuoteTypeSpecification()).isTrue();
        assertThat(plain.rememberedRfqs()).isEqualTo(com.soliscode.market.session.RfqIds.REMEMBERED_RFQS);
        assertThat(plain.priceWeight()).isZero();

        RfqRunSettings rebuild = settings(new RfqProperties.QuoteSelection(
                RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED), RfqProperties.ExecutionMode.AUTO_BEST, 0.6,
                0.4, " rebuild ", "WITHDRAW_QUOTE");
        assertThat(rebuild.restartMode()).isEqualTo(RfqRunSettings.RESTART_REBUILD);
        assertThat(rebuild.selectionStrategy()).isEqualTo(RfqRunSettings.SELECTION_WEIGHTED);
        assertThat(rebuild.priceWeight()).isEqualTo(0.6);
        assertThat(rebuild.sizeWeight()).isEqualTo(0.4);
        assertThat(rebuild.executionMode()).isEqualTo(1);
        assertThat(rebuild.dealerLimitAction()).isEqualTo(RfqRunSettings.DEALER_LIMIT_WITHDRAW_QUOTE);

        RfqRunSettings noWeights = settings(new RfqProperties.QuoteSelection(
                RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED), null, null, null, "END", "KEEP_QUOTE");
        assertThat(noWeights.priceWeight()).isZero();
        assertThat(noWeights.sizeWeight()).isZero();
        RfqRunSettings sized = settings(new RfqProperties.QuoteSelection(
                RfqProperties.QuoteSelection.SelectionStrategy.BEST_PRICE_AND_SIZE), null, 0.6, 0.4, "END",
                "KEEP_QUOTE");
        assertThat(sized.selectionStrategy()).isEqualTo(RfqRunSettings.SELECTION_BEST_PRICE_AND_SIZE);
        assertThat(sized.priceWeight()).as("only WEIGHTED weighs").isZero();
        assertThat(settings(new RfqProperties.QuoteSelection(RfqProperties.QuoteSelection.SelectionStrategy
                .BEST_PRICE), null, null, null, "END", "KEEP_QUOTE").selectionStrategy())
                .isEqualTo(RfqRunSettings.SELECTION_BEST_PRICE);
        assertThatThrownBy(() -> settings(null, null, null, null, "END", "NEITHER"))
                .isInstanceOf(IllegalStateException.class);
    }

    // ------------------------------------------------- ADR 065: the facts each QuoteRequest opens under

    private RfqGatewayTerms terms(final RfqDealerRelationships relationships,
            final RfqProperties.@Nullable QuoteWindow window,
            final @Nullable InstrumentEffectiveConfigResolver resolver, final DealerListLoader lists) {
        RfqProperties rfq = rfq(window, null);
        RfqDealerPolicy policy = configuration.rfqDealerPolicy(registry, relationships, resolver, rfq, 1, 0);
        ArtioFixTranslator translator = mock(ArtioFixTranslator.class);
        RfqGatewayTerms terms = configuration.rfqEntryTerms(policy, relationships, lists, resolver, rfq, translator);
        verify(translator).setEntryTerms(terms);
        return terms;
    }

    @Test
    void theGatewayResolvesTheVenuesWindowAndTheLoadedListsWithoutTheResolver() {
        dealer("DEALER_A", 3);
        DealerListLoader lists = loader(ConfigSourceProperties.Source.YAML, null, null);

        RfqGatewayTerms minDealer = terms(RfqDealerRelationships.NONE, new RfqProperties.QuoteWindow(
                RfqProperties.QuoteWindow.WindowType.MIN_DEALER, 20, 3), null, lists);
        RfqInstrumentTerms listed = minDealer.terms(1);
        assertThat(listed.windowType()).isEqualTo(RfqWindowType.MIN_DEALER);
        assertThat(listed.windowDurationMs()).isEqualTo(20_000L);
        assertThat(listed.windowMinDealers()).isEqualTo(3);
        assertThat(listed.dealerListKind()).isEqualTo(RfqInstrumentTerms.LISTED);
        assertThat(listed.dealerCompIds()).containsExactly("DEALER_A");
        assertThat(minDealer.terms(2).dealerCompIds()).as("no list of its own: every dealer any list names")
                .containsExactly("DEALER_A");
        assertThat(minDealer.firmOf("DEALER_A")).isEqualTo(3);
        assertThat(minDealer.isDealerFirm(3)).isTrue();
        assertThat(minDealer.allowedDealerFirms(1)).as("no relationships: unrestricted").isNull();

        RfqInstrumentTerms requesterClose = terms(RfqDealerRelationships.NONE, new RfqProperties.QuoteWindow(
                RfqProperties.QuoteWindow.WindowType.REQUESTER_CLOSE, 20, 3), null, lists).terms(1);
        assertThat(requesterClose.windowDurationMs()).as("closed by the requester; the cap bounds it").isZero();
        assertThat(requesterClose.windowMinDealers()).isEqualTo(1);
        assertThat(terms(RfqDealerRelationships.NONE, null, null, lists).terms(1).windowType())
                .isEqualTo(RfqWindowType.TIMER);
        assertThat(listed.notionalBasis()).as("no resolver: the default basis").isEqualTo(NotionalBasis.DEFAULT);
    }

    @Test
    void theGatewayResolvesEachInstrumentsWindowWithTheResolver() {
        InstrumentEffectiveConfigResolver resolver = mock(InstrumentEffectiveConfigResolver.class);
        when(resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW_TYPE)).thenReturn(RfqWindowType.MIN_DEALER);
        when(resolver.effectiveValue(1, GroupableField.RFQ_QUOTE_WINDOW)).thenReturn(java.time.Duration.ofSeconds(7));
        when(resolver.effectiveValue(1, GroupableField.RFQ_MIN_DEALERS)).thenReturn(4);
        when(resolver.effectiveValue(2, GroupableField.RFQ_MIN_DEALERS)).thenReturn(0);
        when(resolver.effectiveValue(2, GroupableField.RFQ_QUOTE_WINDOW_TYPE)).thenReturn(RfqWindowType.MIN_DEALER);
        NotionalBasis par = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 10L);
        when(resolver.notionalBasis(org.mockito.ArgumentMatchers.anyInt())).thenReturn(NotionalBasis.DEFAULT);
        when(resolver.notionalBasis(1)).thenReturn(par);
        RfqGatewayTerms terms = terms(RfqDealerRelationships.NONE, null, resolver,
                new DealerListLoader(registry));

        RfqInstrumentTerms one = terms.terms(1);
        assertThat(one.windowType()).isEqualTo(RfqWindowType.MIN_DEALER);
        assertThat(one.windowDurationMs()).isEqualTo(7_000L);
        assertThat(one.windowMinDealers()).isEqualTo(4);
        RfqInstrumentTerms two = terms.terms(2);
        assertThat(two.windowDurationMs()).as("none resolved: the venue's").isEqualTo(30_000L);
        assertThat(two.windowMinDealers()).as("none resolved: 1").isEqualTo(1);
        assertThat(terms.terms(3).windowType()).as("none resolved: TIMER").isEqualTo(RfqWindowType.TIMER);
        assertThat(one.notionalBasis()).as("ADR 067: the instrument's notional basis, as the gateway counts it")
                .isEqualTo(par);
        assertThat(two.notionalBasis()).isEqualTo(NotionalBasis.DEFAULT);
    }

    @Test
    void theGatewayGivesEachRequesterFirmsRelationshipPolicy() {
        RfqDealerRelationships relationships = RfqDealerRelationships.fromSettings(new FirmsProperties(List.of(
                firm(1, List.of(4, 2)), firm(2, null))));
        RfqGatewayTerms terms = terms(relationships, null, null, new DealerListLoader(registry));

        assertThat(terms.allowedDealerFirms(1)).as("restricted to a set").containsExactly(2, 4);
        assertThat(terms.allowedDealerFirms(2)).as("no relationships: unrestricted").isNull();
        assertThat(terms.allowedDealerFirms(0)).as("no firm: unrestricted").isNull();
    }

    private static FirmsProperties.Firm firm(final int id, final @Nullable List<Integer> dealerFirms) {
        return new FirmsProperties.Firm("F" + id, id, false, null, dealerFirms);
    }
}
