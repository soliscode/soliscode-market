package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;

/// One instrument's matching venue for unit tests: a real `InstrumentProcessor` behind a
/// `MatchingInstruments` registry, with every event it emits recorded as
/// `{eventType, orderId, execType, fillPrice, fillQuantity, refusalReason, leavesQuantity,
/// cumulativeQuantity}`.
final class TestVenue {

    static final int INSTRUMENT = 1;

    final List<long[]> events = new ArrayList<>();
    final MatchingInstruments instruments = new MatchingInstruments(this::newProcessor);
    final AdminCommandProcessor admin = new AdminCommandProcessor(instruments, new FillEntryPool(64), 64, null);

    private final TradingState initialState;
    private final AuctionStrategy strategy;

    TestVenue(final TradingState initialStateArg, final AuctionStrategy strategyArg) {
        this.initialState = initialStateArg;
        this.strategy = strategyArg;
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
        OrderManager orderManager = new OrderManager(64, new OrderStatePool(64), stopList);
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
        Recorder recorder = new Recorder(events);
        Transport<MatchingCommand, MatchingEvent>[] sessions = new Transport[2];
        Arrays.fill((Object[]) sessions, recorder);
        return new InstrumentProcessor(
                instrumentId, orderManager, EngineFixtures.defaultEngine(), stopList,
                new BookChangedBufferPool(8, 5),
                new InstrumentStateStore(instrumentId, initialState),
                new AuctionManager(strategy, closingPriceStore, instrumentId),
                null,
                new PostCloseManager(PostCloseMode.NO_ENTRY, closingPriceStore), closingPriceStore,
                PostCloseMode.NO_ENTRY,
                (Transport<MatchingCommand, MatchingEvent>) (Transport<?, ?>) recorder,
                sessions, null, null, new TestSyntheticCommand(), null, null, null, EntryPolicy.STRICT, 64);
    }

    /// Records every event a venue emits.
    private static final class Recorder implements Transport<Object, Object> {
        private final List<long[]> events;

        Recorder(final List<long[]> eventsArg) {
            this.events = eventsArg;
        }

        @Override
        public boolean send(final Object message) {
            if (message instanceof MatchingEvent event) {
                events.add(new long[] {event.eventType(), event.orderId(), event.execType(), event.fillPrice(),
                        event.fillQuantity(), event.refusalReason(), event.leavesQuantity(),
                        event.cumulativeQuantity()});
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
