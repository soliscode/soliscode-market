/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 026: when `InstrumentProcessor` publishes the book as a full `BookChanged` snapshot —
/// every kind of depth change, and no change at all — and how it falls back to one from the
/// `BookDelta` path, or drops an update, when a pool or the market-data channel is full.
@Tag("unit")
class InstrumentProcessorBookChangedTest {

    private static final int INSTRUMENT_ID = 1;
    private static final long PX = 100_0000L;

    // ---- the snapshot path (no delta emission) ----

    @Test
    @DisplayName("each kind of depth change publishes a snapshot and a command that changes nothing publishes none")
    void eachKindOfDepthChangePublishesASnapshotAndACommandThatChangesNothingPublishesNone() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, null, 8);

        f.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));            // best bid
        f.apply(MatchingCommandFixtures.limitBuy(2L, PX - 100, 10));      // bid depth
        f.apply(MatchingCommandFixtures.limitBuy(3L, PX, 5));             // bid quantity only
        f.apply(MatchingCommandFixtures.limitSell(4L, PX + 100, 10));     // best ask
        f.apply(MatchingCommandFixtures.limitSell(5L, PX + 200, 10));     // ask depth
        f.apply(MatchingCommandFixtures.limitSell(6L, PX + 100, 5));      // ask quantity only
        f.apply(MatchingCommandFixtures.limitBuy(7L, PX + 50, 1));        // best bid again
        f.apply(MatchingCommandFixtures.cancel(999L));                   // refused: no change

        List<BookChanged> published = f.marketData.received(BookChanged.class);
        assertThat(published).extracting(BookChanged::sequenceNumber).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
        BookChanged last = published.get(6);
        assertThat(last.bidLevelCount()).isEqualTo(3);
        assertThat(last.bidPrice(0)).isEqualTo(PX + 50);
        assertThat(last.bidQuantity(1)).isEqualTo(15L);
        assertThat(last.askLevelCount()).isEqualTo(2);
        assertThat(last.askQuantity(0)).isEqualTo(15L);
    }

    @Test
    @DisplayName("an update is dropped when no snapshot buffer is free and the sequence has no gap")
    void anUpdateIsDroppedWhenNoSnapshotBufferIsFreeAndTheSequenceHasNoGap() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, null, 1);

        f.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));
        f.apply(MatchingCommandFixtures.limitBuy(2L, PX - 100, 10)); // the one buffer is still out
        assertThat(f.marketData.received(BookChanged.class)).extracting(BookChanged::sequenceNumber)
                .containsExactly(1L);

        // The consumer hands the buffer back (it is reused for the next snapshot).
        f.bookChangedPool.release((BookChangedBuffer) f.marketData.received.remove(0));
        f.apply(MatchingCommandFixtures.limitBuy(3L, PX - 200, 10));

        BookChanged next = f.marketData.received(BookChanged.class).get(0);
        assertThat(next.sequenceNumber()).as("no number was used by the dropped update").isEqualTo(2L);
        assertThat(next.bidLevelCount()).as("the next snapshot carries the whole book").isEqualTo(3);
    }

    @Test
    @DisplayName("a snapshot the channel refuses goes back to the pool and its sequence number is reused")
    void aSnapshotTheChannelRefusesGoesBackToThePoolAndItsSequenceNumberIsReused() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, null, 1);
        f.marketData.refuse = true;

        f.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));
        f.marketData.refuse = false;
        f.apply(MatchingCommandFixtures.limitBuy(2L, PX - 100, 10));

        List<BookChanged> published = f.marketData.received(BookChanged.class);
        assertThat(published).extracting(BookChanged::sequenceNumber).containsExactly(1L);
        assertThat(published.get(0).bidLevelCount()).isEqualTo(2);
    }

    // ---- the snapshots that bypass the delta path ----

    @Test
    @DisplayName("cancel all day publishes the book it leaves as a snapshot even with delta emission on")
    void cancelAllDayPublishesTheBookItLeavesAsASnapshotEvenWithDeltaEmissionOn() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, f2 -> new BookDeltaEmission(
                new BookDeltaBufferPool(8, 32, false), f2, 32, false), 8);
        f.apply(gtc(MatchingCommandFixtures.limitBuy(1L, PX, 10)));
        f.apply(MatchingCommandFixtures.limitBuy(2L, PX, 5));              // a Day order at the same level
        f.apply(gtc(MatchingCommandFixtures.limitSell(3L, PX + 100, 10)));
        f.apply(MatchingCommandFixtures.limitSell(4L, PX + 100, 5));       // and on the ask side
        f.marketData.received.clear();

        f.apply(cancelAllDay());

        List<BookChanged> published = f.marketData.received(BookChanged.class);
        assertThat(published).hasSize(1);
        assertThat(f.marketData.received(BookDelta.class)).isEmpty();
        BookChanged snapshot = published.get(0);
        assertThat(snapshot.sequenceNumber()).isEqualTo(5L);
        assertThat(snapshot.bidLevelCount()).isEqualTo(1);
        assertThat(snapshot.bidQuantity(0)).as("only the GTC order is left").isEqualTo(10L);
        assertThat(snapshot.askQuantity(0)).isEqualTo(10L);
    }

    @Test
    @DisplayName("cancel all day publishes nothing when it cancels nothing")
    void cancelAllDayPublishesNothingWhenItCancelsNothing() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, null, 8);
        f.apply(gtc(MatchingCommandFixtures.limitBuy(1L, PX, 10)));
        f.apply(gtc(MatchingCommandFixtures.limitSell(2L, PX + 100, 10)));
        f.marketData.received.clear();

        f.apply(cancelAllDay());

        assertThat(f.marketData.received).isEmpty();
    }

    @Test
    @DisplayName("cancel all day of the only orders publishes an empty book")
    void cancelAllDayOfTheOnlyOrdersPublishesAnEmptyBook() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, null, 8);
        f.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));
        f.apply(MatchingCommandFixtures.limitSell(2L, PX + 100, 10));
        f.marketData.received.clear();

        f.apply(cancelAllDay());

        BookChanged snapshot = f.marketData.received(BookChanged.class).get(0);
        assertThat(snapshot.bidLevelCount()).isZero();
        assertThat(snapshot.askLevelCount()).isZero();
        // The empty book is the new baseline: a new order is diffed against it.
        f.apply(MatchingCommandFixtures.limitBuy(3L, PX, 1));
        assertThat(f.marketData.received(BookChanged.class)).hasSize(2);
    }

    @Test
    @DisplayName("a halt publishes the unchanged book")
    void aHaltPublishesTheUnchangedBook() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, null, 8);
        f.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));
        f.marketData.received.clear();

        f.apply(transition(TradingState.HALTED));

        BookChanged snapshot = f.marketData.received(BookChanged.class).get(0);
        assertThat(snapshot.bidLevelCount()).isEqualTo(1);
        assertThat(snapshot.sequenceNumber()).isEqualTo(2L);
    }

    // ---- falling back from the delta path ----

    @Test
    @DisplayName("the first publication of an empty book is a snapshot not an empty delta")
    void theFirstPublicationOfAnEmptyBookIsASnapshotNotAnEmptyDelta() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, t -> new BookDeltaEmission(
                new BookDeltaBufferPool(8, 32, false), t, 32, false), 8);

        f.apply(MatchingCommandFixtures.cancel(999L));

        assertThat(f.marketData.received(BookDelta.class)).isEmpty();
        assertThat(f.marketData.received(BookChanged.class)).singleElement()
                .satisfies(b -> assertThat(b.bidLevelCount() + b.askLevelCount()).isZero());
    }

    @Test
    @DisplayName("a change of more levels than a delta holds is published as a snapshot")
    void aChangeOfMoreLevelsThanADeltaHoldsIsPublishedAsASnapshot() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, t -> new BookDeltaEmission(
                new BookDeltaBufferPool(8, 1, false), t, 1, false), 8);
        f.apply(MatchingCommandFixtures.limitSell(1L, PX, 10));
        f.apply(MatchingCommandFixtures.limitSell(2L, PX + 100, 10));
        assertThat(f.marketData.received(BookDelta.class)).hasSize(2);

        f.apply(MatchingCommandFixtures.marketBuy(3L, 20)); // removes both levels

        assertThat(f.marketData.received(BookDelta.class)).hasSize(2);
        BookChanged snapshot = f.marketData.received(BookChanged.class).get(0);
        assertThat(snapshot.sequenceNumber()).isEqualTo(3L);
        assertThat(snapshot.askLevelCount()).isZero();
    }

    @Test
    @DisplayName("a change is published as a snapshot when no delta buffer is free")
    void aChangeIsPublishedAsASnapshotWhenNoDeltaBufferIsFree() {
        Fixture f = new Fixture(TradingState.CONTINUOUS, t -> new BookDeltaEmission(
                new BookDeltaBufferPool(1, 32, false), t, 32, false), 8);
        f.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));       // takes the one delta buffer

        f.apply(MatchingCommandFixtures.limitBuy(2L, PX - 100, 10));

        assertThat(f.marketData.received(BookDelta.class)).hasSize(1);
        BookChanged snapshot = f.marketData.received(BookChanged.class).get(0);
        assertThat(snapshot.sequenceNumber()).isEqualTo(2L);
        assertThat(snapshot.bidLevelCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("a delta the channel refuses is published as a snapshot under the same sequence number")
    void aDeltaTheChannelRefusesIsPublishedAsASnapshotUnderTheSameSequenceNumber() {
        Outbox deltas = new Outbox();
        Fixture f = new Fixture(TradingState.CONTINUOUS, t -> new BookDeltaEmission(
                new BookDeltaBufferPool(1, 32, false), deltaChannel(deltas), 32, false), 8);
        deltas.refuse = true;

        f.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));

        assertThat(deltas.received).isEmpty();
        BookChanged snapshot = f.marketData.received(BookChanged.class).get(0);
        assertThat(snapshot.sequenceNumber()).isEqualTo(1L);
        assertThat(snapshot.bidLevelCount()).isEqualTo(1);
        // The refused delta's buffer went back to its pool of one: the next change is a delta.
        deltas.refuse = false;
        f.apply(MatchingCommandFixtures.limitBuy(2L, PX - 100, 10));
        assertThat(deltas.received).hasSize(1);
        assertThat(((BookDelta) deltas.received.get(0)).sequenceNumber()).isEqualTo(2L);
    }

    // ---- helpers ----

    private static MutableMatchingCommand gtc(final MutableMatchingCommand command) {
        return command.timeInForce(TimeInForce.GTC.wireValue());
    }

    private static MutableMatchingCommand cancelAllDay() {
        return new MutableMatchingCommand().commandType(CommandType.CANCEL_ALL_DAY.wireValue())
                .instrumentId(INSTRUMENT_ID);
    }

    private static MutableMatchingCommand transition(final TradingState target) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT_ID).quantity(target.ordinal())
                .displayQuantity(AuctionSubPhase.NONE.ordinal() + 1L);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Transport<?, BookDelta> deltaChannel(final Outbox outbox) {
        return (Transport<?, BookDelta>) (Transport) outbox;
    }

    /// Builds the delta emission over the channel the fixture gives it (or one of its own).
    @FunctionalInterface
    private interface EmissionFactory {
        BookDeltaEmission create(Transport<?, BookDelta> deltaChannel);
    }

    private static final class Fixture {
        final Outbox marketData = new Outbox();
        final BookChangedBufferPool bookChangedPool;
        final InstrumentProcessor processor;
        long nextSeqNo = 1;

        @SuppressWarnings({"unchecked", "rawtypes"})
        Fixture(final TradingState initialState, final @Nullable EmissionFactory emissionFactory,
                final int bookChangedBuffers) {
            StopList stopList = new StopList(8, 16, new StopEntryPool(16), new ArrayDequePool<>(16, 4), 4);
            OrderManager orderManager = new OrderManager(64, new OrderStatePool(64), stopList);
            ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
            bookChangedPool = new BookChangedBufferPool(bookChangedBuffers, 5);
            Transport[] sessions = new Transport[4];
            Arrays.fill(sessions, new Outbox());
            processor = new InstrumentProcessor(
                    INSTRUMENT_ID, orderManager, EngineFixtures.defaultEngine(), stopList, bookChangedPool,
                    new InstrumentStateStore(INSTRUMENT_ID, initialState),
                    new AuctionManager(MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, INSTRUMENT_ID),
                    null, new PostCloseManager(PostCloseMode.NO_ENTRY, closingPriceStore), closingPriceStore,
                    PostCloseMode.NO_ENTRY, (Transport<MatchingCommand, MatchingEvent>) (Transport) new Outbox(),
                    (Transport<MatchingCommand, MatchingEvent>[]) sessions,
                    (Transport<?, BookChanged>) (Transport) marketData, null, new TestSyntheticCommand(), null, null,
                    emissionFactory == null ? null
                            : emissionFactory.create(deltaChannel(marketData)));
        }

        void apply(final MatchingCommand command) {
            processor.processCommand(nextSeqNo++, command);
        }
    }

    /// Records what is sent to it, or refuses it.
    private static final class Outbox implements Transport<Object, Object> {
        final List<Object> received = new ArrayList<>();
        boolean refuse;

        @Override
        public boolean send(final Object message) {
            if (refuse) {
                return false;
            }
            received.add(message);
            return true;
        }

        <T> List<T> received(final Class<T> type) {
            return received.stream().filter(type::isInstance).map(type::cast).toList();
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
