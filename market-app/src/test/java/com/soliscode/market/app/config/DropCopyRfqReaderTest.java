/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.session.ArtioTradeCaptureReportBuilder;
import com.soliscode.market.session.DropCopyPairer;
import com.soliscode.market.session.DropCopyService;
import com.soliscode.market.session.DropCopyTradeRecord;
import com.soliscode.market.session.RfqDropCopy;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.artiogen.builder.TradeCaptureReportEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0617 (ADR 067, section 9): the drop-copy role's reader of RFQ's output: the context taken in, a trade's two
/// legs paired by trade id into one report to each side's firm, a firm outside the partition left out, the reset,
/// and the role's wiring with and without RFQ's settings.
@Tag("unit")
class DropCopyRfqReaderTest {

    private static final int REQUESTER = 1;
    private static final int DEALER = 2;
    private static final long RFQ = 7L;
    private static final long QUOTE = 9L;
    private static final long RESPONSE = 11L;
    private static final long TRADE = 50L;
    private static final Place PLACE = new Place(1L, 1L, 15, 1L, 0, 1L, 0L);

    private final FakeSource source = new FakeSource();
    private final DropCopyService service = mock(DropCopyService.class);
    private final List<DropCopyService> running = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        running.forEach(DropCopyService::stop);
    }

    /// An RFQ event, of the fields the reader reads.
    private record Ev(int eventType, int participantId, long rfqId, long quoteId, long tradeId, int side,
            String text, int clientIdKind, long venueId, long requestRef, int accountId) implements RfqEvent {
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public int instrumentId() { return 3; }
        @Override public long price() { return 1_000_000L; }
        @Override public long quantity() { return 5L; }
        @Override public long transactTimeMs() { return 1_700_000_000_000L; }
    }

    private static Ev participant(final int number, final String compId) {
        return new Ev(RfqEvent.PARTICIPANT, number, 0L, 0L, 0L, 0, compId, 0, 0L, 0L, 0);
    }

    private static Ev context(final int participant, final int kind, final String id, final long venueId) {
        return new Ev(RfqEvent.RFQ_CONTEXT, participant, RFQ, 0L, 0L, 0, id, kind, venueId, 0L, 0);
    }

    private static Ev leg(final int participant, final long tradeId, final int side, final int account) {
        return new Ev(RfqEvent.TRADE_EXECUTED, participant, RFQ, QUOTE, tradeId, side, "", 0, 0L,
                participant == REQUESTER ? RESPONSE : 0L, account);
    }

    /// The output as a test gives it.
    private static final class FakeSource implements DropCopyRfqReader.Source {
        boolean started;
        boolean caughtUp;
        boolean closed;

        @Override
        public void start() {
            started = true;
        }

        @Override
        public boolean caughtUp() {
            return caughtUp;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private DropCopyRfqReader reader(final DropCopyService copies) {
        RfqDropCopy reports = new RfqDropCopy(copies, compId -> "REQ1".equals(compId) ? 7
                : "DLR1".equals(compId) ? 8 : "DLR2".equals(compId) ? 9 : 0, id -> "ACC" + id, id -> "UST10Y",
                () -> 0L);
        return new DropCopyRfqReader(handler -> source, reports, null);
    }

    private static void context(final DropCopyRfqReader reader) {
        reader.onEvent(PLACE, participant(REQUESTER, "REQ1"));
        reader.onEvent(PLACE, participant(DEALER, "DLR1"));
        reader.onEvent(PLACE, context(REQUESTER, RfqEvent.CLIENT_ID_QUOTE_REQ_ID, "QR-1", RFQ));
        reader.onEvent(PLACE, context(DEALER, RfqEvent.CLIENT_ID_QUOTE_ID, "DQ-1", QUOTE));
        reader.onEvent(PLACE, context(REQUESTER, RfqEvent.CLIENT_ID_QUOTE_RESP_ID, "RESP-1", RESPONSE));
    }

    @Test
    @DisplayName("a trade's two legs are one report, with each side's ids and firm from the context records")
    void aTradesTwoLegsAreOneReportWithEachSidesIdsAndFirm() {
        DropCopyRfqReader reader = reader(service);
        context(reader);

        reader.onEvent(PLACE, leg(REQUESTER, TRADE, 0, 5));
        verify(service, never()).onRfqTrade(any(), eq(3));
        reader.onEvent(PLACE, leg(DEALER, TRADE, 1, 6));

        ArgumentCaptor<DropCopyTradeRecord> copied = ArgumentCaptor.forClass(DropCopyTradeRecord.class);
        verify(service).onRfqTrade(copied.capture(), eq(3));
        DropCopyTradeRecord record = copied.getValue();
        assertThat(record.mechanism()).isEqualTo(DropCopyTradeRecord.RFQ);
        assertThat(record.secondaryExecId()).as("its report id is R and the trade id").isEqualTo(TRADE);
        assertThat(record.aggressorFirmId()).isEqualTo(7);
        assertThat(record.passiveFirmId()).isEqualTo(8);
        assertThat(record.aggressorSide().orderIdText()).isEqualTo("R7-1");
        assertThat(record.aggressorSide().clOrdId()).isEqualTo("RESP-1");
        assertThat(record.aggressorSide().account()).isEqualTo("ACC5");
        assertThat(record.passiveSide().orderIdText()).isEqualTo("R7-2");
        assertThat(record.passiveSide().clOrdId()).isEqualTo("DQ-1");
        assertThat(record.passiveSide().account()).isEqualTo("ACC6");
    }

    @Test
    @DisplayName("a leg whose partner is missing is not reported, and the next trade is")
    void aLegWhosePartnerIsMissingIsNotReported() {
        DropCopyRfqReader reader = reader(service);
        context(reader);

        reader.onEvent(PLACE, leg(REQUESTER, TRADE, 0, 5));
        reader.onEvent(PLACE, leg(REQUESTER, TRADE + 1, 0, 5));
        reader.onEvent(PLACE, context(DEALER, RfqEvent.CLIENT_ID_QUOTE_ID, "DQ-2", QUOTE + 1));
        reader.onEvent(PLACE, leg(DEALER, TRADE + 1, 1, 6));

        ArgumentCaptor<DropCopyTradeRecord> copied = ArgumentCaptor.forClass(DropCopyTradeRecord.class);
        verify(service).onRfqTrade(copied.capture(), eq(3));
        assertThat(copied.getValue().secondaryExecId()).isEqualTo(TRADE + 1);
    }

    @Test
    @DisplayName("drop copy's reset lets go of the leg waiting for its partner, and the context stays")
    void dropCopysResetLetsGoOfTheWaitingLeg() {
        DropCopyService real = started(null);
        DropCopyRfqReader reader = reader(service);
        real.alsoOnReset(reader::reset);
        context(reader);

        reader.onEvent(PLACE, leg(REQUESTER, TRADE, 0, 5));
        real.reset();
        reader.onEvent(PLACE, leg(DEALER, TRADE, 1, 6));
        verify(service, never()).onRfqTrade(any(), eq(3));

        reader.onEvent(PLACE, leg(REQUESTER, TRADE + 1, 0, 5));
        reader.onEvent(PLACE, leg(DEALER, TRADE + 1, 1, 6));
        ArgumentCaptor<DropCopyTradeRecord> copied = ArgumentCaptor.forClass(DropCopyTradeRecord.class);
        verify(service).onRfqTrade(copied.capture(), eq(3));
        assertThat(copied.getValue().aggressorSide().clOrdId()).as("the context is kept").isEqualTo("RESP-1");
    }

    @Test
    @DisplayName("each side's firm's session gets the report once, and a firm outside the partition none")
    void eachSidesFirmGetsTheReportAndAFirmOutsideThePartitionNone() {
        DropCopyService copies = started(Set.of(7));
        List<String> seven = logon(copies, "C7", 7);
        DropCopyRfqReader reader = reader(copies);
        context(reader);
        reader.onEvent(PLACE, participant(3, "DLR2"));

        reader.onEvent(PLACE, leg(REQUESTER, TRADE, 0, 5));
        reader.onEvent(PLACE, leg(DEALER, TRADE, 1, 6));
        // A trade between firms 8 and 9, outside the partition of firm 7.
        reader.onEvent(PLACE, new Ev(RfqEvent.TRADE_EXECUTED, DEALER, RFQ, QUOTE, TRADE + 1, 0, "", 0, 0L, 0L, 6));
        reader.onEvent(PLACE, new Ev(RfqEvent.TRADE_EXECUTED, 3, RFQ, QUOTE, TRADE + 1, 1, "", 0, 0L, 0L, 8));
        reader.onEvent(PLACE, leg(REQUESTER, TRADE + 2, 0, 5));
        reader.onEvent(PLACE, leg(DEALER, TRADE + 2, 1, 6));

        awaitUntil(() -> seven.size() >= 2);
        pause();
        assertThat(seven).as("the trade between firms 8 and 9 is not the partition's").hasSize(2);
        assertThat(seven.get(0)).contains("\"TradeReportID\": \"R50\"", "R7-1", "R7-2", "RESP-1");

        DropCopyService both = started(null);
        List<String> firm7 = logon(both, "C7", 7);
        List<String> firm8 = logon(both, "C8", 8);
        DropCopyRfqReader second = reader(both);
        context(second);
        second.onEvent(PLACE, leg(REQUESTER, TRADE, 0, 5));
        second.onEvent(PLACE, leg(DEALER, TRADE, 1, 6));
        awaitUntil(() -> firm7.size() == 1 && firm8.size() == 1);
        pause();
        assertThat(firm7).singleElement().asString().contains("\"ClOrdID\": \"RESP-1\"");
        assertThat(firm8).singleElement().asString().contains("\"ClOrdID\": \"DQ-1\"");
    }

    private static void awaitUntil(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - deadline).as("waited too long").isNegative();
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }

    /// Long enough for the sender to send what else it would.
    private static void pause() {
        java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200));
    }

    private DropCopyService started(final @Nullable Set<Integer> firms) {
        DropCopyService copies = new DropCopyService(DropCopyService.Settings.DEFAULTS,
                new ArtioTradeCaptureReportBuilder(),
                sink -> new DropCopyPairer(null, null, VenueClock.SYSTEM, null, sink), VenueClock.SYSTEM, null, null,
                DropCopyService::realEpochNanos, firms);
        copies.start();
        running.add(copies);
        return copies;
    }

    private static List<String> logon(final DropCopyService copies, final String name, final int firm) {
        List<String> reports = new CopyOnWriteArrayList<>();
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn(name);
        when(session.compositeKey()).thenReturn(key);
        when(session.trySend(any(Encoder.class))).thenAnswer(call -> {
            Object message = call.getArgument(0);
            if (message instanceof TradeCaptureReportEncoder) {
                reports.add(message.toString());
            }
            return 1L;
        });
        copies.logon(name, session, firm);
        return reports;
    }

    @Test
    @DisplayName("the reader is caught up when its output is, starts and closes it; one of no cluster is caught up")
    void theReaderFollowsItsOutputAndOneOfNoClusterIsCaughtUp() throws Exception {
        AutoCloseable driver = mock(AutoCloseable.class);
        DropCopyRfqReader reader = new DropCopyRfqReader(handler -> source, mock(RfqDropCopy.class), driver);
        reader.start();
        assertThat(source.started).isTrue();
        assertThat(reader.caughtUp()).isFalse();
        source.caughtUp = true;
        assertThat(reader.caughtUp()).isTrue();
        reader.close();
        assertThat(source.closed).isTrue();
        verify(driver).close();

        DropCopyRfqReader none = DropCopyRfqReader.none(mock(RfqDropCopy.class));
        none.start();
        assertThat(none.caughtUp()).isTrue();
        none.close();
    }

    @Test
    @DisplayName("Logons wait for both readers to catch up")
    void logonsWaitForBothReaders() {
        DropCopyRoleReader shards = mock(DropCopyRoleReader.class);
        DropCopyRfqReader rfq = new DropCopyRfqReader(handler -> source, mock(RfqDropCopy.class), null);
        BooleanSupplier gate = DropCopyRoleConfiguration.caughtUp(shards, rfq);

        assertThat(gate.getAsBoolean()).isFalse();
        when(shards.caughtUp()).thenReturn(true);
        assertThat(gate.getAsBoolean()).as("RFQ's reader not caught up").isFalse();
        source.caughtUp = true;
        assertThat(gate.getAsBoolean()).isTrue();
        when(shards.caughtUp()).thenReturn(false);
        assertThat(gate.getAsBoolean()).as("the shards' reader not caught up").isFalse();
    }

    private static StandardEnvironment environment(final Map<String, Object> settings) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));
        return environment;
    }

    @Test
    @DisplayName("the role reads no RFQ without RFQ's hosts, and RFQ's output with them")
    void theRoleReadsRfqOnlyWithItsSettings() {
        RfqDropCopy reports = mock(RfqDropCopy.class);
        DropCopyRfqReader none = DropCopyRoleConfiguration.rfqReader(environment(Map.of()), "/tmp/aeron", reports);
        assertThat(none.caughtUp()).as("a reader of nothing").isTrue();

        DropCopyRfqReader reader = DropCopyRoleConfiguration.rfqReader(environment(Map.of(
                "market.rfq.output.hosts", "10.0.0.7", "market.rfq.output.base-port", "40400",
                "market.rfq.output.replay-endpoint", "10.0.0.4:41300")), "/tmp/aeron", reports);
        assertThat(reader.caughtUp()).as("RFQ's output, not yet read").isFalse();
        reader.close();

        assertThatThrownBy(() -> DropCopyRoleConfiguration.rfqReader(environment(Map.of(
                "market.rfq.output.hosts", "10.0.0.7", "market.rfq.output.aeron-dir", "/tmp/rfq")), "/tmp/aeron",
                reports)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.rfq.output.base-port")
                .hasMessageContaining("market.rfq.output.replay-endpoint");
    }

    @Test
    @DisplayName("the role's reports name each side's firm from its session and its account from membership")
    void theRolesReportsNameFirmsAndAccounts() {
        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo("MARKET", "REQ1", 7,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true, RfqRole.BOTH, true));
        MembershipService membership = mock(MembershipService.class);
        when(membership.findAccount(5)).thenReturn(Optional.of(
                new Account(5, 7, "ACC-FIVE", false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L)));
        when(membership.findAccount(6)).thenReturn(Optional.empty());
        InstrumentService instruments = mock(InstrumentService.class);
        when(instruments.findInstrument(3)).thenReturn(Optional.empty());
        RfqDropCopy reports = DropCopyRoleConfiguration.rfqReports(service, registry, membership, instruments,
                VenueClock.SYSTEM);
        DropCopyRfqReader reader = new DropCopyRfqReader(handler -> source, reports, null);
        context(reader);

        reader.onEvent(PLACE, leg(REQUESTER, TRADE, 0, 5));
        reader.onEvent(PLACE, leg(DEALER, TRADE, 1, 6));

        ArgumentCaptor<DropCopyTradeRecord> copied = ArgumentCaptor.forClass(DropCopyTradeRecord.class);
        verify(service).onRfqTrade(copied.capture(), eq(3));
        assertThat(copied.getValue().aggressorFirmId()).isEqualTo(7);
        assertThat(copied.getValue().passiveFirmId()).as("no session of the dealer's").isZero();
        assertThat(copied.getValue().aggressorSide().account()).isEqualTo("ACC-FIVE");
        assertThat(copied.getValue().passiveSide().account()).isNull();
        assertThat(copied.getValue().symbol()).isEqualTo("3");

        RfqDropCopy noMembers = DropCopyRoleConfiguration.rfqReports(service, registry, null, instruments,
                VenueClock.SYSTEM);
        assertThat(noMembers).isNotNull();
    }
}
