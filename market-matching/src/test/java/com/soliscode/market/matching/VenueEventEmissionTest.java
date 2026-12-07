/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.chronicle.EventLogRecordCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/// T-0190 — the venue-state events the matching layer writes to the event log: one
/// `KILL_SWITCH_ACK` per kill switch / release, `PRICE_REFERENCE` with phase changes and at an
/// auction uncross, and `PHASE_CHANGE`s in the order the transitions happen.
@Tag("unit")
class VenueEventEmissionTest {

    private static final int AAPL = 1;
    private static final int MSFT = 2;
    private static final long PRICE = 100_0000L;

    private final RecordingTransport session = new RecordingTransport();
    private EventLogWriter eventLog;
    private MatchingInstruments instruments;
    private long seq;
    private @Nullable FakeLease lease;
    /// T-0524: whether the processors are a matching cluster member's, which routes reference prices.
    private boolean routed;

    @BeforeEach
    void setUp(final @TempDir Path dir) {
        eventLog = new EventLogWriter(dir.resolve("events").toString());
        instruments = new MatchingInstruments(this::processor);
        instruments.getOrCreate(AAPL);
        instruments.getOrCreate(MSFT);
    }

    @AfterEach
    void tearDown() {
        eventLog.close();
    }

    @Test
    @DisplayName("kill switch cancels the target on every instrument and is acknowledged once")
    void killSwitchCancelsTheTargetOnEveryInstrumentAndIsAcknowledgedOnce() {
        dispatch(buy(101, AAPL, PRICE));
        dispatch(buy(102, MSFT, PRICE));

        long killSeq = dispatch(new MutableMatchingCommand()
                .commandType(CommandType.KILL_SWITCH_FIRM.wireValue()).instrumentId(-1).firmId(1));

        assertThat(session.execTypes(101)).contains(ExecType.CANCELLED.wireValue());
        assertThat(session.execTypes(102)).contains(ExecType.CANCELLED.wireValue());
        List<MatchingEvent> acks = logged(EventType.KILL_SWITCH_ACK);
        assertThat(acks).hasSize(1);
        MatchingEvent ack = acks.get(0);
        assertThat(ack.execType()).isEqualTo(KillSwitchScope.FIRM.wireValue());
        assertThat(ack.orderId()).isEqualTo(1L);
        assertThat(ack.fillPrice()).as("blocked").isEqualTo(1L);
        assertThat(ack.leavesQuantity()).as("command seqNo").isEqualTo(killSeq);
        assertThat(session.count(EventType.KILL_SWITCH_ACK)).as("not delivered to sessions").isZero();
    }

    @Test
    @DisplayName("release is acknowledged with its scope and target")
    void releaseIsAcknowledgedWithItsScopeAndTarget() {
        dispatch(new MutableMatchingCommand()
                .commandType(CommandType.KILL_SWITCH_RELEASE.wireValue()).instrumentId(-1)
                .quantity(KillSwitchScope.ACCOUNT.wireValue()).accountId(9));

        List<MatchingEvent> acks = logged(EventType.KILL_SWITCH_ACK);
        assertThat(acks).hasSize(1);
        assertThat(acks.get(0).execType()).isEqualTo(KillSwitchScope.ACCOUNT.wireValue());
        assertThat(acks.get(0).orderId()).isEqualTo(9L);
        assertThat(acks.get(0).fillPrice()).as("released").isZero();
    }

    @Test
    @DisplayName("a session and an account kill switch are acknowledged with their scope and target")
    void aSessionAndAnAccountKillSwitchAreAcknowledgedWithTheirScopeAndTarget() {
        dispatch(new MutableMatchingCommand()
                .commandType(CommandType.KILL_SWITCH_SESSION.wireValue()).instrumentId(-1).sessionId(4));
        dispatch(new MutableMatchingCommand()
                .commandType(CommandType.KILL_SWITCH_ACCOUNT.wireValue()).instrumentId(-1).accountId(5));

        List<MatchingEvent> acks = logged(EventType.KILL_SWITCH_ACK);
        assertThat(acks).extracting(MatchingEvent::execType).containsExactly(
                KillSwitchScope.SESSION.wireValue(), KillSwitchScope.ACCOUNT.wireValue());
        assertThat(acks).extracting(MatchingEvent::orderId).containsExactly(4L, 5L);
        assertThat(acks).extracting(MatchingEvent::fillPrice).as("blocked").containsExactly(1L, 1L);
    }

    @Test
    @DisplayName("a release without a valid scope is not acknowledged")
    void aReleaseWithoutAValidScopeIsNotAcknowledged() {
        dispatch(new MutableMatchingCommand()
                .commandType(CommandType.KILL_SWITCH_RELEASE.wireValue()).instrumentId(-1)
                .quantity(99).accountId(9));

        assertThat(logged(EventType.KILL_SWITCH_ACK)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = BreachAction.class, names = {"CANCEL_ALL", "HALT"})
    @DisplayName("a cancelling breach level cancels the firm on every instrument and is acknowledged once")
    void aCancellingBreachLevelCancelsTheFirmOnEveryInstrumentAndIsAcknowledgedOnce(final BreachAction action) {
        dispatch(buy(101, AAPL, PRICE));
        dispatch(buy(102, MSFT, PRICE));

        long breachSeq = dispatch(breachLevel(action));

        assertThat(session.execTypes(101)).contains(ExecType.CANCELLED.wireValue());
        assertThat(session.execTypes(102)).contains(ExecType.CANCELLED.wireValue());
        List<MatchingEvent> acks = logged(EventType.BREACH_LEVEL_ACK);
        assertThat(acks).hasSize(1);
        MatchingEvent ack = acks.get(0);
        assertThat(ack.orderId()).as("firm").isEqualTo(1L);
        assertThat(ack.execType()).as("limit").isEqualTo(BreachLimit.FIRM_RESTING_ORDERS.wireValue());
        assertThat(ack.fillPrice()).as("action").isEqualTo(action.wireValue());
        assertThat(ack.fillQuantity()).as("bit set").isEqualTo(0b101L);
        assertThat(ack.leavesQuantity()).as("command seqNo").isEqualTo(breachSeq);
        assertThat(ack.cumulativeQuantity()).as("gap").isEqualTo(250_000_000L);
        assertThat(ack.receiptTimestampNs()).as("highest operator limit").isEqualTo(40L);
        assertThat(ack.fillId()).as("digest").isEqualTo(0x5EED_1234L);
        assertThat(ack.eventSeqNo()).isZero();
        assertThat(ack.clOrdId()).isEmpty();
        assertThat(session.count(EventType.BREACH_LEVEL_ACK)).as("not delivered to sessions").isZero();
        assertThat(logged(EventType.KILL_SWITCH_ACK)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = BreachAction.class, names = {"NONE", "ALERT", "THROTTLE", "REJECT_NEW"})
    @DisplayName("a breach level that does not cancel changes no order and is acknowledged once")
    void aBreachLevelThatDoesNotCancelChangesNoOrderAndIsAcknowledgedOnce(final BreachAction action) {
        dispatch(buy(101, AAPL, PRICE));
        dispatch(buy(102, MSFT, PRICE));

        dispatch(breachLevel(action));

        assertThat(session.execTypes(101)).doesNotContain(ExecType.CANCELLED.wireValue());
        assertThat(session.execTypes(102)).doesNotContain(ExecType.CANCELLED.wireValue());
        List<MatchingEvent> acks = logged(EventType.BREACH_LEVEL_ACK);
        assertThat(acks).hasSize(1);
        assertThat(acks.get(0).fillPrice()).as("action").isEqualTo(action.wireValue());
    }

    @Test
    @DisplayName("T-0588: a breach level's ack names the last release its decider applied, from the command's order id")
    void aBreachLevelsAckNamesTheReleaseItReflects() {
        dispatch(breachLevel(BreachAction.ALERT).orderId(4_242L));

        assertThat(logged(EventType.BREACH_LEVEL_ACK)).extracting(MatchingEvent::executionTimestampNs)
                .containsExactly(4_242L);
    }

    @Test
    @DisplayName("T-0588: a breach release changes no order and writes nothing here; the clustered service echoes it")
    void aBreachReleaseChangesNoOrder() {
        dispatch(buy(101, AAPL, PRICE));
        MutableMatchingCommand release = new MutableMatchingCommand()
                .commandType(CommandType.BREACH_RELEASE.wireValue()).instrumentId(-1).firmId(1)
                .side(BreachLimit.FIRM_RESTING_ORDERS.wireValue());

        dispatch(release);

        assertThat(session.execTypes(101)).doesNotContain(ExecType.CANCELLED.wireValue());
        assertThat(logged(EventType.BREACH_RELEASE_ACK)).isEmpty();
        assertThat(logged(EventType.BREACH_LEVEL_ACK)).isEmpty();
        ControlAck echo = new ControlAck();
        assertThat(ControlAck.isAcknowledged(CommandType.BREACH_RELEASE.wireValue())).isTrue();
        assertThat(echo.set(release, 12L, 99L)).as("the clustered service's echo").isTrue();
        assertThat(echo.eventType()).isEqualTo(EventType.BREACH_RELEASE_ACK.wireValue());
        assertThat(echo.orderId()).as("firm").isEqualTo(1L);
        assertThat(echo.execType()).as("limit").isEqualTo(BreachLimit.FIRM_RESTING_ORDERS.wireValue());
        assertThat(echo.leavesQuantity()).as("command number").isEqualTo(12L);
        assertThat(echo.executionTimestampNs()).isEqualTo(99L);
    }

    @Test
    @DisplayName("a breach level with an action this build does not know changes no order")
    void aBreachLevelWithAnUnknownActionChangesNoOrder() {
        dispatch(buy(101, AAPL, PRICE));

        dispatch(breachLevel(BreachAction.NONE).orderType(77));

        assertThat(session.execTypes(101)).doesNotContain(ExecType.CANCELLED.wireValue());
        assertThat(logged(EventType.BREACH_LEVEL_ACK)).extracting(MatchingEvent::fillPrice).containsExactly(77L);
    }

    @Test
    @DisplayName("a breach level is venue-wide: it reaches every instrument, and so a moving one")
    void aBreachLevelIsVenueWide() {
        MatchingCommand breach = breachLevel(BreachAction.ALERT);

        assertThat(MatchingInstruments.isVenueWide(breach)).isTrue();
        assertThat(MatchingInstruments.affects(breach, MSFT)).isTrue();
    }

    @Test
    @DisplayName("phase change carries the last trade price as reference for its instrument only")
    void phaseChangeCarriesTheLastTradePriceAsReferenceForItsInstrumentOnly() {
        dispatch(buy(101, MSFT, PRICE));
        dispatch(sell(102, MSFT, PRICE));

        dispatch(transition(MSFT, TradingState.HALTED, AuctionSubPhase.NONE));

        List<MatchingEvent> references = logged(EventType.PRICE_REFERENCE);
        assertThat(references).hasSize(1);
        assertThat(references.get(0).orderId()).isEqualTo((long) MSFT);
        assertThat(references.get(0).execType()).isEqualTo(InstrumentProcessor.PRICE_REFERENCE_PHASE_CHANGE);
        assertThat(references.get(0).fillPrice()).isEqualTo(PRICE);
        assertThat(session.count(EventType.PRICE_REFERENCE)).as("T-0524: off a cluster, the event log only").isZero();
    }

    @Test
    @DisplayName("T-0524: in a matching cluster member (which has no event log) a reference price is routed as a "
            + "phase change is: the shard's output")
    void aMembersReferencePriceIsRouted() {
        routed = true;
        instruments = new MatchingInstruments(this::processor);
        instruments.getOrCreate(MSFT);
        dispatch(buy(101, MSFT, PRICE));
        dispatch(sell(102, MSFT, PRICE));
        long before = session.count(EventType.PRICE_REFERENCE);

        dispatch(transition(MSFT, TradingState.HALTED, AuctionSubPhase.NONE));

        assertThat(session.count(EventType.PRICE_REFERENCE) - before).as("the broadcast slot: the shard's output")
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("no reference is emitted before the first trade")
    void noReferenceIsEmittedBeforeTheFirstTrade() {
        dispatch(transition(AAPL, TradingState.HALTED, AuctionSubPhase.NONE));
        assertThat(logged(EventType.PRICE_REFERENCE)).isEmpty();
        assertThat(logged(EventType.PHASE_CHANGE)).hasSize(1);
    }

    @Test
    @DisplayName("auction uncross reports uncrossing before the auto transition and its price")
    void auctionUncrossReportsUncrossingBeforeTheAutoTransitionAndItsPrice() {
        dispatch(transition(AAPL, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING));
        dispatch(buy(101, AAPL, PRICE));
        dispatch(sell(102, AAPL, PRICE));

        dispatch(transition(AAPL, TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING));

        List<MatchingEvent> phases = logged(EventType.PHASE_CHANGE);
        MatchingEvent uncrossing = phases.get(phases.size() - 2);
        MatchingEvent after = phases.get(phases.size() - 1);
        assertThat(uncrossing.execType()).isEqualTo(TradingState.INTRADAY_AUCTION.wireValue());
        assertThat(uncrossing.fillPrice()).isEqualTo(AuctionSubPhase.UNCROSSING.wireValue());
        assertThat(after.execType()).as("the last PHASE_CHANGE is the state the instrument is in")
                .isEqualTo(TradingState.CONTINUOUS.wireValue());
        assertThat(logged(EventType.PRICE_REFERENCE))
                .anyMatch(e -> e.execType() == InstrumentProcessor.PRICE_REFERENCE_AUCTION_UNCROSS
                        && e.fillPrice() == PRICE);
    }

    @Test
    @DisplayName("admin transition token is echoed on its phase change and untagged transitions carry none")
    void adminTransitionTokenIsEchoedOnItsPhaseChangeAndUntaggedTransitionsCarryNone() {
        dispatch(transition(AAPL, TradingState.HALTED, AuctionSubPhase.NONE).stopPrice(77L));
        dispatch(transition(AAPL, TradingState.CONTINUOUS, AuctionSubPhase.NONE));

        List<MatchingEvent> phases = logged(EventType.PHASE_CHANGE);
        assertThat(phases).extracting(MatchingEvent::leavesQuantity).containsExactly(77L, 0L);
    }

    @Test
    @DisplayName("start announces every instruments state once with a reference only for traded instruments")
    void startAnnouncesEveryInstrumentsStateOnceWithAReferenceOnlyForTradedInstruments() {
        dispatch(buy(101, MSFT, PRICE));
        dispatch(sell(102, MSFT, PRICE));
        dispatch(transition(AAPL, TradingState.HALTED, AuctionSubPhase.NONE));
        int phasesBefore = logged(EventType.PHASE_CHANGE).size();
        int referencesBefore = logged(EventType.PRICE_REFERENCE).size();

        instruments.start();
        instruments.start();

        List<MatchingEvent> phases = logged(EventType.PHASE_CHANGE);
        List<MatchingEvent> announced = phases.subList(phasesBefore, phases.size());
        assertThat(announced).extracting(MatchingEvent::orderId, MatchingEvent::execType, MatchingEvent::leavesQuantity)
                .containsExactly(
                        tuple((long) AAPL, TradingState.HALTED.wireValue(), 0L),
                        tuple((long) MSFT, TradingState.CONTINUOUS.wireValue(), 0L));
        List<MatchingEvent> references = logged(EventType.PRICE_REFERENCE);
        assertThat(references.subList(referencesBefore, references.size()))
                .extracting(MatchingEvent::orderId, MatchingEvent::fillPrice)
                .containsExactly(tuple((long) MSFT, PRICE));
    }

    @Test
    @DisplayName("instrument first seen after start is announced before its first command is applied")
    void instrumentFirstSeenAfterStartIsAnnouncedBeforeItsFirstCommandIsApplied() {
        instruments.start();
        int before = logged(EventType.PHASE_CHANGE).size();

        dispatch(transition(3, TradingState.HALTED, AuctionSubPhase.NONE));

        List<MatchingEvent> phases = logged(EventType.PHASE_CHANGE);
        assertThat(phases.subList(before, phases.size()))
                .extracting(MatchingEvent::orderId, MatchingEvent::execType)
                .containsExactly(
                        tuple(3L, TradingState.CONTINUOUS.wireValue()),
                        tuple(3L, TradingState.HALTED.wireValue()));
    }

    @Test
    @DisplayName("best prices are sent when a command changes them and not otherwise")
    void bestPricesAreSentWhenACommandChangesThemAndNotOtherwise() {
        dispatch(buy(101, AAPL, PRICE));
        dispatch(buy(102, AAPL, PRICE - 100));
        dispatch(sell(103, AAPL, PRICE + 500));

        assertThat(logged(EventType.BEST_PRICES))
                .extracting(MatchingEvent::orderId, MatchingEvent::fillPrice, MatchingEvent::fillQuantity)
                .as("a lower bid behind the best changes nothing")
                .containsExactly(
                        tuple((long) AAPL, PRICE, 0L),
                        tuple((long) AAPL, PRICE, PRICE + 500));
        assertThat(session.count(EventType.BEST_PRICES)).as("delivered to the session layer").isEqualTo(2L);
    }

    @Test
    @DisplayName("a trade that empties a side sends zero for it")
    void aTradeThatEmptiesASideSendsZeroForIt() {
        dispatch(buy(101, MSFT, PRICE));
        dispatch(sell(102, MSFT, PRICE));

        List<MatchingEvent> best = logged(EventType.BEST_PRICES);
        MatchingEvent last = best.get(best.size() - 1);
        assertThat(last.orderId()).isEqualTo((long) MSFT);
        assertThat(last.fillPrice()).as("no bid left").isZero();
        assertThat(last.fillQuantity()).as("no ask left").isZero();
    }

    @Test
    @DisplayName("start sends every instruments best prices as the book stands")
    void startSendsEveryInstrumentsBestPricesAsTheBookStands() {
        dispatch(buy(101, AAPL, PRICE));
        int before = logged(EventType.BEST_PRICES).size();

        instruments.start();

        List<MatchingEvent> best = logged(EventType.BEST_PRICES);
        assertThat(best.subList(before, best.size()))
                .extracting(MatchingEvent::orderId, MatchingEvent::fillPrice, MatchingEvent::fillQuantity)
                .containsExactly(tuple((long) AAPL, PRICE, 0L), tuple((long) MSFT, 0L, 0L));
    }

    @Test
    @DisplayName("no best prices in recovery mode")
    void noBestPricesInRecoveryMode() {
        instruments.setRecoveryMode(true);
        dispatch(buy(101, AAPL, PRICE));
        assertThat(logged(EventType.BEST_PRICES)).isEmpty();
    }

    @Test
    @DisplayName("nothing is announced in recovery mode")
    void nothingIsAnnouncedInRecoveryMode() {
        instruments.setRecoveryMode(true);
        instruments.start();
        assertThat(logged(EventType.PHASE_CHANGE)).isEmpty();
    }

    @Test
    @DisplayName("standby announces nothing until promoted then once")
    void standbyAnnouncesNothingUntilPromotedThenOnce() {
        lease = new FakeLease();
        instruments = new MatchingInstruments(this::processor);
        instruments.getOrCreate(AAPL);
        instruments.getOrCreate(MSFT);

        instruments.start();
        assertThat(logged(EventType.PHASE_CHANGE)).as("standby").isEmpty();

        lease.held = true;
        for (final InstrumentProcessor processor : instruments.all()) {
            processor.setPromotionPending();
            processor.pollPromotion();
        }
        instruments.start();

        assertThat(logged(EventType.PHASE_CHANGE)).extracting(MatchingEvent::orderId)
                .containsExactly((long) AAPL, (long) MSFT);
    }

    @Test
    @DisplayName("fills of different instruments get distinct ids carried in the event log")
    void fillsOfDifferentInstrumentsGetDistinctIdsCarriedInTheEventLog() {
        dispatch(buy(101, AAPL, PRICE));
        long aaplTrade = dispatch(sell(102, AAPL, PRICE));
        dispatch(buy(103, MSFT, PRICE));
        long msftTrade = dispatch(sell(104, MSFT, PRICE));

        List<MatchingEvent> fills = fills();
        assertThat(fills).extracting(MatchingEvent::orderId, MatchingEvent::fillId).containsExactlyInAnyOrder(
                tuple(101L, fillId(aaplTrade)), tuple(102L, fillId(aaplTrade)),
                tuple(103L, fillId(msftTrade)), tuple(104L, fillId(msftTrade)));
        assertThat(fillId(aaplTrade)).isNotEqualTo(fillId(msftTrade));
    }

    @Test
    @DisplayName("busting a fill of one instrument leaves another instruments fill even with equal per instrument "
            + "counts")
    void bustingAFillOfOneInstrumentLeavesAnotherInstrumentsFillEvenWithEqualPerInstrumentCounts() {
        AdminCommandProcessor admin = new AdminCommandProcessor(instruments, new FillEntryPool(16), 64, null);
        instruments.setInitializer(processor -> processor.setAdminCommandProcessor(admin));
        dispatch(buy(101, AAPL, PRICE));
        long aaplTrade = dispatch(sell(102, AAPL, PRICE));
        dispatch(buy(103, MSFT, PRICE));
        long msftTrade = dispatch(sell(104, MSFT, PRICE));
        // Before T-0209 both instruments' first fill was fill 1, and the second overwrote the first.
        assertThat(admin.fillIndex().keySet()).containsExactlyInAnyOrder(fillId(aaplTrade), fillId(msftTrade));

        admin.onCommand(++seq, new BustCommand(AdminCommandType.BUST_TRADE.wireValue(), fillId(msftTrade)));

        assertThat(admin.fillIndex().keySet()).containsExactly(fillId(aaplTrade));
        assertThat(logged(EventType.EXEC_REPORT)).filteredOn(e -> e.execType() == ExecType.BUST_CANCEL.wireValue())
                .extracting(MatchingEvent::orderId, MatchingEvent::fillId)
                .containsExactlyInAnyOrder(tuple(103L, fillId(msftTrade)), tuple(104L, fillId(msftTrade)));
    }

    @Test
    @DisplayName("replaying the command log regenerates the same fill ids and new commands continue past them")
    void replayingTheCommandLogRegeneratesTheSameFillIdsAndNewCommandsContinuePastThem() {
        AdminCommandProcessor admin = new AdminCommandProcessor(instruments, new FillEntryPool(16), 64, null);
        instruments.setInitializer(processor -> processor.setAdminCommandProcessor(admin));
        List<MatchingCommand> commands = List.of(buy(101, AAPL, PRICE), sell(102, AAPL, PRICE),
                buy(103, MSFT, PRICE), sell(104, MSFT, PRICE));
        commands.forEach(this::dispatch);
        java.util.Set<Long> before = new java.util.TreeSet<>(admin.fillIndex().keySet());

        // A restarted venue: fresh processors, the same commands replayed under the same seqNos.
        MatchingInstruments restarted = new MatchingInstruments(this::processor);
        AdminCommandProcessor restartedAdmin = new AdminCommandProcessor(restarted, new FillEntryPool(16), 64, null);
        restarted.setInitializer(processor -> processor.setAdminCommandProcessor(restartedAdmin));
        restarted.setRecoveryMode(true);
        for (int i = 0; i < commands.size(); i++) {
            restarted.dispatch(i + 1L, commands.get(i));
        }
        restarted.setRecoveryMode(false);
        assertThat(restartedAdmin.fillIndex().keySet()).containsExactlyInAnyOrderElementsOf(before);

        restarted.dispatch(5L, buy(105, AAPL, PRICE));
        restarted.dispatch(6L, sell(106, AAPL, PRICE));
        assertThat(restartedAdmin.fillIndex().keySet()).contains(fillId(6L))
                .allSatisfy(id -> assertThat(id).isLessThanOrEqualTo(fillId(6L)));
        assertThat(fillId(6L)).isGreaterThan(before.stream().max(Long::compare).orElseThrow());
    }

    @Test
    @DisplayName("a stop whose fill triggers another stop cascades without failing the command")
    void aStopWhoseFillTriggersAnotherStopCascadesWithoutFailingTheCommand() {
        // T-0210: the cascade re-entered StopList.checkTriggers, which reuses one list — the outer
        // loop over it then threw ConcurrentModificationException and aborted the command.
        dispatch(sell(201, AAPL, 101));
        dispatch(sell(202, AAPL, 102));
        dispatch(sell(203, AAPL, 103));
        dispatch(MatchingCommandFixtures.stopBuy(301, 101, 10).instrumentId(AAPL));
        dispatch(MatchingCommandFixtures.stopBuy(302, 102, 10).instrumentId(AAPL));

        dispatch(buy(101, AAPL, 101)); // trades at 101: triggers 301, whose fill at 102 triggers 302

        assertThat(session.execTypes(301)).contains(ExecType.FILL.wireValue());
        assertThat(session.execTypes(302)).contains(ExecType.FILL.wireValue());
    }

    // ------------------------------------------------------------------

    /// The fill id of the first fill of the command with sequence number `seqNo`.
    private static long fillId(final long seqNo) {
        return (seqNo << FillIdAllocator.FILL_BITS) | 1L;
    }

    private List<MatchingEvent> fills() {
        return logged(EventType.EXEC_REPORT).stream()
                .filter(e -> e.execType() == ExecType.FILL.wireValue()
                        || e.execType() == ExecType.PARTIAL_FILL.wireValue())
                .toList();
    }

    /// A bust / correct admin command for one fill.
    private record BustCommand(int commandType, long fillId) implements AdminCommand {
        @Override public int sessionId() { return 0; }
        @Override public int instrumentId() { return 0; }
        @Override public int firmId() { return 0; }
        @Override public int accountId() { return 0; }
        @Override public long parameter() { return 0L; }
        @Override public long correlationId() { return 0L; }
    }

    private long dispatch(final MatchingCommand command) {
        instruments.dispatch(++seq, command);
        return seq;
    }

    private List<MatchingEvent> logged(final EventType type) {
        List<MatchingEvent> events = new ArrayList<>();
        ExcerptTailer tailer = eventLog.queue().createTailer();
        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    break;
                }
                MutableMatchingEvent event = new MutableMatchingEvent();
                if (EventLogRecordCodec.decode(dc.wire().bytes(), event) && event.eventType() == type.wireValue()) {
                    events.add(event);
                }
            }
        }
        return events;
    }

    private static MutableMatchingCommand buy(final long orderId, final int instrumentId, final long price) {
        return MatchingCommandFixtures.limitBuy(orderId, price, 10).instrumentId(instrumentId);
    }

    private static MutableMatchingCommand breachLevel(final BreachAction action) {
        return new MutableMatchingCommand()
                .commandType(CommandType.BREACH_LEVEL.wireValue())
                .instrumentId(-1)
                .firmId(1)
                .side(BreachLimit.FIRM_RESTING_ORDERS.wireValue())
                .quantity(0b101L)
                .orderType(action.wireValue())
                .minQuantity(0x5EED_1234L)
                .stopPrice(250_000_000L)
                .price(40L);
    }

    private static MutableMatchingCommand sell(final long orderId, final int instrumentId, final long price) {
        return MatchingCommandFixtures.limitSell(orderId, price, 10).instrumentId(instrumentId);
    }

    private static MutableMatchingCommand transition(final int instrumentId, final TradingState state,
            final AuctionSubPhase subPhase) {
        return new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(instrumentId)
                .quantity(state.wireValue())
                .displayQuantity(subPhase.wireValue() + 1L);
    }

    @SuppressWarnings("unchecked")
    private InstrumentProcessor processor(final int instrumentId) {
        StopList stopList = new StopList(8, 16, new StopEntryPool(16), new ArrayDequePool<>(16, 4), 4);
        OrderManager orderManager = new OrderManager(64, new OrderStatePool(64), stopList);
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
        Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[4];
        Arrays.fill((Object[]) sessionTransports, session);
        InstrumentProcessor processor = new InstrumentProcessor(
                instrumentId, orderManager, EngineFixtures.defaultEngine(), stopList,
                new BookChangedBufferPool(8, 5),
                new InstrumentStateStore(instrumentId, TradingState.CONTINUOUS),
                new AuctionManager(MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, instrumentId),
                null, new PostCloseManager(PostCloseMode.NO_ENTRY, closingPriceStore), closingPriceStore,
                PostCloseMode.NO_ENTRY,
                (Transport<MatchingCommand, MatchingEvent>) (Transport<?, ?>) new RecordingTransport(),
                sessionTransports, null, lease,
                new TestSyntheticCommand(), eventLog, null);
        processor.setVenueEventsRouted(routed);
        return processor;
    }

    /// A lease this process holds or not.
    private static final class FakeLease implements LeaseManager {
        private boolean held;

        @Override
        public long tryAcquire() {
            return held ? 1L : -1L;
        }

        @Override
        public void heartbeat(final long fencingToken) {
        }

        @Override
        public void release(final long fencingToken) {
        }

        @Override
        public boolean isHeld() {
            return held;
        }

        @Override
        public long currentFencingToken() {
            return 1L;
        }
    }

    /// Records outbound (session) events: eventType, orderId, execType.
    private static final class RecordingTransport implements Transport<Object, Object> {
        private final List<long[]> events = new ArrayList<>();

        @Override
        public boolean send(final Object command) {
            MatchingEvent event = (MatchingEvent) command;
            events.add(new long[] {event.eventType(), event.orderId(), event.execType()});
            return true;
        }

        List<Integer> execTypes(final long orderId) {
            List<Integer> types = new ArrayList<>();
            for (final long[] e : events) {
                if (e[0] == EventType.EXEC_REPORT.wireValue() && e[1] == orderId) {
                    types.add((int) e[2]);
                }
            }
            return types;
        }

        long count(final EventType type) {
            return events.stream().filter(e -> e[0] == type.wireValue()).count();
        }

        @Override
        public @Nullable Object poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<Object> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }
}
