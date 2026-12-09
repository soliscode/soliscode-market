/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import org.agrona.IoUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.audit.AuditMetrics;
import com.soliscode.market.audit.AuditTradeRecorder;
import com.soliscode.market.audit.FileAuditStore;
import com.soliscode.market.audit.FileBestExecutionRecords;
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.audit.TradeRecordFormatter;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqClusterMember;
import com.soliscode.market.cluster.RfqClusterTransport;
import com.soliscode.market.cluster.RfqClusteredService;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.cluster.ShardMember;
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.matching.InMemoryLeaseManager;
import com.soliscode.market.rfq.QuoteTypeEnforcer;
import com.soliscode.market.rfq.RfqCommandConsumer;
import com.soliscode.market.rfq.RfqEngine;
import com.soliscode.market.rfq.RfqEventPublisher;
import com.soliscode.market.rfq.RfqLeaseHolder;
import com.soliscode.market.rfq.RfqProcessorPool;
import com.soliscode.market.rfq.RfqTradeReporter;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.session.MutableRfqCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0617 (ADR 067, sections 1, 4 and 5): audit ([RfqAuditSource]) and settlement ([RfqSettlementRecords]) over a
/// real one-member RFQ cluster's recorded output, as gateway 1 runs them:
///
/// - one run with trades and a cut, the consumers restarted part-way: every trade leg recorded once, each by its
///   identity, the best-execution records with the clients' ids; settlement's fills and the cut by record number;
/// - a best-execution record of many dealers, longer than an MTU, replayed from the recording and recorded once,
///   whole, with RFQ's shard-15 place.
///
/// The fork case of ADR 067's test plan (a saved place on a restored log's lost end stopping the second pass at the
/// fork) needs a cluster of three restored from a backup; it is not run here (the matching shards' reader, which
/// [RfqOutput] runs, has it in `AuditFromTheOutputClusterTest`).
class RfqConsumersFromTheOutputIT {

    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(120);
    private static final int GATEWAY = 1;
    private static final int INSTRUMENT = 100;
    private static final int REQUESTER = (GATEWAY << 16) | 1;
    private static final int FIRST_DEALER = 2;
    private static final int CAPACITY = 8;
    private static final int MAX_DEALERS = 64;
    private static final long QUANTITY = 100L;
    private static final TradeDateFunction DATE = (instrument, ms) -> 20_260_105;

    private int nextRfq = 1;

    @Test
    @DisplayName("audit and settlement over one RFQ run with trades and a cut, restarted part-way: every trade once")
    void auditAndSettlementEveryTradeOnce(@TempDir final Path audit) {
        try (Venue venue = new Venue("rfq-consumers-run", 1)) {
            venue.trade(1);
            venue.trade(1);
            recordAudit(venue, audit, 2);
            List<Long> firstFills = settle(venue, 2, 0);

            venue.trade(1);
            venue.send(new MutableRfqCommand().commandType(RfqCommandType.EOD_CUT.wireValue()).quantity(20_260_105L)
                    .rfqId(com.soliscode.market.api.VenueCommandIds.of(GATEWAY, 1L)));
            venue.output.await(e -> e.eventType() == RfqEvent.EOD_CUT, "the cut's marker");
            venue.trade(1);
            recordAudit(venue, audit, 4); // started again: two passes, from its place
            List<Long> fills = settle(venue, 4, 1);

            assertThat(fills).as("settlement read from the first record again").startsWith(
                    firstFills.toArray(new Long[0]));
        }
        assertThat(tradeLines(audit)).as("each trade's two legs, once").hasSize(8);
        assertThat(identities(audit)).as("no identity twice").doesNotHaveDuplicates();
        List<RfqBestExecution> records = new FileBestExecutionRecords(audit)
                .forDate(LocalDate.of(2026, 1, 5), 0, 100).records();
        assertThat(records).extracting(RfqBestExecution::rfqId).doesNotHaveDuplicates().hasSize(4);
        assertThat(records).allSatisfy(r -> {
            assertThat(r.requesterCompId()).as("the clients' ids, from the context records").isEqualTo("BUY-SIDE");
            assertThat(r.quoteReqId()).isEqualTo("qr-" + r.rfqId());
        });
    }

    @Test
    @DisplayName("a best-execution record longer than an MTU is replayed whole and recorded once with its place")
    void aRecordLongerThanAnMtuIsRecordedWholeOnce(@TempDir final Path audit) {
        int dealers = 40;
        try (Venue venue = new Venue("rfq-consumers-mtu", dealers)) {
            venue.trade(dealers);
            venue.output.await(e -> e.eventType() == RfqEvent.BEST_EXECUTION, "the best-execution record");
            assertThat(venue.output.lengthOf(RfqEvent.BEST_EXECUTION)).as("longer than an MTU")
                    .isGreaterThan(1_408);
            recordAudit(venue, audit, 1);
            recordAudit(venue, audit, 1); // read again: nothing twice

            long firstIncarnation = venue.output.places.getFirst().firstIncarnation();
            assertThat(new FileAuditStore(audit, TradeRecordFormatter.Format.CSV)
                    .outputPlace(RfqProtocol.SHARD, firstIncarnation)).as("RFQ's place, under shard 15").isNotNull();
        }
        List<RfqBestExecution> records = new FileBestExecutionRecords(audit)
                .forDate(LocalDate.of(2026, 1, 5), 0, 10).records();
        assertThat(records).singleElement().satisfies(r -> {
            assertThat(r.dealersAsked()).isEqualTo(dealers);
            assertThat(r.quotes()).as("whole").hasSize(dealers);
        });
    }

    /// Runs audit until the files hold `trades` trades' legs and best-execution records, a little more, then stops.
    private static void recordAudit(final Venue venue, final Path dir, final int trades) {
        FileAuditStore store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
        RfqAuditSource source = new RfqAuditSource(RfqAuditSource.readersOf(venue::readerSettings),
                (shard, incarnation) -> false, DATE);
        source.release();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(source), store, new AuditMetrics(), 256,
                100_000_000L);
        try {
            await(() -> {
                recorder.pollOnce();
                return tradeLines(dir).size() >= 2 * trades && bestExecutions(dir) >= trades;
            }, trades + " trades recorded");
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_300);
            while (System.nanoTime() < until) {
                recorder.pollOnce(); // nothing twice; the last place written
                LockSupport.parkNanos(1_000_000L);
            }
        } finally {
            source.close();
            store.close();
        }
    }

    /// Settlement's source from the first record until caught up: its fills' record numbers, and its cuts.
    private static List<Long> settle(final Venue venue, final int trades, final int cuts) {
        try (RfqSettlementRecords records = RfqSettlementRecords.ofOutput(venue::readerSettings,
                new BusinessCalendar(TradingCalendar.WEEKDAYS))) {
            records.start(() -> { });
            await(records::caughtUp, "settlement caught up");
            assertThat(records.latestMarkerDate()).isEqualTo(cuts == 0 ? 0L : 20_260_105L);
            List<Long> positions = new ArrayList<>();
            Set<Long> legs = new HashSet<>();
            try (SettlementRecordReader reader = records.openAfter(0L)) {
                while (reader.next()) {
                    positions.add(reader.position());
                    legs.add(reader.fillId() * 2 + reader.side());
                }
            }
            assertThat(positions).as("each leg once, by record number").hasSize(2 * trades).isSorted()
                    .doesNotHaveDuplicates();
            assertThat(legs).hasSize(2 * trades);
            if (cuts > 0) {
                assertThat(records.dayEnds().end(LocalDate.of(2026, 1, 5))).as("the cut's record").isPositive();
            }
            return positions;
        }
    }

    private static List<String> tradeLines(final Path dir) {
        Path file = dir.resolve("trades-2026-01-05.log");
        try {
            return Files.exists(file) ? Files.readAllLines(file).stream().filter(l -> !l.isBlank()).toList()
                    : List.of();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Each trade line's identity: its source, position, incarnation and count (CSV fields after the trade's).
    private static List<String> identities(final Path dir) {
        return tradeLines(dir).stream().map(line -> {
            String[] fields = line.split(",");
            return String.join(",", List.of(fields).subList(Math.max(0, fields.length - 6), fields.length));
        }).toList();
    }

    private static int bestExecutions(final Path dir) {
        Path file = dir.resolve(FileAuditStore.bestExecutionFileName(20_260_105));
        try {
            return Files.exists(file) ? (int) Files.readAllLines(file).stream().filter(l -> !l.isBlank()).count() : 0;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void await(final BooleanSupplier done, final String what) {
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as(what).isLessThan(deadline);
            LockSupport.parkNanos(1_000_000L);
        }
    }

    private static int freeUdpPort() {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// A one-member RFQ cluster, its gateway 1, and a watch of its output.
    private final class Venue implements AutoCloseable {
        private final Path dir;
        private final RfqClusterMember member;
        private final RfqClusterTransport gateway;
        private final ShardMember.Spec spec;
        private final Watch output;
        private final int dealers;

        Venue(final String name, final int dealersArg) {
            this.dealers = dealersArg;
            try {
                this.dir = Files.createTempDirectory(name);
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            spec = new ShardMember.Spec(0, List.of("localhost"), RfqClusterSettings.freeLocalBlock(), dir.toFile(),
                    true, "backoff", 2_000L);
            member = RfqClusterMember.launch(spec, new RfqClusteredService(engineFactory(),
                    "aeron:udp?control-mode=manual", List.of(), ClusterProtocol.OUTPUT_STREAM_ID, 1 << 10));
            gateway = RfqClusterTransport.connect(spec.aeronDirectory(), spec.ingressEndpoints(),
                    "aeron:udp?endpoint=localhost:0", 4290 + GATEWAY, GATEWAY);
            assertThat(gateway.awaitEpoch(TIMEOUT_NANOS)).as("the gateway's epoch").isTrue();
            output = new Watch(readerSettings());
            send(new MutableRfqCommand().commandType(RfqCommandType.SESSION_UP.wireValue()).sessionId(REQUESTER)
                    .compId("BUY-SIDE").firmDeals(false).firmId(30));
            for (int i = 0; i < dealers; i++) {
                send(new MutableRfqCommand().commandType(RfqCommandType.SESSION_UP.wireValue())
                        .sessionId((GATEWAY << 16) | (FIRST_DEALER + i)).compId("DLR-" + i).firmDeals(true)
                        .firmId(100 + i));
            }
        }

        /// A reader's settings, each with a replay port of its own.
        OutputFollower.Settings readerSettings() {
            return RfqOutput.settings(List.of("localhost"), spec.basePort(), spec.aeronDirectory(),
                    "localhost:" + freeUdpPort(), "localhost:0", "localhost:0");
        }

        void send(final RfqCommand command) {
            await(() -> gateway.send(command), "room for command " + command.commandType());
        }

        /// One RFQ, quoted by `quoting` dealers, hit on the first quote, its risk check passed, traded.
        void trade(final int quoting) {
            long rfqId = nextRfq++;
            int traded = output.count(RfqEvent.TRADE_EXECUTED);
            send(new MutableRfqCommand().commandType(RfqCommandType.QUOTE_REQUEST.wireValue()).sessionId(REQUESTER)
                    .instrumentId(INSTRUMENT).quantity(QUANTITY).firmId(30).clientId("qr-" + rfqId)
                    .instrumentTerms(new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.TRADED_AWAY,
                            true, 0L, RfqQuoteLife.PAST_CLOSE, MAX_DEALERS, 1, 1, false, false, RfqWindowType.TIMER,
                            60_000L, 1, RfqInstrumentTerms.EVERY_DEALER, List.of())));
            output.await(e -> e.eventType() == RfqEvent.REQUEST_ACCEPTED && e.rfqId() == rfqId, "RFQ " + rfqId);
            for (int i = 0; i < quoting; i++) {
                send(new MutableRfqCommand().commandType(RfqCommandType.QUOTE.wireValue())
                        .sessionId((GATEWAY << 16) | (FIRST_DEALER + i)).rfqId(rfqId).bidPrice(99_000L - i)
                        .askPrice(100_000L + i).quantity(QUANTITY).quoteType(1).quoteClientId("dq-" + rfqId + "-" + i));
            }
            RfqEvent quoted = output.await(e -> e.eventType() == RfqEvent.QUOTE_STATUS && e.rfqId() == rfqId,
                    "RFQ " + rfqId + "'s first quote");
            output.await(e -> output.count(RfqEvent.QUOTE_STATUS, rfqId) >= quoting, "every quote");
            send(new MutableRfqCommand().commandType(RfqCommandType.QUOTE_RESPONSE.wireValue()).sessionId(REQUESTER)
                    .rfqId(rfqId).quoteId(quoted.quoteId()).side(RfqCommand.RESPONSE_HIT).clientId("hit-" + rfqId));
            RfqEvent check = output.await(e -> e.eventType() == RfqEvent.RISK_CHECK && e.rfqId() == rfqId,
                    "RFQ " + rfqId + "'s risk check");
            send(new MutableRfqCommand().commandType(RfqCommandType.RISK_ANSWER.wireValue())
                    .riskAnswer(check.checkId(), RfqCommand.RISK_PASS, ""));
            output.await(e -> output.count(RfqEvent.TRADE_EXECUTED) >= traded + 2, "RFQ " + rfqId + "'s trade");
            output.await(e -> e.eventType() == RfqEvent.BEST_EXECUTION && e.rfqId() == rfqId,
                    "RFQ " + rfqId + "'s best-execution record");
        }

        @Override
        public void close() {
            output.close();
            gateway.close();
            member.close();
            IoUtil.delete(dir.toFile(), true);
        }
    }

    /// RFQ's output as it is recorded, read from the first record on a thread of its own.
    private static final class Watch implements AutoCloseable {
        private final RfqOutput reader;
        private final List<Place> places = new CopyOnWriteArrayList<>();
        private final List<RfqEvent> events = new CopyOnWriteArrayList<>();
        private final List<Integer> lengths = new CopyOnWriteArrayList<>();
        private final com.soliscode.market.transport.codec.sbe.RfqEventCodec codec =
                new com.soliscode.market.transport.codec.sbe.RfqEventCodec();
        private final org.agrona.concurrent.UnsafeBuffer scratch =
                new org.agrona.concurrent.UnsafeBuffer(new byte[RfqProtocol.MAX_RECORD_LENGTH]);

        Watch(final OutputFollower.Settings settings) {
            reader = new RfqOutput(settings, OutputFollower.Rules.FROM_THE_FIRST, (place, event) -> {
                places.add(place);
                events.add(event);
                lengths.add(codec.encode(event, scratch, 0));
            }, "test-rfq-watch");
            reader.start();
        }

        RfqEvent await(final Predicate<RfqEvent> wanted, final String what) {
            long deadline = System.nanoTime() + TIMEOUT_NANOS;
            while (true) {
                for (final RfqEvent event : events) {
                    if (wanted.test(event)) {
                        return event;
                    }
                }
                assertThat(reader.failure()).as(what).isNull();
                assertThat(System.nanoTime()).as(what).isLessThan(deadline);
                LockSupport.parkNanos(1_000_000L);
            }
        }

        int count(final int type) {
            return (int) events.stream().filter(e -> e.eventType() == type).count();
        }

        int count(final int type, final long rfqId) {
            return (int) events.stream().filter(e -> e.eventType() == type && e.rfqId() == rfqId).count();
        }

        int lengthOf(final int type) {
            for (int i = 0; i < events.size(); i++) {
                if (events.get(i).eventType() == type) {
                    return lengths.get(i);
                }
            }
            return 0;
        }

        @Override
        public void close() {
            reader.close();
        }
    }

    private static RfqClusteredService.EngineFactory engineFactory() {
        return (journal, timers) -> {
            QuoteTypeEnforcer quoteTypes = new QuoteTypeEnforcer(false, 1, 1);
            InMemoryLeaseManager held = new InMemoryLeaseManager();
            RfqEngine engine = new RfqEngine(new RfqProcessorPool(CAPACITY, MAX_DEALERS, quoteTypes),
                    new RfqCommandConsumer((handler, limit) -> 0), new RfqEventPublisher(journal, held),
                    new BestPriceStrategy(), RfqTradeReporter.none(), new RfqLeaseHolder(held), timers, quoteTypes,
                    CAPACITY, true, false, 0, 0, 0, 0, 120L);
            engine.setClustered(true);
            return engine;
        };
    }
}
