/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.Transport;
import com.soliscode.market.app.MarketPropertiesStubs;
import com.soliscode.market.cluster.MatchingVenue;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MatchingEventCodec;
import com.soliscode.market.marketdata.MdEvent;
import com.soliscode.market.marketdata.MdEventChannel;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.InMemoryLeaseManager;
import com.soliscode.market.matching.InstrumentProcessor;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.transport.inprocess.InMemoryEventJournal;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0423: what [MatchingInstrumentsRecipe] builds — which instruments it creates at start, where
/// their events and market data go, and the optional parts (deltas, pegs, metrics, the collar
/// reloader) as the settings turn them on.
@Tag("unit")
class MatchingInstrumentsRecipeTest {

    private static final CollarKeys COLLAR_KEYS =
            new CollarKeys(MarketOrderPriceProtection.NONE, 0, CollarReference.LAST_TRADE);

    /// Records the execution reports a processor sends (the matching side sends events through the
    /// session transports).
    private static final class Reports implements Transport<MatchingEvent, MatchingCommand> {
        private final List<long[]> sent = new ArrayList<>();

        @Override
        public boolean send(final MatchingEvent event) {
            sent.add(new long[] {event.orderId(), event.execType()});
            return true;
        }

        @Override
        public @Nullable MatchingCommand poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<MatchingCommand> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }

        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent> side() {
            return (Transport<MatchingCommand, MatchingEvent>) (Transport<?, ?>) this;
        }

        long count(final long orderId) {
            return sent.stream().filter(e -> e[0] == orderId).count();
        }
    }

    private static InstrumentsProperties.InstrumentConfig instrument(final int id, final int shard) {
        return new InstrumentsProperties.InstrumentConfig(id, "SYM" + id, null, null, null, null, null, null, null,
                null, shard, null, null, null, null, null, null, null, null, "0.01", null, null, null);
    }

    private static MatchingProperties matching(final MatchingProperties.@Nullable Peg peg) {
        MatchingProperties base = MarketPropertiesStubs.defaultMatching();
        return new MatchingProperties(
                base.threadCount(), base.cancelReplacePriority(), base.selfMatchPrevention(),
                base.marketOrderNoLiquidity(), base.marketOrderPriceProtection(),
                peg != null ? new MatchingProperties.MarketOrderCollar(null, 250) : null, base.orderStatePoolSize(),
                base.poolExhaustionPolicy(), base.maxPriceLevelsPerInstrument(),
                base.maxOrdersPerLevel(), base.stopTriggerMode(),
                base.stopTriggerBatchSize(), base.stopCascadeDepthLimit(),
                base.stopTriggerFanOutLimit(), base.stopMaxLevels(), base.stopMaxOrders(),
                base.bookChangedPoolSize(), base.bookChangedMaxDepth(),
                base.engineResultPoolSize(), base.iceberg(), peg, base.auction());
    }

    private static MarketDataProperties marketData(final boolean incremental) {
        return new MarketDataProperties(0, 5, 1, 64, 4096, List.of(FieldGroup.ORDER_COUNT), 256, null,
                incremental ? new MarketDataProperties.Incremental(true, 16, 0, 1024) : null, null, null, null);
    }

    private static MutableMatchingCommand limitBuy(final int instrumentId, final long orderId, final long price) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(instrumentId)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(10L).accountId(1).firmId(1);
    }

    private static int drain(final MdEventChannel channel, final byte type) {
        int count = 0;
        for (MdEvent event = channel.poll(); event != null; event = channel.poll()) {
            if (event.type() == type) {
                count++;
            }
            channel.release(event);
        }
        return count;
    }

    /// The best bid's quantity in the last book the channel carries.
    private static long lastBestBidQuantity(final MdEventChannel channel) {
        long quantity = -1L;
        for (MdEvent event = channel.poll(); event != null; event = channel.poll()) {
            if (event.type() == MdEvent.TYPE_BOOK_CHANGED && event.ref() instanceof BookChanged book
                    && book.bidLevelCount() > 0) {
                quantity = book.bidQuantity(0);
            }
            channel.release(event);
        }
        return quantity;
    }

    private static int clusterDeltaWrites(final boolean incremental) {
        InMemoryLeaseManager lease = new InMemoryLeaseManager();
        lease.tryAcquire();
        MatchingInstrumentsRecipe recipe = new MatchingInstrumentsRecipe(matching(null), marketData(incremental),
                new InstrumentsProperties(null), new MdEventChannel(64), lease, null, null, null, null,
                mock(SystemConfigService.class), COLLAR_KEYS, true, true);
        ClusterMarketData clusterMarketData = recipe.clusterMarketData(recipe.newBookChangedPool(),
                recipe.newBookDeltaPool());
        int[] writes = new int[1];
        clusterMarketData.output((body, offset, length) -> {
            if (body.getByte(offset) == MatchingEventCodec.SUBTYPE_BOOK_DELTA) {
                writes[0]++;
            }
        });
        InstrumentProcessor processor = recipe.build(new Reports().side(), shard -> true,
                recipe.newBookChangedPool(), clusterMarketData).getOrCreate(1);
        assertThat(processor).isNotNull();
        processor.processCommand(1L, limitBuy(1, 11L, 100L));
        return writes[0];
    }

    /// Rests a bid at 100, a bid peg on it, then a better bid at 110: the best bid's quantity in the
    /// last book, 20 when the peg order followed the best bid, 10 when it stayed.
    private static long bestBidAfterAPegFollows(final MatchingProperties.@Nullable Peg peg,
                                                final @Nullable SimpleMeterRegistry registry) {
        MdEventChannel channel = new MdEventChannel(256);
        InMemoryLeaseManager lease = new InMemoryLeaseManager();
        lease.tryAcquire();
        MatchingInstrumentsRecipe recipe = new MatchingInstrumentsRecipe(matching(peg), marketData(false),
                new InstrumentsProperties(List.of(instrument(1, 0))), channel, lease, null, null, null, registry,
                mock(SystemConfigService.class), COLLAR_KEYS, true, true);
        InstrumentProcessor processor = recipe.build(new Reports().side(), shard -> true,
                recipe.newBookChangedPool()).processor(1);
        assertThat(processor).isNotNull();
        processor.processCommand(1L, limitBuy(1, 1L, 100L));
        processor.processCommand(2L, limitBuy(1, 2L, 100L).pegType(PegType.BID_PEG.wireValue()).pegOffset(0));
        processor.processCommand(3L, limitBuy(1, 3L, 110L));
        processor.processCommand(4L, limitBuy(1, 4L, 100L).orderType(OrderType.MOO.wireValue()));
        return lastBestBidQuantity(channel);
    }

    @Test
    @DisplayName("the instruments of the accepted shards are made at start, the others on first sight")
    void createsTheAcceptedShardsInstrumentsAtStart() {
        MatchingInstrumentsRecipe recipe = new MatchingInstrumentsRecipe(matching(null), marketData(false),
                new InstrumentsProperties(List.of(instrument(1, 0), instrument(2, 1))), null,
                new InMemoryLeaseManager(), null, null, null, null, mock(SystemConfigService.class), COLLAR_KEYS,
                true, true);
        Reports reports = new Reports();
        MatchingInstruments instruments = recipe.build(reports.side(),
                shard -> shard == 0, recipe.newBookChangedPool());

        assertThat(instruments.processor(1)).isNotNull();
        assertThat(instruments.processor(2)).isNull();
        assertThat(instruments.getOrCreate(2)).isNotNull();
    }

    @Test
    @DisplayName("execution reports go to the side transport and book changes to the MD event channel")
    void eventsAndMarketDataReachTheirTransports() {
        MdEventChannel channel = new MdEventChannel(64);
        InMemoryLeaseManager lease = new InMemoryLeaseManager();
        lease.tryAcquire();
        MatchingInstrumentsRecipe recipe = new MatchingInstrumentsRecipe(matching(null), marketData(false),
                new InstrumentsProperties(List.of(instrument(1, 0))), channel, lease, null, null, null, null,
                mock(SystemConfigService.class), COLLAR_KEYS, true, true);
        Reports reports = new Reports();
        InstrumentProcessor processor = recipe.build(reports.side(), shard -> true, recipe.newBookChangedPool())
                .processor(1);
        assertThat(processor).isNotNull();

        processor.processCommand(1L, limitBuy(1, 11L, 100L));

        assertThat(reports.count(11L)).isPositive();
        assertThat(drain(channel, MdEvent.TYPE_BOOK_CHANGED)).isPositive();
    }

    @Test
    @DisplayName("with incremental market data and a delta pool, book deltas are emitted too")
    void deltasAreEmittedWhenIncrementalIsOn() {
        MdEventChannel channel = new MdEventChannel(64);
        InMemoryLeaseManager lease = new InMemoryLeaseManager();
        lease.tryAcquire();
        MatchingInstrumentsRecipe on = new MatchingInstrumentsRecipe(matching(null), marketData(true),
                new InstrumentsProperties(null), channel, lease, null, null, new BookDeltaBufferPool(64, 16, true),
                null, mock(SystemConfigService.class), COLLAR_KEYS, true, true);
        InstrumentProcessor processor = on.build(new Reports().side(), shard -> true, on.newBookChangedPool())
                .getOrCreate(1);
        assertThat(processor).isNotNull();
        processor.processCommand(1L, limitBuy(1, 11L, 100L));
        assertThat(drain(channel, MdEvent.TYPE_BOOK_DELTA)).isPositive();

        // Incremental on but no pool: no deltas.
        MdEventChannel noPool = new MdEventChannel(64);
        MatchingInstrumentsRecipe off = new MatchingInstrumentsRecipe(matching(null), marketData(true),
                new InstrumentsProperties(null), noPool, lease, null, null, null, null,
                mock(SystemConfigService.class), COLLAR_KEYS, true, true);
        InstrumentProcessor plain = off.build(new Reports().side(), shard -> true, off.newBookChangedPool())
                .getOrCreate(1);
        assertThat(plain).isNotNull();
        plain.processCommand(1L, limitBuy(1, 11L, 100L));
        assertThat(drain(noPool, MdEvent.TYPE_BOOK_DELTA)).isZero();
    }

    @Test
    @DisplayName("in a cluster member the market data goes to the shard's output stream")
    void clusterMarketDataGoesToTheOutputStream() {
        MdEventChannel channel = new MdEventChannel(64);
        InMemoryLeaseManager lease = new InMemoryLeaseManager();
        lease.tryAcquire();
        MatchingInstrumentsRecipe recipe = new MatchingInstrumentsRecipe(matching(null), marketData(true),
                new InstrumentsProperties(null), channel, lease, null, null, null, null,
                mock(SystemConfigService.class), COLLAR_KEYS, true, true);
        BookDeltaBufferPool deltaPool = recipe.newBookDeltaPool();
        assertThat(deltaPool).isNotNull();
        ClusterMarketData clusterMarketData = recipe.clusterMarketData(recipe.newBookChangedPool(), deltaPool);
        int[] writes = new int[1];
        clusterMarketData.output((body, offset, length) -> writes[0]++);
        InstrumentProcessor processor = recipe.build(new Reports().side(), shard -> true, recipe.newBookChangedPool(),
                clusterMarketData).getOrCreate(1);
        assertThat(processor).isNotNull();

        processor.processCommand(1L, limitBuy(1, 11L, 100L));

        // Written to the output stream, none of it on the MD event channel.
        assertThat(writes[0]).isPositive();
        assertThat(drain(channel, MdEvent.TYPE_BOOK_CHANGED)).isZero();
    }

    @Test
    @DisplayName("in a cluster member with incremental market data the deltas are written too")
    void clusterDeltasAreWritten() {
        assertThat(clusterDeltaWrites(true)).isPositive();
        assertThat(clusterDeltaWrites(false)).isZero();
    }

    @Test
    @DisplayName("a delta pool is made only with incremental market data on")
    void newBookDeltaPool() {
        MatchingInstrumentsRecipe off = new MatchingInstrumentsRecipe(matching(null), marketData(false),
                new InstrumentsProperties(null), null, new InMemoryLeaseManager(), null, null, null, null,
                mock(SystemConfigService.class), COLLAR_KEYS, true, true);
        assertThat(off.newBookDeltaPool()).isNull();
        MarketDataProperties disabled = new MarketDataProperties(0, 5, 1, 0, 4096, List.of(), 256, null,
                MarketDataProperties.Incremental.disabled(), null, null, null);
        assertThat(new MatchingInstrumentsRecipe(matching(null), disabled, new InstrumentsProperties(null), null,
                new InMemoryLeaseManager(), null, null, null, null, mock(SystemConfigService.class), COLLAR_KEYS,
                true, true).newBookDeltaPool()).isNull();
        MarketDataProperties noPoolSize = new MarketDataProperties(0, 5, 1, 0, 4096, null, 256, null,
                new MarketDataProperties.Incremental(true, 16, 0, 1024), null, null, null);
        assertThat(new MatchingInstrumentsRecipe(matching(null), noPoolSize, new InstrumentsProperties(null), null,
                new InMemoryLeaseManager(), null, null, null, null, mock(SystemConfigService.class), COLLAR_KEYS,
                true, true).newBookDeltaPool()).isNotNull();
    }

    @Test
    @DisplayName("outside a cluster member the collar reloader is registered and seeds each new engine")
    void collarReloaderOutsideAClusterMember() {
        SystemConfigService config = mock(SystemConfigService.class);
        when(config.get(COLLAR_KEYS.priceProtection())).thenReturn(MarketOrderPriceProtection.NONE);
        when(config.get(COLLAR_KEYS.widthBps())).thenReturn(0);
        when(config.get(COLLAR_KEYS.reference())).thenReturn(CollarReference.LAST_TRADE);
        MatchingInstrumentsRecipe recipe = new MatchingInstrumentsRecipe(matching(null), marketData(false),
                new InstrumentsProperties(null), null, new InMemoryLeaseManager(), null, null, null, null, config,
                COLLAR_KEYS, true, false);
        MatchingInstruments instruments =
                recipe.build(new Reports().side(), shard -> true, recipe.newBookChangedPool());
        verify(config, times(3)).onChange(any(), any());
        verify(config, never()).get(COLLAR_KEYS.widthBps());

        instruments.getOrCreate(4);

        verify(config, atLeastOnce()).get(COLLAR_KEYS.widthBps());
    }

    @Test
    @DisplayName("in a cluster member no collar reloader is registered")
    void noCollarReloaderInAClusterMember() {
        SystemConfigService config = mock(SystemConfigService.class);
        MatchingInstrumentsRecipe recipe = new MatchingInstrumentsRecipe(matching(null), marketData(false),
                new InstrumentsProperties(null), null, new InMemoryLeaseManager(), null, null, null, null, config,
                COLLAR_KEYS, true, true);
        recipe.build(new Reports().side(), shard -> true, recipe.newBookChangedPool()).getOrCreate(4);
        verify(config, never()).onChange(any(), any());
        verify(config, never()).get(COLLAR_KEYS.widthBps());
    }

    @Test
    @DisplayName("with a peg block a peg order follows the best bid, and phase rejections are counted")
    void pegSupportAndMetrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        long bestBid = bestBidAfterAPegFollows(new MatchingProperties.Peg(true, null, null, null, null, 8, 0L),
                registry);

        assertThat(bestBid).isEqualTo(20L);
        assertThat(registry.find("market.matching.auction.stale_cache_rejections").counter()).isNotNull();
    }

    @Test
    @DisplayName("without a peg block a peg order stays at its price")
    void noPegSupportWithoutAPegBlock() {
        assertThat(bestBidAfterAPegFollows(null, null)).isEqualTo(10L);
    }

    @Test
    @DisplayName("each instrument gets a share of the order pool, at least 1,024 and at most the pool")
    void instrumentCapacity() {
        assertThat(MatchingInstrumentsRecipe.instrumentCapacity(100_000, null)).isEqualTo(100_000);
        assertThat(MatchingInstrumentsRecipe.instrumentCapacity(100_000, List.of())).isEqualTo(100_000);
        assertThat(MatchingInstrumentsRecipe.instrumentCapacity(100_000,
                List.of(instrument(1, 0), instrument(2, 0), instrument(3, 0), instrument(4, 0))))
                .isEqualTo(25_000);
        assertThat(MatchingInstrumentsRecipe.instrumentCapacity(4_000,
                List.of(instrument(1, 0), instrument(2, 0), instrument(3, 0), instrument(4, 0))))
                .isEqualTo(1_024);
        assertThat(MatchingInstrumentsRecipe.instrumentCapacity(500, List.of(instrument(1, 0)))).isEqualTo(500);
    }

    private static MatchingInstrumentsRecipe memberRecipe() {
        InMemoryLeaseManager lease = new InMemoryLeaseManager();
        lease.tryAcquire();
        return new MatchingInstrumentsRecipe(matching(null), marketData(true),
                new InstrumentsProperties(List.of(instrument(1, 0), instrument(2, 1))), null, lease, null, null, null,
                new SimpleMeterRegistry(), mock(SystemConfigService.class), COLLAR_KEYS, true, true);
    }

    @Test
    @DisplayName("T-0533: a replica recipe builds the same instruments; there is none where processors write a journal")
    void aReplicaRecipeBuildsTheSameInstruments() {
        MatchingInstrumentsRecipe recipe = memberRecipe();

        MatchingInstrumentsRecipe replica = recipe.replica();

        assertThat(replica).isNotNull().isNotSameAs(recipe);
        Reports reports = new Reports();
        MatchingInstruments instruments = replica.build(reports.side(), shard -> shard == 0,
                replica.newBookChangedPool());
        assertThat(instruments.processor(1)).isNotNull();
        assertThat(instruments.processor(2)).as("another shard's instrument").isNull();
        instruments.processor(1).processCommand(1L, limitBuy(1, 11L, 100L));
        assertThat(reports.sent).isNotEmpty();

        recipe.eventJournal(new InMemoryEventJournal(64));
        assertThat(recipe.replica()).as("a second venue would write to the journal too").isNull();
    }

    @Test
    @DisplayName("T-0533: a member's second venue is built as its own shard's, and shares nothing with it")
    void aMembersSecondVenueSharesNothing() {
        MatchingInstrumentsRecipe recipe = memberRecipe();
        MatchingVenue.Factory factory = ClusterMemberConfiguration.replicaFactory(recipe, matching(null),
                mock(ConfigProvider.class), 1, 2);
        assertThat(factory).isNotNull();
        List<Object> events = new ArrayList<>();
        Transport<Object, Object> output = new Transport<>() {
            @Override
            public boolean send(final Object message) {
                events.add(message);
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
                // Nothing to close.
            }
        };
        int[] marketData = new int[1];

        MatchingVenue venue = factory.create(output, (body, offset, length) -> marketData[0]++);
        MatchingVenue again = factory.create(output, (body, offset, length) -> { });

        assertThat(venue.instruments()).isNotSameAs(again.instruments());
        assertThat(venue.admin()).isNotNull().isNotSameAs(again.admin());
        assertThat(venue.instruments().processor(2)).as("shard 1's instrument").isNotNull();
        assertThat(venue.instruments().processor(1)).as("shard 0's instrument").isNull();
        venue.instruments().processor(2).processCommand(1L, limitBuy(2, 11L, 100L));
        assertThat(events).as("its events go to the output it was given").isNotEmpty();
        assertThat(marketData[0]).as("and its market data, as the shard's own does").isPositive();
        assertThatThrownBy(() -> factory.create(output)).isInstanceOf(IllegalStateException.class);

        // One shard only: every configured instrument is its own.
        MatchingVenue single = ClusterMemberConfiguration.replicaFactory(recipe, matching(null),
                mock(ConfigProvider.class), 0, 1).create(output, (body, offset, length) -> { });
        assertThat(single.instruments().processor(1)).isNotNull();
        assertThat(single.instruments().processor(2)).isNotNull();

        recipe.eventJournal(new InMemoryEventJournal(64));
        assertThat(ClusterMemberConfiguration.replicaFactory(recipe, matching(null), mock(ConfigProvider.class), 0, 1))
                .as("no second venue where it would write to the venue's journal").isNull();
    }
}
