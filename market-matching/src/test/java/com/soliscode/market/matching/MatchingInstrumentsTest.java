/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0202 — per-instrument matching: each instrument has its own book and trading state, and
/// `MatchingInstruments` / `MatchingShard` dispatch every command to exactly the right processor.
@Tag("unit")
class MatchingInstrumentsTest {

    private static final int AAPL = 1;
    private static final int MSFT = 2;
    private static final long PRICE = 100_0000L;

    private final RecordingTransport session = new RecordingTransport();

    // ------------------------------------------------------------------
    // The defect: orders in different instruments must never match
    // ------------------------------------------------------------------

    @Test
    @DisplayName("orders in different instruments never match")
    void ordersInDifferentInstrumentsNeverMatch() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);

        instruments.dispatch(1, buy(101, AAPL, PRICE, 10));
        instruments.dispatch(2, sell(102, MSFT, PRICE, 10));

        assertThat(session.execTypes(101)).containsExactly(ExecType.NEW.wireValue());
        assertThat(session.execTypes(102)).containsExactly(ExecType.NEW.wireValue());
        assertThat(book(instruments, AAPL).bids().bestPrice()).isEqualTo(PRICE);
        assertThat(book(instruments, MSFT).asks().bestPrice()).isEqualTo(PRICE);
    }

    @Test
    @DisplayName("orders in the same instrument still match")
    void ordersInTheSameInstrumentStillMatch() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);

        instruments.dispatch(1, buy(101, AAPL, PRICE, 10));
        instruments.dispatch(2, sell(102, AAPL, PRICE, 10));

        assertThat(session.execTypes(102)).contains(ExecType.FILL.wireValue());
        assertThat(session.execTypes(101)).contains(ExecType.FILL.wireValue());
    }

    // ------------------------------------------------------------------
    // Trading state is per instrument
    // ------------------------------------------------------------------

    @Test
    @DisplayName("state transition changes only its instrument and phase change carries the real instrument id")
    void stateTransitionChangesOnlyItsInstrumentAndPhaseChangeCarriesTheRealInstrumentId() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);
        instruments.getOrCreate(AAPL);
        instruments.getOrCreate(MSFT);

        instruments.dispatch(1, stateTransition(MSFT, TradingState.HALTED));

        assertThat(state(instruments, MSFT)).isEqualTo(TradingState.HALTED);
        assertThat(state(instruments, AAPL)).isEqualTo(TradingState.CONTINUOUS);
        assertThat(session.phaseChangeInstruments()).containsExactly((long) MSFT);

        instruments.dispatch(2, buy(201, AAPL, PRICE, 1));
        instruments.dispatch(3, buy(202, MSFT, PRICE, 1));
        assertThat(session.execTypes(201)).containsExactly(ExecType.NEW.wireValue());
        assertThat(session.execTypes(202)).containsExactly(ExecType.REJECTED.wireValue());
    }

    @Test
    @DisplayName("state transition for all instruments reaches every instrument")
    void stateTransitionForAllInstrumentsReachesEveryInstrument() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);
        instruments.getOrCreate(AAPL);
        instruments.getOrCreate(MSFT);

        instruments.dispatch(1, stateTransition(-1, TradingState.HALTED));

        assertThat(state(instruments, AAPL)).isEqualTo(TradingState.HALTED);
        assertThat(state(instruments, MSFT)).isEqualTo(TradingState.HALTED);
        assertThat(session.phaseChangeInstruments()).containsExactlyInAnyOrder((long) AAPL, (long) MSFT);
    }

    @Test
    @DisplayName("admin halt transitions only that instrument")
    void adminHaltTransitionsOnlyThatInstrument() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);
        instruments.getOrCreate(AAPL);
        instruments.getOrCreate(MSFT);
        AdminCommandProcessor admin = new AdminCommandProcessor(instruments, null, 0, null);

        admin.onCommand(0L, adminCommand(AdminCommandType.HALT_INSTRUMENT, MSFT));

        assertThat(state(instruments, MSFT)).isEqualTo(TradingState.HALTED);
        assertThat(state(instruments, AAPL)).isEqualTo(TradingState.CONTINUOUS);
    }

    // ------------------------------------------------------------------
    // Dispatch
    // ------------------------------------------------------------------

    @Test
    @DisplayName("fan out commands reach every instrument")
    void fanOutCommandsReachEveryInstrument() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);
        instruments.dispatch(1, buy(101, AAPL, PRICE, 10));
        instruments.dispatch(2, buy(102, MSFT, PRICE, 10));

        MutableMatchingCommand cancelAll = MatchingCommandFixtures.cancelAll(1);
        instruments.dispatch(3, cancelAll);

        assertThat(session.execTypes(101)).contains(ExecType.CANCELLED.wireValue());
        assertThat(session.execTypes(102)).contains(ExecType.CANCELLED.wireValue());
    }

    @Test
    @DisplayName("a market data refresh writes the trading state of each instrument that trades here only")
    void aMarketDataRefreshWritesTheTradingStateOfEachInstrumentThatTradesHereOnly() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);
        List<Integer> refreshed = new ArrayList<>();
        instruments.setInitializer(processor -> processor.setMatchingEventListener(new MatchingEventListener() {
            @Override
            public void onSecurityState(final int instrumentId, final TradingState state, final int reasonCode,
                    final long eventTimeNanos) {
                refreshed.add(instrumentId);
            }
        }));
        instruments.getOrCreate(3);
        instruments.getOrCreate(1);
        instruments.getOrCreate(2);
        instruments.getOrCreate(4);
        instruments.restoreMigrationState(new int[] {4}, new int[] {2}); // 4 has left, 2 is arriving

        instruments.refreshMarketData();

        assertThat(refreshed).as("in instrument order").containsExactly(1, 3);
    }

    @Test
    @DisplayName("unknown instrument gets a processor on first sight")
    void unknownInstrumentGetsAProcessorOnFirstSight() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);
        assertThat(instruments.processor(501)).isNull();

        instruments.dispatch(1, buy(101, 501, PRICE, 1));

        assertThat(instruments.processor(501)).isNotNull();
        assertThat(session.execTypes(101)).containsExactly(ExecType.NEW.wireValue());
    }

    @Test
    @DisplayName("without a factory an unknown instrument is dropped")
    void withoutAFactoryAnUnknownInstrumentIsDropped() {
        MatchingInstruments instruments = MatchingInstruments.of(processor(AAPL));

        instruments.dispatch(1, buy(101, MSFT, PRICE, 1));

        assertThat(session.execTypes(101)).isEmpty();
        assertThat(instruments.processor(MSFT)).isNull();
    }

    @Test
    @DisplayName("new processors inherit recovery mode and initializer")
    void newProcessorsInheritRecoveryModeAndInitializer() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);
        List<Integer> initialized = new ArrayList<>();
        instruments.setInitializer(p -> initialized.add(p.instrumentId));
        instruments.setRecoveryMode(true);

        instruments.dispatch(1, buy(101, AAPL, PRICE, 1));

        assertThat(initialized).containsExactly(AAPL);
        // recovery mode suppresses session delivery
        assertThat(session.execTypes(101)).isEmpty();
    }

    @Test
    @DisplayName("shard numbers logs and dispatches each command continuing after replay")
    void shardNumbersLogsAndDispatchesEachCommandContinuingAfterReplay() {
        MatchingInstruments instruments = new MatchingInstruments(this::processor);
        instruments.dispatch(41, buy(101, AAPL, PRICE, 1)); // e.g. the last replayed command
        List<Long> logged = new ArrayList<>();
        MatchingCommandLogger logger = (seqNo, command) -> logged.add(seqNo);
        MatchingShard shard = new MatchingShard(0, instruments, new NoopTransport(), logger);

        shard.onCommand(buy(102, MSFT, PRICE, 1));
        shard.onCommand(buy(103, AAPL, PRICE, 1));

        assertThat(logged).containsExactly(42L, 43L);
        assertThat(instruments.lastSequence()).isEqualTo(43L);
        assertThat(session.execTypes(102)).containsExactly(ExecType.NEW.wireValue());
        assertThat(session.execTypes(103)).containsExactly(ExecType.NEW.wireValue());
    }

    // ------------------------------------------------------------------
    // Fixture
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private InstrumentProcessor processor(final int instrumentId) {
        StopList stopList = new StopList(8, 16, new StopEntryPool(16), new ArrayDequePool<>(16, 4), 4);
        OrderManager orderManager = new OrderManager(64, new OrderStatePool(64), stopList);
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
        Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[4];
        Arrays.fill((Object[]) sessionTransports, session);
        return new InstrumentProcessor(
                instrumentId,
                orderManager,
                EngineFixtures.defaultEngine(),
                stopList,
                new BookChangedBufferPool(8, 5),
                new InstrumentStateStore(instrumentId, TradingState.CONTINUOUS),
                new AuctionManager(MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, instrumentId),
                null,
                new PostCloseManager(PostCloseMode.NO_ENTRY, closingPriceStore),
                closingPriceStore,
                PostCloseMode.NO_ENTRY,
                new NoopTransport(),
                sessionTransports,
                null,
                null,
                syntheticCommand(),
                null, null);
    }

    private static ClobMatchingEngine book(final MatchingInstruments instruments, final int instrumentId) {
        InstrumentProcessor processor = instruments.processor(instrumentId);
        assertThat(processor).isNotNull();
        return processor.matchingEngine;
    }

    private static TradingState state(final MatchingInstruments instruments, final int instrumentId) {
        InstrumentStateStore store = instruments.stateStore(instrumentId);
        assertThat(store).isNotNull();
        return store.getState();
    }

    private static MutableMatchingCommand buy(final long orderId, final int instrumentId, final long price,
            final long qty) {
        return MatchingCommandFixtures.limitBuy(orderId, price, qty).instrumentId(instrumentId);
    }

    private static MutableMatchingCommand sell(final long orderId, final int instrumentId, final long price,
            final long qty) {
        return MatchingCommandFixtures.limitSell(orderId, price, qty).instrumentId(instrumentId);
    }

    private static MutableMatchingCommand stateTransition(final int instrumentId, final TradingState target) {
        return new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(instrumentId)
                .quantity(target.wireValue());
    }

    private static AdminCommand adminCommand(final AdminCommandType type, final int instrumentId) {
        return new AdminCommand() {
            @Override public int commandType()    { return type.wireValue(); }
            @Override public int sessionId()      { return 0; }
            @Override public int instrumentId()   { return instrumentId; }
            @Override public int firmId()         { return 0; }
            @Override public int accountId()      { return 0; }
            @Override public long parameter()     { return 0L; }
            @Override public long correlationId() { return 1L; }
        };
    }

    /// Only stop triggers and AON re-evaluation use the synthetic command; these tests do neither.
    private static SyntheticMatchingCommand syntheticCommand() {
        return (SyntheticMatchingCommand) Proxy.newProxyInstance(
                SyntheticMatchingCommand.class.getClassLoader(),
                new Class<?>[] {SyntheticMatchingCommand.class},
                (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    if (type == SyntheticMatchingCommand.class) {
                        return proxy;
                    } else if (type == int.class) {
                        return 0;
                    } else if (type == long.class) {
                        return 0L;
                    } else if (type == boolean.class) {
                        return false;
                    } else if (type == byte.class) {
                        return (byte) 0;
                    } else if (type == String.class || type == CharSequence.class) {
                        return "";
                    }
                    return null;
                });
    }

    /// Records the (eventType, orderId, execType) of each outbound event — the processor reuses
    /// its event objects, so they are copied on send.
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

        List<Long> phaseChangeInstruments() {
            List<Long> ids = new ArrayList<>();
            for (final long[] e : events) {
                if (e[0] == EventType.PHASE_CHANGE.wireValue()) {
                    ids.add(e[1]);
                }
            }
            return ids;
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

    private static final class NoopTransport implements Transport<MatchingCommand, MatchingEvent> {
        @Override
        public boolean send(final MatchingCommand command) {
            return true;
        }

        @Override
        public @Nullable MatchingEvent poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<MatchingEvent> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }
}
