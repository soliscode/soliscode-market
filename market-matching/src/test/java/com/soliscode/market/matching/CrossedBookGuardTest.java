package com.soliscode.market.matching;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandLogReplayer;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0213 — the crossed-book rule (F-001 Rule 10) at the instrument level.
///
///   - Orders that cross rest while matching is off; nothing throws.
///   - Every route into a matching state (`CONTINUOUS`, `POST_CLOSE`) uncrosses the book first, and
///     is refused if the book cannot be uncrossed.
///   - A command that ends with the book crossed while matching is on is resolved, not thrown.
///   - A command log holding the sequence that once stopped the venue from booting replays to
///     the state the live venue reached.
@Tag("unit")
class CrossedBookGuardTest {

    private static final int INSTRUMENT = 1;
    private static final long BID = 105_0000L;
    private static final long ASK = 100_0000L;

    /// An auction strategy that never finds a crossing, standing in for a book the uncross
    /// cannot clear.
    private static final AuctionStrategy NO_UNCROSS = (bids, asks, referencePrice) -> {
        MutableAuctionResult result = new MutableAuctionResult();
        result.reset();
        return result;
    };

    /// The states matching is off in and that lead straight to `CONTINUOUS`.
    enum Route {
        PRE_OPEN, OPENING_AUCTION, INTRADAY_AUCTION, HALTED, SUSPENDED
    }

    @Test
    void ordersThatCross_restDuringAnAuctionCall_andAreAcknowledged() {
        Venue venue = new Venue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING));

        venue.apply(order(1, 0, BID, 10));
        venue.apply(order(2, 1, ASK, 10));

        assertThat(venue.execTypes(1)).containsExactly(ExecType.NEW.wireValue());
        assertThat(venue.execTypes(2)).containsExactly(ExecType.NEW.wireValue());
        assertThat(venue.engine().isCrossed()).as("an auction call collects crossing orders").isTrue();
        assertThat(venue.state()).isEqualTo(TradingState.INTRADAY_AUCTION);
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void enteringContinuous_uncrossesTheBookFirst(final Route route) {
        Venue venue = crossedVenue(route);

        venue.apply(transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isCrossed()).isFalse();
        assertThat(venue.engine().isMatchingEnabled()).isTrue();
        assertThat(venue.fills(1)).as("the bid traded in the uncross").isEqualTo(10);
        assertThat(venue.fills(2)).as("the ask traded in the uncross").isEqualTo(10);
        // Continuous trading carries on: the order the venue once choked on is just an order.
        venue.apply(order(3, 0, 90_0000L, 5));
        assertThat(venue.execTypes(3)).containsExactly(ExecType.NEW.wireValue());
        assertThat(venue.engine().bids().bestPrice()).isEqualTo(90_0000L);
    }

    /// The admin processor's own resume command (not the sequenced state transition the admin
    /// API sends) takes the same route.
    @Test
    void anAdminResume_uncrossesTheBookFirst() {
        Venue venue = crossedVenue(Route.HALTED);

        venue.admin.onCommand(0L, new ResumeCommand());

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isMatchingEnabled()).isTrue();
        assertThat(venue.engine().isCrossed()).isFalse();
        assertThat(venue.fills(1)).isEqualTo(10);
    }

    @Test
    void enteringPostClose_fromAClosingCall_uncrossesTheBookFirst() {
        Venue venue = new Venue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(transition(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING));
        venue.apply(order(1, 0, BID, 10));
        venue.apply(order(2, 1, ASK, 10));

        venue.apply(transition(TradingState.POST_CLOSE, AuctionSubPhase.NONE));

        assertThat(venue.state()).isEqualTo(TradingState.POST_CLOSE);
        assertThat(venue.engine().isCrossed()).isFalse();
        assertThat(venue.fills(1)).isEqualTo(10);
    }

    @Test
    void anAuctionUncross_leavesNoCross_forContinuousTrading() {
        Venue venue = crossedVenue(Route.INTRADAY_AUCTION);

        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isCrossed()).isFalse();
        assertThat(venue.fills(1)).isEqualTo(10);
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void enteringContinuous_isRefused_whenTheBookCannotBeUncrossed(final Route route) {
        Venue venue = crossedVenue(route, NO_UNCROSS);
        TradingState before = venue.state();

        venue.apply(transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE));

        assertThat(venue.state()).as("the transition is refused").isEqualTo(before);
        assertThat(venue.engine().isMatchingEnabled()).isFalse();
        assertThat(venue.engine().isCrossed()).isTrue();
    }

    @Test
    void anAuctionThatCannotUncross_endsHalted_notInContinuous() {
        Venue venue = crossedVenue(Route.INTRADAY_AUCTION, NO_UNCROSS);

        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING));

        assertThat(venue.state()).isEqualTo(TradingState.HALTED);
        assertThat(venue.engine().isMatchingEnabled()).isFalse();
    }

    /// The check itself, for a cross that was in the book before the command (which only a venue
    /// fault can produce): the command's order is cancelled with the reason, the instrument is
    /// halted, and resuming it uncrosses the book.
    @Test
    void aCommandThatFindsTheBookCrossed_isCancelled_andTheInstrumentHalts_thenResumes() {
        Venue venue = new Venue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.engine().bids().insert(new OrderEntry().orderId(98L).price(BID).quantity(10L).entryNanos(1));
        venue.engine().asks().insert(new OrderEntry().orderId(99L).price(ASK).quantity(10L).entryNanos(2));

        venue.apply(order(3, 0, 90_0000L, 5));

        assertThat(venue.execTypes(3)).containsExactly(ExecType.NEW.wireValue(), ExecType.CANCELLED.wireValue());
        assertThat(venue.reasons(3)).contains(RefusalReason.BOOK_INVARIANT.wireValue());
        assertThat(venue.processor().orderManager.getState(3)).as("the order is not left open").isNull();
        assertThat(venue.engine().bids().bestPrice()).as("it is not left in the book").isEqualTo(BID);
        assertThat(venue.state()).isEqualTo(TradingState.HALTED);

        venue.apply(transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isCrossed()).isFalse();
    }

    /// The sequence that stopped the venue from booting (suite run 2026-10-07): an auction call
    /// collects a bid at 105 and an ask at 100, the instrument is put straight back into
    /// continuous trading, and another order follows. Recovery replays that command log and ends
    /// in the state the live venue reached.
    @Test
    void recovery_replaysTheCrossedBookSequence_toTheLiveState(final @TempDir Path dir) {
        List<MatchingCommand> log = List.of(
                transition(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING),
                order(1, 0, BID, 10),
                order(2, 1, ASK, 10),
                transition(TradingState.HALTED, AuctionSubPhase.NONE),
                transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE),
                order(3, 0, 90_0000L, 5),
                order(4, 1, 110_0000L, 5));
        Venue live = new Venue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        for (MatchingCommand command : log) {
            live.apply(command);
        }
        assertThat(live.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(live.fills(1)).isEqualTo(10);

        Venue recovered = new Venue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        EventLogWriter eventLog = new EventLogWriter(dir.resolve("events").toString());
        try {
            MatchingRecoveryCoordinator coordinator = new MatchingRecoveryCoordinator(
                    null, new ListReplayer(log), eventLog, recovered.router());
            coordinator.recover();
            assertThat(coordinator.isRecovered()).isTrue();
        } finally {
            eventLog.close();
        }

        assertThat(recovered.canonical()).as("the recovered venue is in the live venue's state")
                .isEqualTo(live.canonical());
        assertThat(recovered.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(recovered.engine().isCrossed()).isFalse();
        // And it trades on from there as the live venue does.
        MatchingCommand next = order(5, 0, 110_0000L, 5);
        live.events.clear();
        live.apply(next);
        recovered.apply(next);
        assertThat(recovered.eventStrings()).isEqualTo(live.eventStrings()).isNotEmpty();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Venue crossedVenue(final Route route) {
        return crossedVenue(route, MaxVolumeAuctionStrategy.INSTANCE);
    }

    /// A venue whose book holds a bid at 105 and an ask at 100, in `route`'s state.
    private static Venue crossedVenue(final Route route, final AuctionStrategy strategy) {
        Venue venue;
        switch (route) {
            case PRE_OPEN -> venue = new Venue(TradingState.PRE_OPEN, strategy);
            case OPENING_AUCTION -> {
                venue = new Venue(TradingState.PRE_OPEN, strategy);
                venue.apply(transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING));
            }
            default -> {
                venue = new Venue(TradingState.CONTINUOUS, strategy);
                venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING));
            }
        }
        venue.apply(order(1, 0, BID, 10));
        venue.apply(order(2, 1, ASK, 10));
        if (route == Route.HALTED || route == Route.SUSPENDED) {
            venue.apply(transition(TradingState.valueOf(route.name()), AuctionSubPhase.NONE));
        }
        assertThat(venue.state()).isEqualTo(TradingState.valueOf(route.name()));
        assertThat(venue.engine().isCrossed()).isTrue();
        return venue;
    }

    private static MutableMatchingCommand order(final long orderId, final int side, final long price,
            final long qty) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(INSTRUMENT).orderId(orderId).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(qty).accountId((int) orderId).firmId((int) orderId);
    }

    private static MutableMatchingCommand transition(final TradingState state, final AuctionSubPhase subPhase) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT).quantity(state.wireValue()).displayQuantity(subPhase.wireValue() + 1L);
    }

    /// An admin `RESUME_INSTRUMENT` for the instrument.
    private record ResumeCommand() implements AdminCommand {
        @Override public int commandType() { return AdminCommandType.RESUME_INSTRUMENT.wireValue(); }
        @Override public int sessionId() { return 0; }
        @Override public int instrumentId() { return INSTRUMENT; }
        @Override public int firmId() { return 0; }
        @Override public int accountId() { return 0; }
        @Override public long parameter() { return 0L; }
        @Override public long correlationId() { return 0L; }
    }

    /// Replays a fixed list of commands, numbered from 1.
    private record ListReplayer(List<MatchingCommand> commands) implements CommandLogReplayer {
        @Override
        public long replay(final long startSeqNo, final ReplayCallback callback) {
            long replayed = 0;
            for (int i = 0; i < commands.size(); i++) {
                if (i + 1L >= startSeqNo) {
                    callback.onCommand(i + 1L, commands.get(i));
                    replayed++;
                }
            }
            return replayed;
        }

        @Override
        public void close() {
        }
    }

    /// One instrument's matching venue; every event it emits is recorded.
    private static final class Venue {
        private final List<long[]> events = new ArrayList<>();
        private final TradingState initialState;
        private final AuctionStrategy strategy;
        private final MatchingInstruments instruments = new MatchingInstruments(this::newProcessor);
        private final AdminCommandProcessor admin =
                new AdminCommandProcessor(instruments, new FillEntryPool(64), 64, null);

        Venue(final TradingState initialStateArg, final AuctionStrategy strategyArg) {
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

        List<Integer> execTypes(final long orderId) {
            return events.stream().filter(e -> e[0] == 1 && e[1] == orderId).map(e -> (int) e[2]).toList();
        }

        List<Integer> reasons(final long orderId) {
            return events.stream().filter(e -> e[0] == 1 && e[1] == orderId).map(e -> (int) e[5]).toList();
        }

        long fills(final long orderId) {
            return events.stream().filter(e -> e[0] == 1 && e[1] == orderId
                    && (e[2] == ExecType.FILL.wireValue() || e[2] == ExecType.PARTIAL_FILL.wireValue()))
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
    }

    /// Records every event a venue emits: type, order, exec type, price, quantity, refusal reason.
    private static final class Recorder implements Transport<Object, Object> {
        private final List<long[]> events;

        Recorder(final List<long[]> eventsArg) {
            this.events = eventsArg;
        }

        @Override
        public boolean send(final Object message) {
            if (message instanceof MatchingEvent event) {
                events.add(new long[] {event.eventType(), event.orderId(), event.execType(), event.fillPrice(),
                        event.fillQuantity(), event.refusalReason(), event.leavesQuantity()});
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
