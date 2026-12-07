/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.UnavailableRefAction;

/// One instrument's matching venue for unit tests: a real `InstrumentProcessor` behind a
/// `MatchingInstruments` registry, with every event it emits recorded as
/// `{eventType, orderId, execType, fillPrice, fillQuantity, refusalReason, leavesQuantity,
/// cumulativeQuantity, fillId, instrumentId, side, accountId}`.
final class TestVenue {

    static final int INSTRUMENT = 1;

    final List<long[]> events = new ArrayList<>();
    /// T-0606: each recorded event's `ClOrdID`, at the same index as in [#events].
    final List<String> clOrdIds = new ArrayList<>();
    /// T-0606: each recorded event's execution time (wall-clock off a cluster, so kept out of [#events], which
    /// replay tests compare).
    final List<Long> times = new ArrayList<>();
    final MatchingInstruments instruments = new MatchingInstruments(this::newProcessor);
    final AdminCommandProcessor admin;

    private final TradingState initialState;
    private final AuctionStrategy strategy;
    private final @Nullable ClobMatchingEngine engine;
    private final int capacity;
    private final boolean pegs;

    TestVenue(final TradingState initialStateArg, final AuctionStrategy strategyArg) {
        this(initialStateArg, strategyArg, null, 64, false);
    }

    /// A venue with its own engine, order capacity, and optionally peg support (every peg type,
    /// tick size 1).
    ///
    /// @param initialStateArg the instrument's first trading state
    /// @param strategyArg the auction strategy
    /// @param engineArg the matching engine, or `null` for the default one
    /// @param capacityArg how many orders, stops and fills the venue holds
    /// @param pegsArg whether peg orders are supported
    TestVenue(final TradingState initialStateArg, final AuctionStrategy strategyArg,
            final @Nullable ClobMatchingEngine engineArg, final int capacityArg, final boolean pegsArg) {
        this.initialState = initialStateArg;
        this.strategy = strategyArg;
        this.engine = engineArg;
        this.capacity = capacityArg;
        this.pegs = pegsArg;
        this.admin = new AdminCommandProcessor(instruments, new FillEntryPool(capacityArg), capacityArg, null);
        instruments.setInitializer(processor -> processor.setAdminCommandProcessor(admin));
        instruments.getOrCreate(INSTRUMENT);
    }

    void apply(final MatchingCommand command) {
        instruments.dispatch(instruments.lastSequence() + 1, command);
    }

    InstrumentRouter router() {
        return new InstrumentRouter(instruments, admin);
    }

    InstrumentProcessor processor() {
        return instruments.all()[0];
    }

    ClobMatchingEngine engine() {
        return processor().matchingEngine;
    }

    TradingState state() {
        return processor().stateStore().getState();
    }

    /// The events of one order, in order.
    List<long[]> eventsOf(final long orderId) {
        return events.stream().filter(e -> e[0] == 1 && e[1] == orderId).toList();
    }

    List<Integer> execTypes(final long orderId) {
        return eventsOf(orderId).stream().map(e -> (int) e[2]).toList();
    }

    List<Integer> reasons(final long orderId) {
        return eventsOf(orderId).stream().map(e -> (int) e[5]).toList();
    }

    long fills(final long orderId) {
        return eventsOf(orderId).stream()
                .filter(e -> e[2] == ExecType.FILL.wireValue() || e[2] == ExecType.PARTIAL_FILL.wireValue())
                .mapToLong(e -> e[4]).sum();
    }

    List<String> eventStrings() {
        return events.stream().map(Arrays::toString).toList();
    }

    byte[] canonical() {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        VenueSnapshots.write(out, instruments.lastSequence(), instruments, admin);
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private InstrumentProcessor newProcessor(final int instrumentId) {
        StopList stopList = new StopList(8, 16, new StopEntryPool(16), new ArrayDequePool<>(16, 4), 4);
        OrderManager orderManager = new OrderManager(capacity, new OrderStatePool(capacity), stopList);
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
        Recorder recorder = new Recorder(events, clOrdIds, times);
        Transport<MatchingCommand, MatchingEvent>[] sessions = new Transport[2];
        Arrays.fill((Object[]) sessions, recorder);
        InstrumentProcessor processor = new InstrumentProcessor(
                instrumentId, orderManager, engine != null ? engine : EngineFixtures.defaultEngine(), stopList,
                new BookChangedBufferPool(8, 5),
                new InstrumentStateStore(instrumentId, initialState),
                new AuctionManager(strategy, closingPriceStore, instrumentId),
                null,
                new PostCloseManager(PostCloseMode.NO_ENTRY, closingPriceStore), closingPriceStore,
                PostCloseMode.NO_ENTRY,
                (Transport<MatchingCommand, MatchingEvent>) (Transport<?, ?>) recorder,
                sessions, null, null, new TestSyntheticCommand(), null, null, null, EntryPolicy.STRICT, 64);
        if (pegs) {
            processor.initPegSupport(new PegConfig(true,
                    Set.of(PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue(), PegType.MID_PEG.wireValue(),
                            PegType.MARKET_PEG.wireValue(), PegType.LAST_PEG.wireValue()),
                    OffsetMode.NO_OFFSET, UnavailableRefAction.ACCEPT_AND_HOLD, NonContPhaseAction.HOLD_DORMANT, 8),
                    new DormantPegList(capacity, new DormantEntryPool(capacity)), capacity, 1L);
        }
        return processor;
    }

    /// Records every event a venue emits.
    private static final class Recorder implements Transport<Object, Object> {
        private final List<long[]> events;
        private final List<String> clOrdIds;
        private final List<Long> times;

        Recorder(final List<long[]> eventsArg, final List<String> clOrdIdsArg, final List<Long> timesArg) {
            this.events = eventsArg;
            this.clOrdIds = clOrdIdsArg;
            this.times = timesArg;
        }

        @Override
        public boolean send(final Object message) {
            if (message instanceof MatchingEvent event) {
                events.add(new long[] {event.eventType(), event.orderId(), event.execType(), event.fillPrice(),
                        event.fillQuantity(), event.refusalReason(), event.leavesQuantity(),
                        event.cumulativeQuantity(), event.fillId(), event.instrumentId(), event.side(),
                        event.accountId(), event.firmId(), event.execInstFlags()});
                clOrdIds.add(event.clOrdId());
                times.add(event.executionTimestampNs());
            }
            return true;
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
