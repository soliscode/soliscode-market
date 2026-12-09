/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingDates;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.session.artiogen.builder.TradeCaptureReportRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0606 (ADR 064, sections 3 and 4): drop copy's pairing, window, sessions and requests, with a session that
/// records what it is sent.
@Tag("unit")
class DropCopyServiceTest {

    private static final long DAY_NS = TimeUnit.DAYS.toNanos(1);
    private static final long SECOND_NS = TimeUnit.SECONDS.toNanos(1);

    private final AtomicLong now = new AtomicLong();
    private DropCopyService service;
    private long nextRecord = 1;

    @BeforeEach
    void setUp() {
        now.set(DropCopyService.realEpochNanos());
        service = new DropCopyService(DropCopyService.Settings.DEFAULTS, new ArtioTradeCaptureReportBuilder(),
                sink -> new DropCopyPairer(null, null, VenueClock.SYSTEM, null, sink), VenueClock.SYSTEM, null, null,
                now::get);
    }

    /// One fill record, as the engine writes it.
    private record Fill(long orderId, int side, String clOrdId, int firmId, long fillId, long timeNs, long leaves)
            implements MatchingEvent {
        @Override public int eventType() { return 1; }
        @Override public int execType() {
            return leaves == 0 ? ExecType.FILL.wireValue() : ExecType.PARTIAL_FILL.wireValue();
        }
        @Override public long fillPrice() { return 1_000_000_000L; }
        @Override public long fillQuantity() { return 10L; }
        @Override public long leavesQuantity() { return leaves; }
        @Override public long cumulativeQuantity() { return 10L; }
        @Override public long eventSeqNo() { return 0L; }
        @Override public long receiptTimestampNs() { return 0L; }
        @Override public long executionTimestampNs() { return timeNs; }
        @Override public long fillId() { return fillId; }
        @Override public int side() { return side; }
        @Override public int firmId() { return firmId; }
        @Override public int instrumentId() { return 1; }
    }

    /// A session that keeps every message it is sent.
    private static final class Client {
        private final Session session = mock(Session.class);
        private final List<String> sent = new ArrayList<>();
        private final String name;

        Client(final String nameArg) {
            this.name = nameArg;
            CompositeKey key = mock(CompositeKey.class);
            when(key.localCompId()).thenReturn("MARKET");
            when(key.remoteCompId()).thenReturn(nameArg);
            when(session.compositeKey()).thenReturn(key);
            when(session.trySend(any(Encoder.class))).thenAnswer(call -> {
                sent.add(ArtioOutboundTestSupport.encode(call.getArgument(0)).toString().replace('\u0001', '|'));
                return 1L;
            });
        }

        List<String> reports() {
            return sent.stream().filter(m -> m.contains("|35=AE|")).toList();
        }
    }

    private void trade(final int aggressorFirm, final int passiveFirm, final long fillId, final long timeNs) {
        DropCopyPairer pairer = service.pairer();
        pairer.onEvent(new Fill(fillId * 10, 0, "A" + fillId, aggressorFirm, fillId, timeNs, 0), 0, 7L, nextRecord++);
        pairer.onEvent(new Fill(fillId * 10 + 1, 1, "P" + fillId, passiveFirm, fillId, timeNs, 0), 0, 7L,
                nextRecord++);
    }

    private Client logon(final String name, final int firm) {
        Client client = new Client(name);
        service.logon(name, client.session, firm);
        service.sendOnce();
        return client;
    }

    @Test
    @DisplayName("a trade is its two fills with one fill id, whatever their firms: a firm-0 side pairs the next")
    void aTradeIsItsTwoFillsWhateverTheirFirms() {
        trade(0, 5, 1, now.get());
        trade(7, 9, 2, now.get());

        Client five = logon("C5", 5);
        Client seven = logon("C7", 7);
        service.sendOnce();

        assertThat(five.reports()).hasSize(1).allSatisfy(r -> assertThat(r).contains("|11=A1|", "|11=P1|"));
        assertThat(seven.reports()).hasSize(1).allSatisfy(r -> assertThat(r).contains("|11=A2|", "|11=P2|"));
        assertThat(service.pairer().waiting()).isZero();
    }

    @Test
    @DisplayName("a session gets only its own firm's trades, with ids from the record's identity")
    void aSessionGetsOnlyItsOwnFirmsTrades() {
        trade(5, 6, 1, now.get());
        trade(7, 8, 2, now.get());
        Client five = logon("C5", 5);
        service.sendOnce();

        assertThat(five.reports()).hasSize(1);
        String expected = VenueIds.execId(7L, 0, 1);
        assertThat(five.reports().get(0)).contains("|571=" + expected + "|", "|17=" + expected + "|");
    }

    @Test
    @DisplayName("a report made before the Logon plus the margin is PossResend, a later one is not")
    void possResendBeforeTheLogon() {
        trade(5, 6, 1, now.get() - SECOND_NS * 5);
        Client five = logon("C5", 5);
        trade(5, 6, 2, now.get() + SECOND_NS / 2);
        trade(5, 6, 3, now.get() + SECOND_NS * 5);
        service.sendOnce();

        List<String> reports = five.reports();
        assertThat(reports).hasSize(3);
        assertThat(reports.get(0)).contains("|97=Y|");
        assertThat(reports.get(1)).as("within the margin after the Logon").contains("|97=Y|");
        assertThat(reports.get(2)).doesNotContain("|97=Y|");
    }

    @Test
    @DisplayName("the News comes first, and says how far back a request can go")
    void theNewsComesFirst() {
        trade(5, 6, 1, now.get());
        Client five = logon("C5", 5);
        service.sendOnce();

        assertThat(five.sent.get(0)).contains("|35=B|", "TradeCaptureReportRequest");
    }

    @Test
    @DisplayName("a request is answered, then its snapshot tagged, the last one LastRptRequested")
    void aRequestIsAnsweredThenItsSnapshot() {
        trade(5, 6, 1, now.get());
        trade(5, 6, 2, now.get());
        trade(7, 8, 3, now.get());
        Client five = logon("C5", 5);
        service.sendOnce();
        five.sent.clear();

        request(five, "REQ-1", '0', null);
        service.sendOnce();

        assertThat(five.sent.get(0)).contains("|35=AQ|", "|568=REQ-1|", "|749=0|", "|750=0|", "|748=2|");
        assertThat(five.reports()).hasSize(2);
        assertThat(five.reports().get(0)).contains("|568=REQ-1|").doesNotContain("|912=Y|");
        assertThat(five.reports().get(1)).contains("|568=REQ-1|", "|912=Y|", "|97=Y|");
    }

    @Test
    @DisplayName("a request from before what is kept is refused, naming the earliest date kept")
    void aRequestFromBeforeTheWindowIsRefused() {
        trade(5, 6, 1, now.get());
        Client five = logon("C5", 5);
        service.sendOnce();
        five.sent.clear();

        request(five, "OLD", '0', "20000101-00:00:00");
        service.sendOnce();

        assertThat(five.sent.get(0)).contains("|35=AQ|", "|750=2|", "earliest trading date kept");
        assertThat(five.reports()).isEmpty();
    }

    @Test
    @DisplayName("under SubscriptionRequestType 1 the later reports carry the request's id until a 2 ends it")
    void snapshotAndUpdatesTagsLaterReports() {
        Client five = logon("C5", 5);
        request(five, "SUB", '1', null);
        service.sendOnce();
        five.sent.clear();

        trade(5, 6, 1, now.get() + SECOND_NS * 5);
        service.sendOnce();
        request(five, "SUB", '2', null);
        service.sendOnce();
        trade(5, 6, 2, now.get() + SECOND_NS * 6);
        service.sendOnce();

        List<String> reports = five.reports();
        assertThat(reports).hasSize(2);
        assertThat(reports.get(0)).contains("|568=SUB|");
        assertThat(reports.get(1)).doesNotContain("|568=");
    }

    @Test
    @DisplayName("with the default subscription off, a session gets only what is read after its Logon")
    void withoutTheDefaultSubscriptionOnlyLaterReports() {
        service = new DropCopyService(new DropCopyService.Settings(2, SECOND_NS, 60_000L, false),
                new ArtioTradeCaptureReportBuilder(),
                sink -> new DropCopyPairer(null, null, VenueClock.SYSTEM, null, sink), VenueClock.SYSTEM, null, null,
                now::get);
        trade(5, 6, 1, now.get());
        Client five = logon("C5", 5);
        trade(5, 6, 2, now.get() + SECOND_NS * 5);
        service.sendOnce();

        assertThat(five.reports()).hasSize(1).allSatisfy(r -> assertThat(r).contains("|11=A2|"));
    }

    @Test
    @DisplayName("a session whose place has left the window is logged out with how far behind it was")
    void aSlowSessionIsLoggedOutAndTold() {
        long longAgo = now.get() - DAY_NS * 10;
        trade(5, 6, 1, longAgo);
        trade(5, 6, 2, now.get() - DAY_NS * 9); // the date before today kept: the newest earlier date with reports
        Client five = new Client("C5");
        service.logon("C5", five.session, 5);

        service.sendOnce(); // the logon, then the window's bound lets the old report go before the session reads it

        assertThat(service.earliest()).isAfter(LocalDate.ofInstant(Instant.ofEpochMilli(longAgo / 1_000_000L),
                ZoneOffset.UTC));
        ArgumentCaptor<byte[]> text = ArgumentCaptor.forClass(byte[].class);
        verify(five.session).logoutAndDisconnect(text.capture());
        assertThat(new String(text.getValue(), StandardCharsets.US_ASCII)).contains("reports behind",
                "earliest kept trading date");
        assertThat(five.reports()).isEmpty();
    }

    @Test
    @DisplayName("a request is refused for another trade request type, a filter, an unknown subscription type, or a "
            + "start it cannot read; a TradeDate start is taken as a date")
    void requestsRefusedAndByDate() {
        trade(5, 6, 1, now.get());
        Client five = logon("C5", 5);
        service.sendOnce();
        String today = LocalDate.ofInstant(Instant.ofEpochMilli(now.get() / 1_000_000L), ZoneOffset.UTC)
                .format(DateTimeFormatter.BASIC_ISO_DATE);
        List<Consumer<TradeCaptureReportRequestEncoder>> refused = List.of(
                r -> r.tradeRequestType(1),
                r -> r.instrument().symbol("AAPL"),
                r -> r.clOrdID("X"),
                r -> r.execID("X"),
                r -> r.subscriptionRequestType('9'),
                r -> r.datesGroup(1).transactTime("not a time".getBytes(StandardCharsets.US_ASCII)),
                r -> r.datesGroup(1).tradeDate("notadate".getBytes(StandardCharsets.US_ASCII)),
                r -> r.datesGroup(1).tradeDate("20000101".getBytes(StandardCharsets.US_ASCII)));
        for (final Consumer<TradeCaptureReportRequestEncoder> shape : refused) {
            five.sent.clear();
            send(five, "BAD", shape);
            service.sendOnce();
            assertThat(five.sent.get(0)).contains("|35=AQ|", "|750=2|");
        }
        five.sent.clear();
        send(five, "DAY", r -> r.datesGroup(1).tradeDate(today.getBytes(StandardCharsets.US_ASCII)));
        service.sendOnce();
        assertThat(five.sent.get(0)).contains("|35=AQ|", "|750=0|", "|748=1|");
        assertThat(five.reports()).hasSize(1);

        five.sent.clear();
        send(five, "NONE", r -> { });
        request(five, "OTHER", '2', null); // ends no request of this session's
        service.sendOnce();
        assertThat(five.reports()).as("a request with no subscription type is a snapshot").hasSize(1);
    }

    @Test
    @DisplayName("with instruments and their trading dates, the window's earliest date is the earliest instrument's")
    void theWindowWithInstruments() {
        InstrumentService instruments = mock(InstrumentService.class);
        Instrument first = mock(Instrument.class);
        Instrument second = mock(Instrument.class);
        when(first.id()).thenReturn(1);
        when(second.id()).thenReturn(2);
        when(instruments.allInstruments()).thenReturn(List.of(first, second));
        TradingDates dates = mock(TradingDates.class);
        LocalDate today = LocalDate.of(2026, 12, 7);
        when(dates.tradingDateAt(eq(1), any())).thenReturn(today);
        when(dates.tradingDateAt(eq(2), any())).thenReturn(today.minusDays(1));
        service = new DropCopyService(DropCopyService.Settings.DEFAULTS, new ArtioTradeCaptureReportBuilder(),
                sink -> new DropCopyPairer(null, instruments, VenueClock.SYSTEM, dates, sink), VenueClock.SYSTEM,
                dates, instruments, now::get);
        Client five = logon("C5", 5);
        service.sendOnce();

        assertThat(service.earliest()).as("the earlier of the instruments' current dates")
                .isEqualTo(today.minusDays(1));
        five.sent.clear();
        request(five, "T", '0', "20261207-12:00:00");
        service.sendOnce();
        assertThat(five.sent.get(0)).as("covered for every instrument").contains("|750=0|");
    }

    @Test
    @DisplayName("a send refused for back-pressure is sent again; a non-fill or a fill with no id is not paired")
    void backPressureAndNonFills() {
        service.pairer().onEvent(new Fill(1, 0, "X", 5, 0L, now.get(), 0), 0, 7L, 1L);
        assertThat(service.pairer().waiting()).isZero();
        trade(5, 6, 1, now.get());
        Client five = new Client("C5");
        when(five.session.trySend(any(Encoder.class))).thenReturn(-1L);
        service.logon("C5", five.session, 5);
        service.sendOnce();
        request(five, "R", '0', null);
        service.sendOnce();
        assertThat(five.reports()).isEmpty();

        when(five.session.trySend(any(Encoder.class))).thenAnswer(call -> {
            five.sent.add(ArtioOutboundTestSupport.encode(call.getArgument(0)).toString().replace('\u0001', '|'));
            return 1L;
        });
        service.sendOnce();
        assertThat(five.reports()).as("the snapshot's report and the default's").hasSize(2);
    }

    @Test
    @DisplayName("a snapshot passes over other firms' trades and those older than the window, and ends where its "
            + "reports are let go")
    void aSnapshotPassesOverWhatIsNotItsSessions() {
        trade(5, 6, 1, now.get());
        trade(7, 8, 2, now.get()); // another firm's
        trade(5, 6, 3, now.get() - DAY_NS * 10); // older than the window, kept behind newer reports
        trade(5, 6, 4, now.get() - DAY_NS * 9); // the newest earlier date with reports: in the window
        Client five = logon("C5", 5);
        service.sendOnce();
        five.sent.clear();

        request(five, "SNAP", '0', null);
        service.sendOnce();
        assertThat(five.reports()).as("its firm's, within the window").hasSize(2)
                .anySatisfy(r -> assertThat(r).contains("|11=A1|"))
                .anySatisfy(r -> assertThat(r).contains("|11=A4|"));

        send(five, "PARTY", r -> r.parties().partyIDsGroup(1).partyID("P1").partyIDSource('D').partyRole(1));
        service.sendOnce();
        assertThat(five.sent.get(five.sent.size() - 1)).as("a filter by party is refused").contains("|750=2|");

        send(five, "EMPTY", r -> r.datesGroup(1));
        service.window().letGoBefore(LocalDate.of(2999, 1, 1));
        service.sendOnce();
        assertThat(five.sent.stream().filter(m -> m.contains("|568=EMPTY|") && m.contains("|35=AE|"))).as(
                "a snapshot whose reports are let go ends").isEmpty();
    }

    @Test
    @DisplayName("a snapshot longer than one turn is sent over several, and logging off ends the session")
    void aLongSnapshotAndALogoff() {
        for (int i = 1; i <= 70; i++) {
            trade(5, 6, i, now.get());
        }
        Client five = logon("C5", 5);
        service.sendOnce();
        service.sendOnce();
        five.sent.clear();
        request(five, "LONG", '0', null);
        service.sendOnce();
        service.sendOnce();
        assertThat(five.reports()).hasSize(70).last().asString().contains("|912=Y|");

        service.logoff("C5", mock(Session.class)); // a session since replaced: nothing changes
        service.logoff("C5", five.session);
        service.sendOnce();
        trade(5, 6, 71, now.get());
        service.sendOnce();
        assertThat(five.reports()).as("nothing after the logoff").hasSize(70);
    }

    @Test
    @DisplayName("a partition keeps only its firms' trades")
    void aPartitionKeepsOnlyItsFirms() {
        service = new DropCopyService(DropCopyService.Settings.DEFAULTS, new ArtioTradeCaptureReportBuilder(),
                sink -> new DropCopyPairer(null, null, VenueClock.SYSTEM, null, sink), VenueClock.SYSTEM, null, null,
                now::get, Set.of(5));
        trade(5, 6, 1, now.get());
        trade(7, 8, 2, now.get());
        trade(9, 5, 3, now.get());
        service.sendOnce();

        assertThat(service.window().end() - service.window().base()).as("trades 1 and 3, of firm 5").isEqualTo(2);
    }

    @Test
    @DisplayName("a snapshot whose reports leave the window before they are sent is answered with how many")
    void aSnapshotsShortfallIsTold() {
        // The default subscription off, so that the session's own live place is not behind the window too.
        service = new DropCopyService(new DropCopyService.Settings(2, SECOND_NS, 60_000L, false),
                new ArtioTradeCaptureReportBuilder(),
                sink -> new DropCopyPairer(null, null, VenueClock.SYSTEM, null, sink), VenueClock.SYSTEM, null, null,
                now::get);
        trade(5, 6, 1, now.get());
        trade(5, 6, 2, now.get());
        Client five = new Client("C5");
        when(five.session.trySend(any(Encoder.class))).thenReturn(-1L); // back-pressured: nothing goes yet
        service.logon("C5", five.session, 5);
        service.sendOnce();
        request(five, "R", '0', null);
        service.sendOnce();
        service.window().letGoBefore(LocalDate.of(2999, 1, 1)); // the window moves on meanwhile

        when(five.session.trySend(any(Encoder.class))).thenAnswer(call -> {
            five.sent.add(ArtioOutboundTestSupport.encode(call.getArgument(0)).toString().replace('\u0001', '|'));
            return 1L;
        });
        service.sendOnce();
        service.sendOnce();

        assertThat(five.sent).anySatisfy(m -> assertThat(m).contains("|35=AQ|", "|568=R|", "|748=2|"))
                .anySatisfy(m -> assertThat(m).contains("|35=AQ|", "|568=R|", "|750=1|", "left the window"));
    }

    @Test
    @DisplayName("two requests while the first's answer waits are both answered, in order")
    void twoRequestsAreBothAnswered() {
        Client five = new Client("C5");
        when(five.session.trySend(any(Encoder.class))).thenReturn(-1L);
        service.logon("C5", five.session, 5);
        service.sendOnce();
        request(five, "FIRST", '0', null);
        request(five, "SECOND", '0', null);
        service.sendOnce();
        when(five.session.trySend(any(Encoder.class))).thenAnswer(call -> {
            five.sent.add(ArtioOutboundTestSupport.encode(call.getArgument(0)).toString().replace('\u0001', '|'));
            return 1L;
        });
        service.sendOnce();

        assertThat(five.sent.stream().filter(m -> m.contains("|35=AQ|")).map(m -> m.contains("|568=FIRST|")
                ? "FIRST" : "SECOND").toList()).containsExactly("FIRST", "SECOND");
    }

    @Test
    @DisplayName("a reset also runs what was added to it (T-0617: the drop-copy role's RFQ pairing)")
    void aResetAlsoRunsWhatWasAdded() {
        java.util.concurrent.atomic.AtomicInteger resets = new java.util.concurrent.atomic.AtomicInteger();
        service.alsoOnReset(resets::incrementAndGet);

        service.reset();
        service.reset();

        assertThat(resets).hasValue(2);
    }

    @Test
    @DisplayName("a test venue's reset lets the reports go without logging a session out")
    void aResetKeepsTheSessions() {
        trade(5, 6, 1, now.get());
        Client five = logon("C5", 5);
        service.sendOnce();
        five.sent.clear();
        service.reset();
        service.sendOnce();
        trade(5, 6, 2, now.get() + SECOND_NS * 5);
        service.sendOnce();

        assertThat(five.reports()).as("the report after the reset; none logged it out").isNotEmpty()
                .allSatisfy(r -> assertThat(r).contains("|11=A2|"));
    }

    @Test
    @DisplayName("a report a slower shard read after the request comes live and marked; a request from the "
            + "earliest kept time, or within the margin of it, is accepted")
    void aLateShardAndRequestsAtTheWindowsEdge() {
        Client five = logon("C5", 5);
        service.sendOnce();
        five.sent.clear();
        request(five, "R", '0', null);
        service.sendOnce();
        trade(5, 6, 1, now.get() - SECOND_NS * 30); // made before the request, read after it
        service.sendOnce();
        assertThat(five.reports()).hasSize(1).allSatisfy(r -> assertThat(r).contains("|97=Y|")
                .doesNotContain("|568="));

        String earliest = service.earliest().format(DateTimeFormatter.BASIC_ISO_DATE) + "-00:00:00";
        String withinMargin = service.earliest().format(DateTimeFormatter.BASIC_ISO_DATE) + "-00:00:30";
        for (final String start : List.of(earliest, withinMargin)) {
            five.sent.clear();
            request(five, "EDGE", '0', start);
            service.sendOnce();
            assertThat(five.sent.get(0)).as("from %s", start).contains("|35=AQ|", "|750=0|");
        }
    }

    @Test
    @DisplayName("Codex's review: a report and a Logon keep their order; a late report older than the window is sent; "
            + "a filter outside the four is refused")
    void codexsBranchFindings() {
        service = new DropCopyService(new DropCopyService.Settings(2, SECOND_NS, 60_000L, false),
                new ArtioTradeCaptureReportBuilder(),
                sink -> new DropCopyPairer(null, null, VenueClock.SYSTEM, null, sink), VenueClock.SYSTEM, null, null,
                now::get);
        Client five = new Client("C5");
        service.logon("C5", five.session, 5); // queued first ...
        trade(5, 6, 1, now.get() + SECOND_NS * 5); // ... then the report: it is after the Logon, so it is the session's
        service.sendOnce();
        service.sendOnce();
        assertThat(five.reports()).as("in the order they came").hasSize(1);

        trade(5, 6, 2, now.get() + SECOND_NS * 6);
        trade(5, 6, 3, now.get() - DAY_NS * 30); // a shard read late, older than the window
        service.sendOnce();
        assertThat(five.reports()).as("a late report older than the window is still sent").hasSize(3);

        five.sent.clear();
        send(five, "ORDER", r -> r.orderID("O-1"));
        service.sendOnce();
        assertThat(five.sent.get(0)).as("an OrderID filter is refused").contains("|35=AQ|", "|750=2|");
        assertThat(DropCopyService.unsupportedField(new UnsafeBuffer("568=A\u0001569=0\u0001".getBytes(
                StandardCharsets.US_ASCII)), 0, 12)).isFalse();
    }

    @Test
    @DisplayName("Codex's second review: a late report of an earlier date after the Logon is sent; a snapshot holds "
            + "to the window; a data field's bytes are not read as fields")
    void codexsSecondBranchFindings() {
        LocalDate today = LocalDate.ofInstant(Instant.ofEpochMilli(now.get() / 1_000_000L), ZoneOffset.UTC);
        long keptDay = today.minusDays(3).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() * 1_000_000L;
        trade(5, 6, 1, keptDay + DAY_NS / 2); // the newest earlier date with reports: kept
        trade(5, 6, 2, keptDay - SECOND_NS * 15); // the date before it, behind it: expired
        Client five = logon("C5", 5);
        service.sendOnce();
        trade(5, 6, 3, keptDay + DAY_NS / 2 + SECOND_NS); // read after the Logon, of an earlier trading date
        service.sendOnce();
        assertThat(five.reports().stream().filter(r -> r.contains("|11=A3|"))).as("a report read after the Logon")
                .hasSize(1);

        five.sent.clear();
        request(five, "T", '0', today.minusDays(3).format(DateTimeFormatter.BASIC_ISO_DATE) + "-00:00:30");
        service.sendOnce();
        assertThat(five.reports()).as("the snapshot: the kept date's two, not the expired one within the margin")
                .hasSize(2).noneMatch(r -> r.contains("|11=A2|"));

        String data = "568=A\u0001569=0\u0001354=8\u0001355=X\u0001999=YZ\u0001";
        assertThat(DropCopyService.unsupportedField(new UnsafeBuffer(data.getBytes(StandardCharsets.US_ASCII)), 0,
                data.length())).as("a SOH and a tag inside EncodedText's bytes").isFalse();
    }

    private void send(final Client client, final String id, final Consumer<TradeCaptureReportRequestEncoder> shape) {
        TradeCaptureReportRequestEncoder request = new TradeCaptureReportRequestEncoder().tradeRequestID(id)
                .tradeRequestType(0);
        shape.accept(request);
        ArtioOutboundTestSupport.EncodedFrame frame = ArtioOutboundTestSupport.encode(request);
        service.onRequest(client.name, frame.buffer(), frame.offset(), frame.length());
    }

    private void request(final Client client, final String id, final char type,
            final @Nullable String transactTime) {
        TradeCaptureReportRequestEncoder request = new TradeCaptureReportRequestEncoder().tradeRequestID(id)
                .tradeRequestType(0).subscriptionRequestType(type);
        if (transactTime != null) {
            request.datesGroup(1).transactTime(transactTime.getBytes(StandardCharsets.US_ASCII));
        }
        ArtioOutboundTestSupport.EncodedFrame frame = ArtioOutboundTestSupport.encode(request);
        service.onRequest(client.name, frame.buffer(), frame.offset(), frame.length());
    }
}
