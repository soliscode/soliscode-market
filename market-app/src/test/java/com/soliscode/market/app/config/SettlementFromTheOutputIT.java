/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.cluster.SpikeCluster;
import com.soliscode.market.cluster.SpikeVenue;
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.CsvSettlementFormat;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.eod.EodMetrics;
import com.soliscode.market.eod.EodProcessor;
import com.soliscode.market.eod.SettlementPositionAccumulator;
import com.soliscode.market.eod.TradeDates;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0599 (ADR 062; #599's first box) — settlement from every shard's output, on two real shards of three members
/// each in this process: the files of each date hold every trade between the shard's two closes, once; and a
/// settlement started again part-way (new readers, new sources, a new processor: a restart) writes the same files
/// as one that was not.
///
/// The script, Monday 5 to Wednesday 7 January 2026 (instrument 1 on shard 0, instrument 2 on shard 1):
///
/// | Order of events | Shard 0 (instrument 1) | Shard 1 (instrument 2) | Its date |
/// |---|---|---|---|
/// | 1 | trade 10 | | Monday |
/// | 2 | | trade 20, then closes Monday | Monday |
/// | 3 | trade 30, then closes Monday | | Monday: shard 0 had not closed |
/// | 4 | | trade 40 | Tuesday: shard 1 had closed Monday |
/// | 5 | trade 50, then closes Tuesday | | Tuesday |
/// | 6 | trade 60 | trade 70 | Wednesday on shard 0; Tuesday on shard 1 (its next close: Tuesday and Wednesday) |
/// | 7 | closes Wednesday | closes Tuesday and Wednesday in one record | |
/// | 8 | trade 80 | | Thursday: not settled |
class SettlementFromTheOutputIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int PRODUCER = 1;
    private static final int BUYER = 7;
    private static final int SELLER = 8;
    private static final LocalDate MON = LocalDate.of(2026, 1, 5);
    private static final LocalDate TUE = LocalDate.of(2026, 1, 6);
    private static final LocalDate WED = LocalDate.of(2026, 1, 7);

    private long nextOrderId = 1;
    private List<String> tuesday = List.of();
    private long venueCount;

    @Test
    @DisplayName("each date's file holds every trade between the shard's closes, once, and a restart part-way "
            + "writes the same files")
    void eachDatesFileHoldsEveryTradeOnceAndARestartWritesTheSameFiles(@TempDir final Path whole,
            @TempDir final Path restarted) throws Exception {
        try (SpikeCluster zero = shard("settle-output-a", 1, 0); SpikeCluster one = shard("settle-output-b", 2, 1);
                ClusterCommandClient a = zero.client(PRODUCER, (request, outcome, command) -> { });
                ClusterCommandClient b = one.client(PRODUCER, (request, outcome, command) -> { })) {
            trade(a, 1, 10);
            trade(b, 2, 20);
            closeDay(b, MON);
            applied(b);
            trade(a, 1, 30);
            closeDay(a, MON);
            applied(a);
            trade(b, 2, 40);
            applied(b);
            trade(a, 1, 50);
            closeDay(a, TUE);
            applied(a);
            trade(a, 1, 60);
            trade(b, 2, 70);
            closeDay(a, WED);
            closeDay(b, WED);
            trade(a, 1, 80);
            applied(a);
            applied(b);

            OutputFollower.Settings settings = settings(zero, one, 0);
            // One settlement that is not stopped.
            try (Settlement once = new Settlement(settings, whole)) {
                once.settle(MON, TUE, WED);
            }
            // Another, stopped after Monday and started again: new readers, sources and processor.
            try (Settlement first = new Settlement(settings(zero, one, 1), restarted)) {
                first.settle(MON);
            }
            try (Settlement second = new Settlement(settings(zero, one, 2), restarted)) {
                second.settle(TUE, WED);
                assertThat(second.held(0)).as("shard 0 let go of what settled dates read: Thursday's trade only")
                        .isEqualTo(2);
            }
            // Tuesday's file moved out (Rule EOD-11), then a restart: its records are still held (Monday is the
            // latest settled date before Wednesday's close), and it is written again, the same.
            tuesday = Files.readAllLines(file(restarted, TUE));
            Files.delete(file(restarted, TUE));
            try (Settlement third = new Settlement(settings(zero, one, 3), restarted)) {
                assertThat(third.isSettled(TUE)).isFalse();
                third.settle(TUE);
            }
        }

        assertThat(gross(whole, MON)).as("Monday: 10 and 30 on shard 0, 20 on shard 1")
                .isEqualTo(Map.of("7/1", 40L, "8/1", 40L, "7/2", 20L, "8/2", 20L));
        assertThat(gross(whole, TUE)).as("Tuesday: 50 on shard 0; 40 and 70 on shard 1")
                .isEqualTo(Map.of("7/1", 50L, "8/1", 50L, "7/2", 110L, "8/2", 110L));
        assertThat(gross(whole, WED)).as("Wednesday: 60 on shard 0; shard 1's range gave Tuesday its trades")
                .isEqualTo(Map.of("7/1", 60L, "8/1", 60L));
        assertThat(Files.readAllLines(file(restarted, TUE))).as("Tuesday written again after the restart")
                .isEqualTo(tuesday);
        for (final LocalDate date : List.of(MON, TUE, WED)) {
            assertThat(Files.readAllLines(file(restarted, date))).as("the restarted settlement's " + date)
                    .isEqualTo(Files.readAllLines(file(whole, date)));
        }
        assertThat(whole.toFile().list()).as("nothing but the settlement files")
                .allMatch(name -> name.startsWith("settlement_"));
    }

    /// Settlement as a gateway runs it on a cluster: the shards' sources from their recordings, the processor and
    /// the controller.
    private static final class Settlement implements AutoCloseable {
        private final ClusterSettlementSources sources;
        private final EodController controller;

        Settlement(final OutputFollower.Settings settings, final Path dir) throws InterruptedException {
            BusinessCalendar calendar = new BusinessCalendar();
            sources = new ClusterSettlementSources(settings, calendar);
            List<ShardSettlementRecords> shards = sources.shards();
            EodProcessor processor = new EodProcessor(eventSource(shards.get(0)), shards.get(0).dayEnds(),
                    new SettlementPositionAccumulator(), new CsvSettlementFormat(), dir, new EodMetrics());
            processor.onRelease(position -> shards.get(0).release(position), 0);
            for (int i = 1; i < shards.size(); i++) {
                ShardSettlementRecords shard = shards.get(i);
                int index = processor.addSource(eventSource(shard), shard.dayEnds());
                processor.onRelease(index, shard::release);
            }
            for (int i = 0; i < shards.size(); i++) {
                int index = i;
                shards.get(i).letGoWith(date -> processor.letGoBefore(index, date, MON));
            }
            controller = new EodController(processor, TIMEOUT);
            CountDownLatch caughtUp = new CountDownLatch(1);
            sources.start(caughtUp::countDown);
            assertThat(caughtUp.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).as("the readers caught up").isTrue();
        }

        void settle(final LocalDate... dates) {
            for (final LocalDate date : dates) {
                controller.settle(date, MON);
            }
        }

        boolean isSettled(final LocalDate date) {
            return controller.isSettled(date, MON);
        }

        int held(final int shard) {
            return sources.shards().get(shard).held();
        }

        @Override
        public void close() {
            sources.close();
        }

        private static SettlementEventSource eventSource(final ShardSettlementRecords shard) {
            return new SettlementEventSource(shard, () -> TradeDates.of(shard.dayEnds().firstDates(), MON));
        }
    }

    private static OutputFollower.Settings settings(final SpikeCluster zero, final SpikeCluster one, final int port) {
        String host = SpikeCluster.host();
        return new OutputFollower.Settings(List.of(ShardSource.ofIngressEndpoints(zero.ingressEndpoints()),
                ShardSource.ofIngressEndpoints(one.ingressEndpoints())), zero.clientAeronDirectory(),
                host + ":" + zero.sparePort(port), host + ":0", host + ":0");
    }

    private static SpikeCluster shard(final String name, final int instrument, final int shard) {
        SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir(name), 3,
                new SpikeVenue(new int[] {instrument}, 1 << 10, shard), "backoff", 2_000, 1 << 14);
        cluster.awaitLeader(TIMEOUT);
        return cluster;
    }

    /// A trade: a buy that rests and a sell that takes it.
    private void trade(final ClusterCommandClient client, final int instrument, final long quantity) {
        send(client, order(instrument, 0, BUYER, quantity));
        send(client, order(instrument, 1, SELLER, quantity));
    }

    private MutableMatchingCommand order(final int instrument, final int side, final int account,
            final long quantity) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrument).orderId(nextOrderId++).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(100L).quantity(quantity).timeInForce(TimeInForce.GTC.wireValue()).accountId(account).firmId(1)
                .clOrdId("");
    }

    private void closeDay(final ClusterCommandClient client, final LocalDate date) {
        long number = date.getYear() * 10_000L + date.getMonthValue() * 100L + date.getDayOfMonth();
        send(client, new MutableMatchingCommand().commandType(CommandType.CLOSE_DAY.wireValue()).instrumentId(-1)
                .price(number).orderId(VenueCommandIds.of(PRODUCER, ++venueCount)).clOrdId(""));
    }

    private static void send(final ClusterCommandClient client, final MutableMatchingCommand command) {
        SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, client::poll, "room");
    }

    /// Every request sent so far applied, so that the next one to the other shard comes after it.
    private static void applied(final ClusterCommandClient client) {
        SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the requests applied");
    }

    private static Path file(final Path dir, final LocalDate date) {
        return dir.resolve("settlement_" + date + "_0.csv");
    }

    /// Each row's gross traded quantity, by `account/instrument`.
    private static Map<String, Long> gross(final Path dir, final LocalDate date) throws Exception {
        List<String> lines = Files.readAllLines(file(dir, date));
        List<String> header = List.of(lines.get(0).split(","));
        int account = header.indexOf("accountId");
        int instrument = header.indexOf("instrumentId");
        int gross = header.indexOf("grossTraded");
        Map<String, Long> rows = new TreeMap<>();
        for (final String line : new ArrayList<>(lines.subList(1, lines.size()))) {
            if (line.startsWith("TRAILER")) {
                continue;
            }
            String[] cells = line.split(",");
            rows.merge(cells[account] + "/" + cells[instrument], Long.parseLong(cells[gross]), Long::sum);
        }
        return rows;
    }
}
