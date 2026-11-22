/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CircuitBreakerReference;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0210 — restoring a venue snapshot and replaying the rest of the command log gives exactly the
/// state, and then the behaviour, of replaying the whole log.
///
/// A scenario over two instruments exercises every structure a snapshot carries: resting levels in
/// time priority, an iceberg with a pending DISPLAY_FIRST refill, stops, an All-Or-None order, pegs
/// (active and dormant), an intraday auction collecting orders, partial fills, cancels,
/// priority-keeping and priority-losing replaces, a firm kill switch and the bustable-fill index.
/// For **every** cut point `S`, venue A applies the whole scenario, venue B applies it up to `S` and
/// is snapshotted, and venue C restores that snapshot and applies the rest. A and C must then have
/// byte-identical canonical snapshots, and must emit the same events for the same further commands
/// (auction uncross, stop-triggering sweeps, a bust, a mass cancel).
@Tag("unit")
class VenueSnapshotEquivalenceTest {

    private static final int I1 = 1;
    private static final int I2 = 2;

    @Test
    @DisplayName("restore then replay equals full replay at every cut point")
    void restoreThenReplayEqualsFullReplayAtEveryCutPoint() {
        List<MatchingCommand> scenario = scenario();
        Venue full = new Venue();
        for (int i = 0; i < scenario.size(); i++) {
            full.apply(i + 1L, scenario.get(i));
        }
        byte[] expected = full.canonical();
        Coverage coverage = new Coverage();

        for (int cut = 0; cut <= scenario.size(); cut++) {
            Venue before = new Venue();
            for (int i = 0; i < cut; i++) {
                before.apply(i + 1L, scenario.get(i));
            }
            coverage.record(before);
            Venue restored = new Venue();
            restored.restore(before.snapshot());
            for (int i = cut; i < scenario.size(); i++) {
                restored.apply(i + 1L, scenario.get(i));
            }
            assertThat(restored.canonical()).as("canonical state after restoring at seqNo %d", cut)
                    .isEqualTo(expected);
        }
        // Some snapshot was taken while each structure it has to carry was non-empty.
        assertThat(coverage).extracting("stops", "aon", "activePegs", "dormantPegs", "auction", "fills")
                .containsOnly(true);
    }

    /// Which structures some snapshotted venue held.
    private static final class Coverage {
        private boolean stops;
        private boolean aon;
        private boolean activePegs;
        private boolean dormantPegs;
        private boolean auction;
        private boolean fills;

        void record(final Venue venue) {
            for (final InstrumentProcessor processor : venue.instruments.all()) {
                stops |= processor.orderManager.getState(301) != null;
                OrderState aonState = processor.orderManager.getState(401);
                aon |= aonState != null && aonState.aonResting();
                activePegs |= Arrays.stream(processor.pegIndexSizes).sum() > 0;
                dormantPegs |= processor.dormantPegList.totalSize() > 0;
                auction |= processor.stateStore().getState() == TradingState.INTRADAY_AUCTION;
            }
            fills |= !venue.admin.fillIndex().isEmpty();
        }
    }

    @Test
    @DisplayName("a restored venue behaves like the fully replayed one")
    void aRestoredVenueBehavesLikeTheFullyReplayedOne() {
        List<MatchingCommand> scenario = scenario();
        int cut = scenario.size() / 2;
        Venue full = new Venue();
        Venue before = new Venue();
        for (int i = 0; i < scenario.size(); i++) {
            full.apply(i + 1L, scenario.get(i));
            if (i < cut) {
                before.apply(i + 1L, scenario.get(i));
            }
        }
        Venue restored = new Venue();
        restored.restore(before.snapshot());
        for (int i = cut; i < scenario.size(); i++) {
            restored.apply(i + 1L, scenario.get(i));
        }

        long seq = scenario.size();
        List<MatchingCommand> further = List.of(
                transition(I2, TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING),
                order(701, I1, 1, 94, 60, 1, 1, OrderType.LIMIT),
                order(702, I1, 0, 107, 80, 3, 1, OrderType.LIMIT),
                cancel(501, I1),
                new MutableMatchingCommand().commandType(CommandType.CANCEL_ALL.wireValue()).instrumentId(-1)
                        .sessionId(OrderManager.ALL_SESSIONS_SENTINEL));
        for (final MatchingCommand command : further) {
            seq++;
            full.events.clear();
            restored.events.clear();
            full.apply(seq, command);
            restored.apply(seq, command);
            assertThat(sorted(restored.events)).as("events of further command %d", seq)
                    .isEqualTo(sorted(full.events));
        }

        long fillId = full.anyFillId();
        full.events.clear();
        restored.events.clear();
        full.admin.onCommand(++seq, new BustCommand(fillId));
        restored.admin.onCommand(seq, new BustCommand(fillId));
        assertThat(sorted(restored.events)).as("bust of a fill from before the snapshot")
                .isNotEmpty().isEqualTo(sorted(full.events));
        assertThat(restored.canonical()).isEqualTo(full.canonical());
    }

    // ------------------------------------------------------------------

    static List<MatchingCommand> scenario() {
        return List.of(
                order(101, I1, 0, 100, 10, 1, 1, OrderType.LIMIT),
                order(102, I1, 0, 100, 5, 2, 1, OrderType.LIMIT),
                order(103, I1, 0, 99, 7, 1, 1, OrderType.LIMIT),
                order(105, I1, 0, 98, 4, 4, 2, OrderType.LIMIT),
                order(201, I1, 1, 105, 10, 3, 1, OrderType.LIMIT),
                order(202, I1, 1, 104, 30, 3, 1, OrderType.LIMIT).displayQuantity(5),
                order(203, I1, 1, 104, 4, 5, 1, OrderType.LIMIT),
                order(301, I1, 0, 106, 3, 1, 1, OrderType.STOP).stopPrice(106),
                order(302, I1, 1, 94, 2, 3, 1, OrderType.STOP_LIMIT).stopPrice(95),
                order(401, I1, 0, 103, 50, 2, 1, OrderType.LIMIT).execInstFlags(ExecInstFlags.AON),
                order(501, I1, 0, 1, 5, 1, 1, OrderType.LIMIT).pegType(PegType.BID_PEG.wireValue()),
                order(502, I1, 1, 1, 6, 3, 1, OrderType.LIMIT).pegType(PegType.ASK_PEG.wireValue()),
                order(104, I1, 0, 104, 8, 6, 1, OrderType.LIMIT),
                cancel(103, I1),
                replace(102, I1, 0, 100, 3, 2, 1),
                replace(101, I1, 0, 101, 10, 1, 1),
                order(204, I1, 1, 100, 2, 5, 1, OrderType.LIMIT),
                order(601, I2, 0, 50, 10, 1, 1, OrderType.LIMIT),
                order(605, I2, 1, 1, 2, 3, 1, OrderType.LIMIT).pegType(PegType.ASK_PEG.wireValue()),
                order(603, I2, 0, 1, 4, 1, 1, OrderType.LIMIT).pegType(PegType.BID_PEG.wireValue()),
                transition(I2, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING),
                order(602, I2, 1, 51, 6, 3, 1, OrderType.LIMIT),
                order(604, I2, 0, 48, 3, 4, 2, OrderType.LIMIT),
                new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_FIRM.wireValue())
                        .instrumentId(-1).firmId(2),
                order(106, I1, 0, 98, 1, 1, 1, OrderType.LIMIT));
    }

    private static MutableMatchingCommand order(final long orderId, final int instrumentId, final int side,
            final long price, final long qty, final int accountId, final int firmId, final OrderType type) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId).side(side).orderType(type.wireValue())
                .price(price).quantity(qty).accountId(accountId).firmId(firmId);
    }

    private static MutableMatchingCommand cancel(final long orderId, final int instrumentId) {
        return new MutableMatchingCommand().commandType(CommandType.CANCEL.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId);
    }

    private static MutableMatchingCommand replace(final long orderId, final int instrumentId, final int side,
            final long price, final long qty, final int accountId, final int firmId) {
        return order(orderId, instrumentId, side, price, qty, accountId, firmId, OrderType.LIMIT)
                .commandType(CommandType.CANCEL_REPLACE.wireValue());
    }

    private static MutableMatchingCommand transition(final int instrumentId, final TradingState state,
            final AuctionSubPhase subPhase) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(instrumentId).quantity(state.wireValue()).displayQuantity(subPhase.wireValue() + 1L);
    }

    private static List<String> sorted(final List<long[]> events) {
        return events.stream().map(Arrays::toString).sorted(Comparator.naturalOrder()).toList();
    }

    /// One venue: two instruments with pegs, icebergs (DISPLAY_FIRST), a circuit breaker and the
    /// bustable-fill index; every event it emits is recorded.
    static final class Venue {
        final MatchingInstruments instruments = new MatchingInstruments(this::processor);
        private final List<long[]> events = new ArrayList<>();
        private final AdminCommandProcessor admin =
                new AdminCommandProcessor(instruments, new FillEntryPool(512), 512, null);

        Venue() {
            instruments.setInitializer(processor -> processor.setAdminCommandProcessor(admin));
            instruments.getOrCreate(I1);
            instruments.getOrCreate(I2);
        }

        void apply(final long seqNo, final MatchingCommand command) {
            instruments.dispatch(seqNo, command);
        }

        byte[] snapshot() {
            SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
            VenueSnapshots.write(out, instruments.lastSequence(), instruments, admin);
            return out.toByteArray();
        }

        byte[] canonical() {
            SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
            VenueSnapshots.write(out, instruments.lastSequence(), instruments, admin);
            return out.toByteArray();
        }

        void restore(final byte[] snapshot) {
            VenueSnapshots.restore(snapshot, instruments, admin);
        }

        long anyFillId() {
            return events.stream().filter(e -> e[0] == 1 && e[2] == ExecType.FILL.wireValue() && e[7] != 0)
                    .mapToLong(e -> e[7]).findFirst()
                    .orElseGet(() -> admin.fillIndex().keySet().iterator().next());
        }

        @SuppressWarnings("unchecked")
        private InstrumentProcessor processor(final int instrumentId) {
            StopList stopList = new StopList(64, 256, new StopEntryPool(256), new ArrayDequePool<>(64, 8), 8);
            OrderManager orderManager = new OrderManager(256, new OrderStatePool(256), stopList);
            ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
            Transport<MatchingCommand, MatchingEvent>[] sessions = new Transport[2];
            Recorder recorder = new Recorder(events);
            Arrays.fill((Object[]) sessions, recorder);
            InstrumentProcessor processor = new InstrumentProcessor(
                    instrumentId, orderManager, EngineFixtures.defaultEngine(), stopList,
                    new BookChangedBufferPool(8, 5),
                    new InstrumentStateStore(instrumentId, TradingState.CONTINUOUS),
                    new AuctionManager(MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, instrumentId),
                    new CircuitBreakerMonitor(instrumentId, 5_000, CircuitBreakerReference.LAST_TRADE, 0, 0),
                    new PostCloseManager(PostCloseMode.NO_ENTRY, closingPriceStore), closingPriceStore,
                    PostCloseMode.NO_ENTRY,
                    (Transport<MatchingCommand, MatchingEvent>) (Transport<?, ?>) recorder,
                    sessions, null, null, new TestSyntheticCommand(), null, null, null, EntryPolicy.STRICT, 64);
            processor.initPegSupport(new PegConfig(true,
                    Set.of(PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue(), PegType.MID_PEG.wireValue(),
                            PegType.MARKET_PEG.wireValue()),
                    OffsetMode.NO_OFFSET, UnavailableRefAction.ACCEPT_AND_HOLD, NonContPhaseAction.HOLD_DORMANT, 8),
                    new DormantPegList(64, new DormantEntryPool(64)), 64, 1L);
            return processor;
        }
    }

    /// A bust of one fill.
    private record BustCommand(long fillId) implements AdminCommand {
        @Override public int commandType() { return AdminCommandType.BUST_TRADE.wireValue(); }
        @Override public int sessionId() { return 0; }
        @Override public int instrumentId() { return 0; }
        @Override public int firmId() { return 0; }
        @Override public int accountId() { return 0; }
        @Override public long parameter() { return 0L; }
        @Override public long correlationId() { return 0L; }
    }

    /// Records every event a venue emits (all fields that carry state).
    private static final class Recorder implements Transport<Object, Object> {
        private final List<long[]> events;

        Recorder(final List<long[]> eventsArg) {
            this.events = eventsArg;
        }

        @Override
        public boolean send(final Object message) {
            if (message instanceof MatchingEvent event) {
                events.add(new long[] {event.eventType(), event.orderId(), event.execType(), event.fillPrice(),
                        event.fillQuantity(), event.leavesQuantity(), event.cumulativeQuantity(), event.fillId()});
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
