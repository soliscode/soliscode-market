/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.concurrent.UnsafeBuffer;
import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.RecordingCommandLog;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/// ADR 065 (T-0310, section 5), box 2: the version guard. A command log and its event journal, recorded from
/// a representative run ([#scenario]: requests, quotes, a trade with its risk check and a notional basis of its
/// own, a day cut held behind the check, a list, timer expiries, a logoff) and kept as test data in the formats the
/// venue writes (`src/test/resources/rfq-replay/`: each entry its length, then its bytes as [RfqCommandCodec] and
/// [RfqEventCodec] encode it), replay to the same events, byte for byte.
///
/// **When this test fails** the engine decides or journals something differently from the release that
/// recorded the data, or the RFQ formats changed. A venue's RFQ directories from that release would no longer
/// replay (a start would be refused), so the change must raise the RFQ schema version (`market-messages.xml`,
/// the RFQ messages' `sinceVersion` and the schema's version; `RELEASES.md` says the RFQ directories are
/// refused), and then the data is recorded again:
///
/// `mvn -pl market-rfq test -Dtest=RfqRecordedReplayTest -Drfq.replay.record=true -Djacoco.check.skip=true`
///
/// which rewrites the files from [#scenario] (run from the module's directory, as Maven runs tests). Commit
/// them with the change.
@Tag("unit")
class RfqRecordedReplayTest {

    private static final String COMMANDS = "rfq-replay/commands.bin";
    private static final String EVENTS = "rfq-replay/events.bin";
    private static final long START = 1_800_000_000_000L;
    private static final int REQUESTER = 1;
    private static final int DEALER_A = 2;
    private static final int DEALER_B = 3;
    private static final long WINDOW_MS = 30_000L;
    /// ADR 067: RFQ 1's notional basis, which both its legs carry.
    private static final NotionalBasis BASIS = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 25L);
    /// ADR 067: the day cut held behind RFQ 1's check, and its venue command id.
    private static final long CUT_DATE = 20_270_115L;
    private static final long CUT_ID = (7L << 51) | 3L;

    // --- the guard --------------------------------------------------------------------------------------

    @Test
    @DisplayName("the recorded command log replays to the recorded journal byte for byte")
    void theRecordedCommandLogReplaysToTheRecordedJournalByteForByte() throws IOException {
        List<byte[]> commands = read(COMMANDS);
        List<byte[]> events = read(EVENTS);
        assertThat(version(commands.get(0))).as("the commands' RFQ schema version: record the data again (see the "
                + "class's comment)").isEqualTo(RfqCommandCodec.SCHEMA_VERSION);
        assertThat(version(events.get(0))).as("the events' RFQ schema version: record the data again (see the "
                + "class's comment)").isEqualTo(RfqEventCodec.SCHEMA_VERSION);

        ListRfqEventJournal journal = journal(events);
        RfqEventPublisher publisher = new RfqEventPublisher(new ListRfqEventJournal(),
                new RfqEngineTestSupport.AlwaysHeldLeaseManager());
        RfqEngine engine = engine(publisher, new RfqTimerCommandPublisher(new RfqEngineTestSupport.NoopTransport()),
                clock(new AtomicLong(0L)));
        engine.replay(source(commands), journal.readerAfter(0), RfqReplayCheck.bytes());

        assertThat(publisher.replayCompared()).as("every recorded event made again").isEqualTo(events.size());
        assertThat(publisher.replayWritten()).as("and none more").isZero();
        assertThat(engine.lastSeqNo()).isEqualTo(commands.size());
    }

    @Test
    @DisplayName("the recorded data covers a trade with its risk check a list and a timer expiry")
    void theRecordedDataCoversATradeWithItsRiskCheckAListAndATimerExpiry() throws IOException {
        List<Integer> commandTypes = new ArrayList<>();
        RfqCommandCodec codec = new RfqCommandCodec();
        for (final byte[] entry : read(COMMANDS)) {
            commandTypes.add(codec.decode(new UnsafeBuffer(entry), 0, entry.length).commandType());
        }
        List<Integer> eventTypes = journal(read(EVENTS)).all().stream().map(RfqEvent::eventType).toList();

        assertThat(commandTypes).contains(12, 8, 1, 2, 4, 13, 14, 5, 7);
        assertThat(eventTypes).contains(RfqEvent.PARTICIPANT, RfqEvent.RFQ_CONTEXT, RfqEvent.INVITATION,
                RfqEvent.QUOTE_PRESENTED, RfqEvent.RISK_CHECK, RfqEvent.TRADE_EXECUTED, RfqEvent.RISK_RESOLVED,
                RfqEvent.BEST_EXECUTION, RfqEvent.RFQ_ENDED);
        List<RfqEvent> events = journal(read(EVENTS)).all();
        assertThat(events).filteredOn(e -> e.eventType() == RfqEvent.REQUEST_ACCEPTED).extracting(RfqEvent::rfqId)
                .as("RFQ 1, the list's lines 3 and 4, RFQ 5").containsExactly(1L, 3L, 4L, 5L);
        assertThat(events).filteredOn(e -> e.eventType() == RfqEvent.TRADE_EXECUTED).extracting(RfqEvent::rfqId)
                .containsExactly(1L, 1L);
        assertThat(events).filteredOn(e -> e.eventType() == RfqEvent.TRADE_EXECUTED)
                .as("ADR 067: both legs carry the RFQ's notional basis")
                .allSatisfy(e -> assertThat(e.notionalBasis()).isEqualTo(BASIS));
        assertThat(events).filteredOn(e -> e.eventType() == RfqEvent.EOD_CUT)
                .as("ADR 067: the held cut's marker, after the trade, carries its id")
                .extracting(RfqEvent::price, RfqEvent::tradeId).containsExactly(tuple(CUT_DATE, CUT_ID));
        List<Integer> types = events.stream().map(RfqEvent::eventType).toList();
        assertThat(types.indexOf(RfqEvent.EOD_CUT)).isGreaterThan(types.lastIndexOf(RfqEvent.TRADE_EXECUTED));
        assertThat(events).filteredOn(e -> e.eventType() == RfqEvent.RFQ_ENDED).extracting(RfqEvent::rfqId)
                .as("RFQ 5 on its selection deadline, the list's lines at the dealer's logoff or deadline")
                .contains(5L);
    }

    // --- recording ----------------------------------------------------------------------------------------

    /// Records the data again from [#scenario] (see the class's comment); off unless asked for.
    @Test
    @EnabledIfSystemProperty(named = "rfq.replay.record", matches = "true")
    @DisplayName("records the command log and journal again")
    void recordsTheCommandLogAndJournalAgain() throws IOException {
        ListRfqEventJournal journal = new ListRfqEventJournal();
        RecordingCommandLog log = new RecordingCommandLog();
        scenario(journal, log);

        RfqCommandCodec commandCodec = new RfqCommandCodec();
        List<byte[]> commands = new ArrayList<>();
        log.forEach((seqNo, timeMs, command) -> {
            UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqCommandCodec.length(command)]);
            int length = commandCodec.encode(command, seqNo, timeMs, buffer, 0);
            commands.add(Arrays.copyOf(buffer.byteArray(), length));
        });
        RfqEventCodec eventCodec = new RfqEventCodec();
        List<byte[]> events = new ArrayList<>();
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH]);
        for (final RfqEvent e : journal.raw()) {
            int length = eventCodec.encode(e, buffer, 0);
            events.add(Arrays.copyOf(buffer.byteArray(), length));
        }
        Path dir = Path.of("src/test/resources", "rfq-replay");
        Files.createDirectories(dir);
        write(dir.resolve("commands.bin"), commands);
        write(dir.resolve("events.bin"), events);
    }

    /// The run recorded: a start, three participants, an RFQ traded after its risk check passed, a list of two
    /// lines quoted, an RFQ whose window and selection deadline expire on their timers, and a dealer's logoff.
    private static void scenario(final ListRfqEventJournal journal, final RecordingCommandLog log) {
        AtomicLong now = new AtomicLong(START);
        CapturingTransport timers = new CapturingTransport();
        RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
        RfqEngine engine = engine(new RfqEventPublisher(journal, new RfqEngineTestSupport.AlwaysHeldLeaseManager()),
                timerPublisher, clock(now));
        engine.setCommandLog(log);
        engine.start(RfqCommandSource.EMPTY, journal.readerAfter(0), RfqEventComparator.FIELDS,
                RiskFixture.settings(8, 8, RfqRunSettings.EXECUTION_EXPLICIT, RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE));
        engine.onCommand(RiskFixture.logon(DEALER_A, "DLR-A", true, 10));
        engine.onCommand(RiskFixture.logon(DEALER_B, "DLR-B", true, 20));
        engine.onCommand(RiskFixture.logon(REQUESTER, "BUY-SIDE", false, 30));

        // RFQ 1 (on a notional basis of its own, ADR 067): two quotes, a hit, the check asked of the gateway, the
        // day cut held behind it (with its venue command id), the check passed, the trade, the cut's marker.
        TestRfqCommand first = request("REQ-1", 100);
        first.terms = terms(BASIS);
        engine.onCommand(first);
        now.addAndGet(1_000L);
        engine.onCommand(quote(DEALER_A, 1L, "QA-1", 100_000L));
        engine.onCommand(quote(DEALER_B, 1L, "QB-1", 101_000L));
        now.addAndGet(1_000L);
        TestRfqCommand hit = TestRfqCommand.hitLift(1L, REQUESTER, 1L);
        hit.clientId = "RESP-1";
        engine.onCommand(hit);
        engine.onCommand(RiskFixture.cut(CUT_DATE, CUT_ID));
        long checkId = journal.raw().stream().filter(e -> e.eventType() == RfqEvent.RISK_CHECK)
                .reduce((a, b) -> b).orElseThrow().checkId();
        engine.onCommand(TestRfqCommand.riskAnswer(checkId, RfqCommand.RISK_PASS, "",
                RfqCommand.BLOCKED_SCOPE_NONE, 0));

        // A list of two lines (RFQs 3 and 4 under list 2), one line quoted.
        TestRfqCommand list = TestRfqCommand.quoteList(0L, REQUESTER).line(0L, 101, 0, 50L).line(0L, 102, 1, 70L);
        list.clientId = "LIST-1";
        list.firmId = 30;
        list.lines.forEach(line -> line.terms = terms());
        engine.onCommand(list);
        engine.onCommand(quote(DEALER_A, 3L, "QA-3", 99_000L));

        // RFQ 5: quoted, its window and then its selection deadline expire on their timers.
        engine.onCommand(request("REQ-2", 103));
        engine.onCommand(quote(DEALER_B, 5L, "QB-5", 98_000L));
        fire(now, timerPublisher, timers, engine, START + 2_000L + WINDOW_MS);
        fire(now, timerPublisher, timers, engine, START + 2_000L + WINDOW_MS + 30_000L);

        engine.onCommand(RiskFixture.logoff(DEALER_A, true));
    }

    private static void fire(final AtomicLong now, final RfqTimerCommandPublisher publisher,
                             final CapturingTransport timers, final RfqEngine engine, final long at) {
        now.set(at);
        timers.sent().clear();
        publisher.fireExpired(at);
        List.copyOf(timers.sent()).forEach(engine::onCommand);
    }

    private static TestRfqCommand request(final String quoteReqId, final int instrument) {
        TestRfqCommand c = TestRfqCommand.quoteRequest(0L, REQUESTER, instrument, 0, 100L);
        c.clientId = quoteReqId;
        c.terms = terms();
        c.firmId = 30;
        c.accountId = 300;
        return c;
    }

    private static RfqInstrumentTerms terms() {
        return terms(NotionalBasis.DEFAULT);
    }

    private static RfqInstrumentTerms terms(final NotionalBasis basis) {
        return new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.TRADED_AWAY, true, 0L,
                RfqQuoteLife.PAST_CLOSE, 8, 1, 1, false, false, RfqWindowType.TIMER, WINDOW_MS, 1,
                RfqInstrumentTerms.EVERY_DEALER, List.of(), basis);
    }

    private static TestRfqCommand quote(final int dealer, final long rfqId, final String quoteId, final long offer) {
        TestRfqCommand c = TestRfqCommand.quote(rfqId, dealer, 0L, offer - 1_000L, offer, 100L, 1);
        c.clientId = quoteId;
        c.accountId = dealer * 100;
        return c;
    }

    // --- the engine and the files -------------------------------------------------------------------------

    /// The engine the data is recorded and replayed on; its start command sets the run's settings.
    private static RfqEngine engine(final RfqEventPublisher publisher, final RfqTimerCommandPublisher timers,
                                    final VenueClock clock) {
        return new RfqEngine(new RfqProcessorPool(8, 8, new QuoteTypeEnforcer(false, 1)),
                new RfqCommandConsumer(new MpscArrayQueue<>(16)), publisher, new BestPriceStrategy(),
                RfqTradeReporter.none(), null, timers, new QuoteTypeEnforcer(false, 1), 8, true, true, 0, 0, 30, 0,
                120L, clock);
    }

    private static VenueClock clock(final AtomicLong now) {
        return new VenueClock() {
            @Override public long millis() { return now.get(); }
            @Override public double rate() { return 1.0d; }
            @Override public void onAdjust(final Runnable listener) { }
        };
    }

    private static int version(final byte[] entry) {
        return entry[1] & 0xFF;
    }

    private static RfqCommandSource source(final List<byte[]> commands) {
        return entry -> {
            RfqCommandCodec codec = new RfqCommandCodec();
            for (final byte[] bytes : commands) {
                RfqCommandCodec.Logged c = codec.decode(new UnsafeBuffer(bytes), 0, bytes.length);
                entry.accept(c.seqNo(), c.timestampMs(), c);
            }
        };
    }

    private static ListRfqEventJournal journal(final List<byte[]> events) {
        RfqEventCodec codec = new RfqEventCodec();
        ListRfqEventJournal journal = new ListRfqEventJournal();
        for (final byte[] bytes : events) {
            journal.append(codec.decode(new UnsafeBuffer(bytes), 0));
        }
        return journal;
    }

    private static List<byte[]> read(final String resource) throws IOException {
        byte[] all;
        try (InputStream in = Objects.requireNonNull(
                RfqRecordedReplayTest.class.getClassLoader().getResourceAsStream(resource), resource)) {
            all = in.readAllBytes();
        }
        List<byte[]> entries = new ArrayList<>();
        ByteBuffer data = ByteBuffer.wrap(all);
        while (data.hasRemaining()) {
            byte[] entry = new byte[data.getInt()];
            data.get(entry);
            entries.add(entry);
        }
        return entries;
    }

    private static void write(final Path file, final List<byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            for (final byte[] entry : entries) {
                out.writeInt(entry.length);
                out.write(entry);
            }
        }
        Files.write(file, bytes.toByteArray());
    }
}
