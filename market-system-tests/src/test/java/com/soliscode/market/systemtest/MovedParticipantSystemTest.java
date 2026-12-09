/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.DatagramSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.RollCycle;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.InstantiationAwareBeanPostProcessor;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.RfqClusterSettings;
import com.soliscode.market.cluster.RfqClusterMember;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.MutableRfqCommand;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.PositionFillHandler;
import com.soliscode.market.session.RfqCommandOutbox;
import com.soliscode.market.session.SessionJournalPosition;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.transport.chronicle.ChronicleEventLogTailer;

import static com.soliscode.market.systemtest.RawFixClient.FIX44;
import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.now;
import static com.soliscode.market.systemtest.RawFixClient.type;
import static com.soliscode.market.systemtest.RawFixClient.value;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/// T-0182 (Feature 040 §6.2): the order of a restart's recovery. Between its two steps is the check of
/// participants moved to another FIX version, and nothing has been opened, sent or reported by then.
/// The venue has durable RFQ and binary order entry, so that each poller and binder is there.
@Tag("system")
class MovedParticipantSystemTest {

    private static final String VENUE = "RCMARKET";
    private static final String MOVER = "MOVER";
    private static final String OTHER = "OTHER";
    private static final String TO_SP2 = "--market.oe-fix.dialects." + MOVER + "=fix.5.0sp2.oe.standard";
    private static final List<String> ASKED_FIRST = List.of("artioOutboundEventPoller", "rfqResponsePoller",
            "artioOeEngineBinder", "sessionContextRecoveryHook", "fixpAcceptor", "fixpBinder");
    private static final DateTimeFormatter FIX_SECONDS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss").withZone(ZoneOffset.UTC);
    /// Long enough for what a step leaves to other threads.
    private static final long SETTLE_NANOS = 1_000_000_000L;

    @TempDir
    Path dir;

    @Test
    @DisplayName("with an open order a move is refused whatever is created first, with nothing reported, and undoing "
            + "it delivers the waiting fill and RFQ trade; with none, each version goes on with its own session")
    void aMoveIsRefusedAndUndoneAndThenMade() throws Exception {
        int nextMover;
        int nextOther;
        int lastFromVenue;
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port, 0, "");
                RawFixClient mover = new RawFixClient(port, FIX44, MOVER, VENUE, 1);
                RawFixClient other = new RawFixClient(port, FIX44, OTHER, VENUE, 1)) {
            mover.logon("");
            other.logon("");
            LockSupport.parkNanos(SETTLE_NANOS); // the RFQ engine hears of the dealer's logon
            mover.send("D", order("B1", '1', 10, "100"));
            mover.report("B1", '0');
            String quote = mover.requestQuote(other, "Q1", "200", "");

            // Both trades are made, and neither is reported.
            venue.getBean(ArtioRfqResponsePoller.class).stop();
            mover.hit("HIT1", quote);
            passRiskCheck(venue);
            mover.settle();
            venue.getBean(ArtioOutboundEventPoller.class).pause();
            LockSupport.parkNanos(SETTLE_NANOS);
            other.send("D", order("S1", '2', 4, "100"));
            awaitUnreportedFill(venue);
            LockSupport.parkNanos(SETTLE_NANOS);
            assertThat(mover.application()).noneMatch(m -> value(m, 150).equals("F"));
            nextMover = mover.nextSeqNum();
            nextOther = other.nextSeqNum();
            lastFromVenue = mover.lastReceivedSeqNum();
        }
        int[] nextOtherSeqNum = {nextOther};

        long orders = reported("events-session-position");
        long rfqs = reported("events-rfq/session-position");
        for (final String first : ASKED_FIRST) {
            int oePort = SharedPortAllocator.allocate();
            int fixpPort = SharedPortAllocator.allocate();
            Throwable refused = catchThrowable(() -> start(oePort, fixpPort, first, TO_SP2).close());
            assertThat(refused).as("%s first", first).isNotNull();
            assertThat(refused).rootCause().hasMessage("Start-up refused. MOVER has 1 open order(s) and a saved "
                    + "FIX.4.4 order-entry session, but none for FIXT.1.1. Reports made before its first Logon could"
                    + " be lost. Change its dialect, or the default dialect, back to FIX.4.4 and restart. Before"
                    + " moving it again, close its orders and wait until the venue has reported that they are"
                    + " closed.");
            assertThat(AskFirst.asked).as("%s was asked for before recovery", first).isEqualTo(first);
            for (final int closed : new int[] {oePort, fixpPort}) {
                assertThatThrownBy(() -> new Socket("localhost", closed).close()).isInstanceOf(ConnectException.class);
            }
            assertThat(reported("events-session-position")).as("%s first: orders' reported", first).isEqualTo(orders);
            assertThat(reported("events-rfq/session-position")).as("%s first: RFQ's reported", first).isEqualTo(rfqs);
        }

        int undone = SharedPortAllocator.allocate();
        List<String> held = new CopyOnWriteArrayList<>();
        AskFirst.probe = (beans, step) -> {
            if (step.equals(AskFirst.IN_CATCH_UP)) {
                return; // the test below's
            }
            if (step.equals("after orderContextRecovery")) {
                assertThatThrownBy(() -> new Socket("localhost", undone).close()).as("before the port opens")
                        .isInstanceOf(ConnectException.class);
            } else {
                beans.getBean("artioOeEngineBinder");
                beans.getBean("artioOutboundEventPoller");
                assertLogonRefused(undone, nextOtherSeqNum[0]++); // a refused Logon uses its number
                LockSupport.parkNanos(SETTLE_NANOS);
                assertThat(beans.getBean(SessionJournalPosition.class).reported())
                        .as("the waiting fill is not reported: %s", step).isEqualTo(orders);
                assertThat(beans.getBean(EventLogCatchUpReader.class).rebuilt()).as(step).isFalse();
            }
            held.add(step);
        };
        try (ConfigurableApplicationContext venue = start(undone, 0, "artioOutboundEventPoller");
                RawFixClient mover = new RawFixClient(undone, FIX44, MOVER, VENUE, nextMover);
                RawFixClient other = new RawFixClient(undone, FIX44, OTHER, VENUE, nextOtherSeqNum[0])) {
            assertThat(venue.isActive()).isTrue();
            assertThat(held).as("recovered, before RFQ's catch-up, and after it")
                    .containsExactly("after orderContextRecovery", "before rfqResponsePoller",
                            "before sessionContextRecoveryHook");
            mover.logon("");
            mover.send("2", "7=" + (lastFromVenue + 1) + "|16=0|");
            assertThat(mover.report("B1", 'F')).contains("|32=4|").contains("|151=6|");
            assertThat(mover.report("HIT1", 'F')).contains("|31=200|").contains("|32=100|");
            mover.settle();
            assertThat(mover.application().stream().filter(m -> value(m, 150).equals("F")).map(m -> value(m, 17))
                    .distinct()).as("one order fill and one RFQ trade").hasSize(2);
            mover.send("F", "11=C1|41=B1|55=AAPL|54=1|60=" + now() + "|38=10|");
            mover.report("C1", '4');
            mover.settle();
            mover.logout();
            other.logon("");
            other.send("2", "7=1|16=0|");
            assertThat(other.report("S1", 'F')).as("refused twice in the recovery, and its fill is kept")
                    .contains("|32=4|").contains("|43=Y|");
            other.settle();
            other.logout();
            nextMover = mover.nextSeqNum();
            lastFromVenue = mover.lastReceivedSeqNum();
        }

        int nextSp2;
        int lastSp2;
        int moved = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(moved, 0, "", TO_SP2);
                RawFixClient mover = new RawFixClient(moved, FIXT, MOVER, VENUE, 1)) {
            assertThat(venue.isActive()).isTrue();
            assertThat(mover.logon("")).contains("|34=1|").contains("|1137=9|");
            mover.send("D", order("P1", '1', 10, "90"));
            mover.report("P1", '0');
            mover.send("F", "11=P2|41=P1|55=AAPL|54=1|60=" + now() + "|38=10|");
            mover.report("P2", '4');
            mover.send("2", "7=1|16=0|");
            mover.await(m -> value(m, 43).equals("Y") && value(m, 11).equals("P2"), "the resend");
            mover.settle();
            assertThat(mover.received()).allMatch(m -> m.startsWith("8=FIXT.1.1|"))
                    .noneMatch(m -> value(m, 11).matches("B1|C1|HIT1"));
            assertThat(mover.sp2Problems()).isEmpty();
            mover.logout();
            nextSp2 = mover.nextSeqNum();
            lastSp2 = mover.lastReceivedSeqNum();
        }

        int back = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(back, 0, "");
                RawFixClient mover = new RawFixClient(back, FIX44, MOVER, VENUE, nextMover)) {
            assertThat(venue.isActive()).isTrue();
            assertThat(mover.logon("")).startsWith("8=FIX.4.4|").contains("|34=" + (lastFromVenue + 1) + "|");
            mover.settle();
            assertThat(mover.received()).allMatch(m -> m.startsWith("8=FIX.4.4|"))
                    .noneMatch(m -> value(m, 11).matches("P1|P2"));
            mover.logout();
        }

        int again = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(again, 0, "", TO_SP2);
                RawFixClient mover = new RawFixClient(again, FIXT, MOVER, VENUE, nextSp2)) {
            assertThat(venue.isActive()).isTrue();
            assertThat(mover.logon("")).contains("|34=" + (lastSp2 + 1) + "|");
        }
    }

    @Test
    @DisplayName("the venue starts whichever poller or binder is created first, and takes orders")
    void theVenueStartsWhicheverIsCreatedFirst() throws Exception {
        int seqNum = 1;
        for (final String first : ASKED_FIRST) {
            int port = SharedPortAllocator.allocate();
            try (ConfigurableApplicationContext venue = start(port, 0, first);
                    RawFixClient mover = new RawFixClient(port, FIX44, MOVER, VENUE, seqNum)) {
                assertThat(venue.isActive()).isTrue();
                assertThat(AskFirst.asked).isEqualTo(first);
                mover.logon("");
                String id = "A" + seqNum;
                mover.send("D", order(id, '1', 10, "100"));
                mover.report(id, '0');
                mover.send("F", "11=X" + id + "|41=" + id + "|55=AAPL|54=1|60=" + now() + "|38=10|");
                mover.report("X" + id, '4');
                mover.logout();
                seqNum = mover.nextSeqNum();
            }
        }
    }

    @Test
    @DisplayName("after a restart, and moves refused and undone, the price band uses a rebuilt order fill's price, not "
            + "an RFQ trade's reported then")
    void thePriceBandUsesARebuiltFillsPrice() throws Exception {
        String[] band = {"--market.instruments[0].id=1", "--market.instruments[0].symbol=AAPL",
            "--market.instruments[0].tick=1",
            "--market.instruments[0].lowest-price=0.0001", "--market.instruments[0].highest-price=1000",
            "--market.instruments[0].min-qty=1", "--market.instruments[0].max-qty=10000000",
            "--market.instruments[0].lot-size=1", "--market.instruments[0].shard=0",
            "--market.instruments[0].trading-mode=BOTH", "--market.instruments[0].price-band.enabled=true",
            "--market.instruments[0].price-band.reference=LAST_TRADE",
            "--market.instruments[0].price-band.width-bps=1000"};
        int nextMover;
        int nextOther;
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port, 0, "", band);
                RawFixClient mover = new RawFixClient(port, FIX44, MOVER, VENUE, 1);
                RawFixClient other = new RawFixClient(port, FIX44, OTHER, VENUE, 1)) {
            mover.logon("");
            other.logon("");
            LockSupport.parkNanos(SETTLE_NANOS);
            mover.send("D", order("B1", '1', 20, "100")); // 10 stay open, so that MOVER cannot be moved
            mover.report("B1", '0');
            other.send("D", order("S1", '2', 10, "100"));
            mover.report("B1", 'F');
            other.report("S1", 'F');
            String quote = mover.requestQuote(other, "Q1", "200", "");
            venue.getBean(ArtioRfqResponsePoller.class).stop();
            mover.hit("HIT1", quote);
            passRiskCheck(venue);
            mover.settle();
            LockSupport.parkNanos(SETTLE_NANOS);
            assertThat(mover.application()).noneMatch(m -> value(m, 11).equals("HIT1"));
            nextMover = mover.nextSeqNum();
            nextOther = other.nextSeqNum();
        }

        String[] moved = Stream.concat(Stream.of(band), Stream.of(TO_SP2)).toArray(String[]::new);
        for (int refusals = 0; refusals < 2; refusals++) {
            assertThat(catchThrowable(() -> start(SharedPortAllocator.allocate(), 0, "", moved).close()))
                    .rootCause().hasMessageStartingWith("Start-up refused. MOVER has 1 open order(s)");
        }

        int restarted = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(restarted, 0, "", band);
                RawFixClient mover = new RawFixClient(restarted, FIX44, MOVER, VENUE, nextMover);
                RawFixClient other = new RawFixClient(restarted, FIX44, OTHER, VENUE, nextOther)) {
            LastTradePriceCache.LastTradeEntry prices = venue.getBean(LastTradePriceCache.class).get(1);
            assertThat(prices.rfqLastPx()).as("the RFQ trade was taken").isPositive();
            assertThat(prices.lastUpdateSource()).as("the order fill came last").isZero();
            mover.logon("");
            other.logon("");
            other.send("D", order("N1", '2', 1, "105"));
            assertThat(other.report("N1", '0')).as("within 10%% of 100").contains("|39=0|");
            other.send("D", order("N2", '2', 1, "195"));
            assertThat(other.report("N2", '8')).as("within 10%% of 200 only").contains("|39=8|");
        }
    }

    @Test
    @DisplayName("partway through RFQ's catch-up nothing is open, reported or rebuilt, whichever bean is first, and "
            + "then the waiting fill arrives once")
    void partwayThroughRfqsCatchUp() throws Exception {
        Path base = dir;
        for (final String first : List.of("artioOutboundEventPoller", "sessionContextRecoveryHook",
                "artioOeEngineBinder")) {
            dir = Files.createDirectory(base.resolve(first));
            int nextMover;
            int[] nextOther = new int[1];
            int lastFromVenue;
            int port = SharedPortAllocator.allocate();
            try (ConfigurableApplicationContext venue = start(port, 0, "");
                    RawFixClient mover = new RawFixClient(port, FIX44, MOVER, VENUE, 1);
                    RawFixClient other = new RawFixClient(port, FIX44, OTHER, VENUE, 1)) {
                mover.logon("");
                other.logon("");
                LockSupport.parkNanos(SETTLE_NANOS); // the RFQ engine hears of the dealer's logon
                mover.send("D", order("B1", '1', 10, "100"));
                mover.report("B1", '0');
                String quote = mover.requestQuote(other, "Q1", "200", "");
                venue.getBean(ArtioRfqResponsePoller.class).stop();
                mover.hit("HIT1", quote);
                passRiskCheck(venue);
                mover.settle();
                venue.getBean(ArtioOutboundEventPoller.class).pause();
                LockSupport.parkNanos(SETTLE_NANOS);
                other.send("D", order("S1", '2', 4, "100"));
                awaitUnreportedFill(venue);
                nextMover = mover.nextSeqNum();
                nextOther[0] = other.nextSeqNum();
                lastFromVenue = mover.lastReceivedSeqNum();
            }

            long reported = reported("events-session-position");
            int again = SharedPortAllocator.allocate();
            List<String> held = new CopyOnWriteArrayList<>();
            AskFirst.probe = (beans, step) -> {
                if (step.equals(AskFirst.IN_CATCH_UP) && held.isEmpty()) {
                    held.add(step);
                    beans.getBean("artioOeEngineBinder");
                    beans.getBean("artioOutboundEventPoller");
                    assertLogonRefused(again, nextOther[0]++);
                    LockSupport.parkNanos(SETTLE_NANOS);
                    assertThat(beans.getBean(SessionJournalPosition.class).reported()).as("%s first", first)
                            .isEqualTo(reported);
                    assertThat(beans.getBean(EventLogCatchUpReader.class).rebuilt()).as("%s first", first).isFalse();
                }
            };
            try (ConfigurableApplicationContext venue = start(again, 0, first);
                    RawFixClient mover = new RawFixClient(again, FIX44, MOVER, VENUE, nextMover)) {
                assertThat(held).as("%s first: held in RFQ's catch-up", first).hasSize(1);
                assertThat(AskFirst.asked).isEqualTo(first);
                mover.logon("");
                mover.send("2", "7=" + (lastFromVenue + 1) + "|16=0|");
                assertThat(mover.report("B1", 'F')).contains("|32=4|");
                assertThat(mover.report("HIT1", 'F')).contains("|31=200|");
                mover.settle();
                assertThat(mover.application().stream().filter(m -> value(m, 150).equals("F")
                        && value(m, 11).equals("B1")).map(m -> value(m, 17)).distinct()).hasSize(1);
                LastTradePriceCache.LastTradeEntry prices = venue.getBean(LastTradePriceCache.class).get(1);
                assertThat(prices.rfqLastPx()).isPositive();
                assertThat(prices.lastUpdateSource()).as("the order fill came last").isZero();
            }
        }
    }

    @Test
    @DisplayName("a participant with an open order and an old FIX session that now has FIXP, in the settings or in "
            + "JDBC, does not stop the start, whichever bean is first, and one that still has FIX does")
    void aParticipantThatNowHasFixpDoesNotStopTheStart() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port, 0, "");
                RawFixClient mover = new RawFixClient(port, FIX44, MOVER, VENUE, 1)) {
            assertThat(venue.isActive()).isTrue();
            mover.logon("");
            mover.send("D", order("B1", '1', 10, "90"));
            mover.report("B1", '0');
            mover.settle();
        }
        String sp2 = "--market.oe-fix.default-dialect=fix.5.0sp2.oe.standard";
        assertStillFixIsRefused(sp2);

        String url = "jdbc:h2:mem:moved-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE";
        Flyway.configure().dataSource(url, "sa", "").load().migrate();
        try (Connection db = DriverManager.getConnection(url, "sa", ""); Statement add = db.createStatement()) {
            add.execute("INSERT INTO market_sessions (sender_comp_id, target_comp_id, firm_id, session_type,"
                    + " cancel_on_disconnect, created_at_nanos, updated_at_nanos, protocol)"
                    + " VALUES ('" + VENUE + "', '" + MOVER + "', 1, 'ORDER_ENTRY', FALSE, 0, 0, 'FIXP')");
        }
        String[] inSettings = {sp2, "--market.firms[0].sessions[0].protocol=FIXP"};
        String[] inJdbc = {sp2, "--market.firms[0].sessions[0].target-comp-id=UNUSED",
            "--market.config.source=JDBC", "--market.config.datasource.url=" + url,
            "--market.config.datasource.username=sa", "--market.config.datasource.password="};
        for (final String[] settings : List.of(inSettings, inJdbc)) {
            for (final String first : List.of("artioOeEngineBinder", "sessionContextRecoveryHook")) {
                try (ConfigurableApplicationContext venue =
                        start(SharedPortAllocator.allocate(), 0, first, settings)) {
                    assertThat(AskFirst.asked).isEqualTo(first);
                    SessionRegistry.SessionInfo info = venue.getBean(SessionRegistry.class).get(VENUE, MOVER);
                    assertThat(info).as("%s first, %s", first, settings[1]).isNotNull();
                    assertThat(info.protocol()).isEqualTo(SessionProtocol.FIXP);
                    assertThat(venue.getBean(OrderContextStore.class).countNonTerminal(0, MOVER))
                            .as("its order is open").isEqualTo(1);
                }
            }
        }
        assertStillFixIsRefused(sp2);
    }

    private void assertStillFixIsRefused(final String setting) {
        assertThat(catchThrowable(() -> start(SharedPortAllocator.allocate(), 0, "", setting).close()))
                .rootCause().hasMessageStartingWith("Start-up refused. MOVER has 1 open order(s)");
    }

    @Test
    @DisplayName("an order whose final fill is not reported is open: the move is refused, and made once it is reported")
    void aFinalFillMustBeReportedFirst() throws Exception {
        int next;
        int lastFromVenue;
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port, 0, "");
                RawFixClient mover = new RawFixClient(port, FIX44, MOVER, VENUE, 1);
                RawFixClient other = new RawFixClient(port, FIX44, OTHER, VENUE, 1)) {
            mover.logon("");
            other.logon("");
            mover.send("D", order("B1", '1', 4, "100"));
            mover.report("B1", '0');
            mover.settle();
            venue.getBean(ArtioOutboundEventPoller.class).pause();
            LockSupport.parkNanos(SETTLE_NANOS);
            other.send("D", order("S1", '2', 4, "100"));
            awaitUnreportedFill(venue);
            assertThat(mover.application()).noneMatch(m -> value(m, 150).equals("F"));
            next = mover.nextSeqNum();
            lastFromVenue = mover.lastReceivedSeqNum();
        }
        long reported = reported("events-session-position");
        assertThat(catchThrowable(() -> start(SharedPortAllocator.allocate(), 0, "", TO_SP2).close()))
                .rootCause().hasMessageStartingWith("Start-up refused. MOVER has 1 open order(s)");
        assertThat(reported("events-session-position")).isEqualTo(reported);

        int undone = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(undone, 0, "");
                RawFixClient mover = new RawFixClient(undone, FIX44, MOVER, VENUE, next)) {
            assertThat(venue.isActive()).isTrue();
            mover.logon("");
            mover.send("2", "7=" + (lastFromVenue + 1) + "|16=0|");
            assertThat(mover.report("B1", 'F')).contains("|39=2|").contains("|32=4|").contains("|151=0|");
            mover.settle();
            mover.logout();
        }
        int moved = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(moved, 0, "", TO_SP2);
                RawFixClient mover = new RawFixClient(moved, FIXT, MOVER, VENUE, 1)) {
            assertThat(venue.isActive()).isTrue();
            assertThat(mover.logon("")).contains("|34=1|");
        }
    }

    @Test
    @DisplayName("a refused move expires no overdue good-till-date order: the start after it is undone does")
    void aRefusedMoveExpiresNothing() throws Exception {
        int next;
        int lastFromVenue;
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port, 0, "");
                RawFixClient mover = new RawFixClient(port, FIX44, MOVER, VENUE, 1)) {
            mover.logon("");
            String expiry = FIX_SECONDS.format(venue.getBean(VenueClock.class).instant().plusSeconds(3));
            mover.send("D", order("G1", '1', 10, "90").replace("|59=0|", "|59=6|126=" + expiry + "|"));
            mover.report("G1", '0');
            mover.settle();
            next = mover.nextSeqNum();
            lastFromVenue = mover.lastReceivedSeqNum();
        }
        LockSupport.parkNanos(4_000_000_000L); // now it is overdue
        long commands = entries("commands", LegacyRollCycles.HOURLY);
        long reports = orderEvents();
        long contexts = entries("events/session-context", LegacyRollCycles.DAILY);
        assertThat(commands).as("G1 is in matching's command log").isPositive();
        assertThat(reports).as("and its acceptance in the event log").isPositive();
        assertThat(contexts).as("and the order in the context log").isPositive();
        assertThat(catchThrowable(() -> start(SharedPortAllocator.allocate(), 0, "", TO_SP2).close()))
                .rootCause().hasMessageStartingWith("Start-up refused. MOVER has 1 open order(s)");
        assertThat(entries("commands", LegacyRollCycles.HOURLY)).as("the refused start sent matching nothing")
                .isEqualTo(commands);
        assertThat(orderEvents()).as("matching did nothing to an order").isEqualTo(reports);
        assertThat(entries("events/session-context", LegacyRollCycles.DAILY)).as("nor did the session layer")
                .isEqualTo(contexts);

        int undone = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(undone, 0, "");
                RawFixClient mover = new RawFixClient(undone, FIX44, MOVER, VENUE, next)) {
            assertThat(venue.isActive()).isTrue();
            mover.logon("");
            mover.send("2", "7=" + (lastFromVenue + 1) + "|16=0|");
            assertThat(mover.report("G1", 'C')).contains("|39=C|");
            mover.settle();
            assertThat(mover.application().stream().filter(m -> value(m, 150).equals("C")).map(m -> value(m, 17))
                    .distinct()).hasSize(1);
        }
        assertThat(entries("commands", LegacyRollCycles.HOURLY)).as("this start's expiry is in the log")
                .isGreaterThan(commands);
        assertThat(orderEvents()).as("and so is its event").isGreaterThan(reports);
    }

    /// How many of matching's events are an order's, with no venue running. Each start also writes
    /// others, its books' best prices among them.
    private long orderEvents() {
        long count = 0L;
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(dir.resolve("events"))
                .rollCycle(LegacyRollCycles.DAILY).readOnly(true).build()) {
            ChronicleEventLogTailer tailer = new ChronicleEventLogTailer(queue.createTailer());
            for (MatchingEvent event = tailer.poll(); event != null; event = tailer.poll()) {
                if (event.eventType() == EventType.EXEC_REPORT.wireValue()) {
                    count++;
                }
            }
        }
        return count;
    }

    /// How many entries a log has, with no venue running.
    private long entries(final String name, final RollCycle cycle) {
        long count = 0L;
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(dir.resolve(name)).rollCycle(cycle).readOnly(true)
                .build(); ExcerptTailer tailer = queue.createTailer()) {
            while (true) {
                try (DocumentContext entry = tailer.readingDocument()) {
                    if (!entry.isPresent()) {
                        return count;
                    }
                    count++;
                }
            }
        }
    }

    @Test
    @DisplayName("an open FIX 4.4 sell and peg, on SP2 after a move: the peg is reported with no peg field, each can "
            + "be cancelled, and a replace of the sell takes 54=2 and not 54=5")
    void anOpenSellAndPegAfterAMove() throws Exception {
        // A short sale would be kept as this sell is, but none can be entered: FIX 4.4 refuses it too (T-0026).
        String[] pegs = {"--market.matching.peg.enabled=true", "--market.matching.peg.enabled-types=BID_PEG"};
        String[] sp2Pegs = Stream.concat(Stream.of(pegs), Stream.of(TO_SP2)).toArray(String[]::new);
        int nextSp2;
        int first = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(first, 0, "", sp2Pegs);
                RawFixClient mover = new RawFixClient(first, FIXT, MOVER, VENUE, 1)) {
            assertThat(venue.isActive()).isTrue();
            mover.logon("");
            mover.logout();
            nextSp2 = mover.nextSeqNum();
        }
        int back = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(back, 0, "", pegs);
                RawFixClient mover = new RawFixClient(back, FIX44, MOVER, VENUE, 1)) {
            assertThat(venue.isActive()).isTrue();
            mover.logon("");
            mover.send("D", order("B0", '1', 10, "90")); // what the peg follows
            mover.report("B0", '0');
            mover.send("D", order("SS", '2', 10, "110"));
            assertThat(mover.report("SS", '0')).contains("|54=2|");
            mover.send("D", order("PG", '1', 10, "95")+ "1094=5|");
            mover.report("PG", '0');
            mover.settle();
            mover.logout();
        }
        int again = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(again, 0, "", sp2Pegs);
                RawFixClient mover = new RawFixClient(again, FIXT, MOVER, VENUE, nextSp2)) {
            assertThat(venue.isActive()).isTrue();
            mover.logon("");
            mover.send("AF", "584=ALL|585=7|");
            mover.settle();
            List<String> open = mover.application().stream().filter(m -> value(m, 584).equals("ALL")).toList();
            assertThat(open).hasSize(3);
            assertThat(open).filteredOn(m -> value(m, 11).equals("SS")).singleElement().asString()
                    .contains("|54=2|");
            assertThat(open).noneMatch(m -> m.matches(".*\\|(211|835|836|837|838|840|109[46789])=.*"));

            String replace = "|41=SS|55=AAPL|60=" + now() + "|38=20|40=2|44=110|59=0|";
            mover.send("G", "11=R5" + replace + "54=5|");
            assertThat(mover.await(m -> type(m).equals("9") && value(m, 11).equals("R5"), "the refusal"))
                    .contains("|41=SS|").contains("|39=0|").contains("|102=99|")
                    .contains("|58=Unsupported on FIX 5.0 SP2: Side (54) value 5|");
            mover.send("G", "11=R2" + replace + "54=2|");
            assertThat(mover.report("R2", '5')).contains("|54=2|").contains("|38=20|");
            mover.send("F", "11=CS|41=R2|55=AAPL|54=2|60=" + now() + "|38=20|");
            assertThat(mover.report("CS", '4')).contains("|54=2|");
            mover.send("F", "11=CP|41=PG|55=AAPL|54=1|60=" + now() + "|38=10|");
            mover.report("CP", '4');
            mover.settle();
            assertThat(mover.sp2Problems()).isEmpty();
        }
    }

    /// A Logon before recovery is complete is not accepted.
    private static void assertLogonRefused(final int port, final int seqNum) {
        try (RawFixClient client = new RawFixClient(port, FIX44, OTHER, VENUE, seqNum)) {
            client.send("A", "98=0|108=30|");
            long deadline = System.nanoTime() + 20_000_000_000L;
            while (!client.isClosed()) {
                assertThat(System.nanoTime()).as("the refusal; received %s", client.received()).isLessThan(deadline);
                LockSupport.parkNanos(1_000_000L);
            }
            assertThat(client.received()).as("refused, and not for its sequence number")
                    .noneMatch(m -> type(m).equals("A") || m.contains("MsgSeqNum"));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String order(final String clOrdId, final char side, final int quantity, final String price) {
        return "11=" + clOrdId + "|55=AAPL|54=" + side + "|60=" + now() + "|38=" + quantity + "|40=2|44=" + price
                + "|59=0|";
    }

    private long reported(final String file) throws IOException {
        try (SessionJournalPosition positions = SessionJournalPosition.open(dir.resolve(file))) {
            assertThat(positions.fresh()).as("%s exists", file).isFalse();
            return positions.reported();
        }
    }

    /// ADR 065 (section 6): the RFQ engine holds a hit until the requester's gateway answers its risk
    /// check, and that gateway is the response poller the test has stopped, so that the trade is made and
    /// not reported. The test answers in its place, a pass, and waits until the engine has journaled the
    /// trade: an unanswered check is refused "Risk check unavailable" after
    /// `market.rfq.risk.answer-timeout`. T-0617 (ADR 067): the events are read from RFQ's output, the venue's
    /// one-member RFQ cluster's recording.
    private static void passRiskCheck(final ConfigurableApplicationContext venue) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        RfqClusterSettings cluster = venue.getBean(RfqClusterSettings.class);
        String aeronDirectory = venue.getBean(RfqClusterMember.class).spec().aeronDirectory();
        ArrayDeque<RfqEvent> read = new ArrayDeque<>();
        try (RfqOutput events = new RfqOutput(RfqOutput.settings(cluster.hosts(), cluster.basePort(), aeronDirectory,
                cluster.host() + ":" + freeUdpPort(), cluster.host() + ":0", cluster.host() + ":0"),
                OutputFollower.Rules.FROM_THE_FIRST, (place, event) -> read.add(event), "test-rfq-output")) {
            events.startPolled();
            long checkId = 0L;
            while (true) {
                if (read.isEmpty()) {
                    events.poll();
                }
                RfqEvent event = read.poll();
                if (event == null) {
                    assertThat(System.nanoTime()).as("the hit's risk check, then its trade").isLessThan(deadline);
                    LockSupport.parkNanos(1_000_000L);
                } else if (checkId == 0L && event.eventType() == RfqEvent.RISK_CHECK) {
                    checkId = event.checkId();
                    venue.getBean("rfqVenueCommands", RfqCommandOutbox.class).send(new MutableRfqCommand()
                            .commandType(RfqCommandType.RISK_ANSWER.wireValue())
                            .riskAnswer(checkId, RfqCommand.RISK_PASS, ""));
                } else if (checkId != 0L && event.eventType() == RfqEvent.RISK_RESOLVED
                        && event.checkId() == checkId) {
                    assertThat(event.status()).as("the RFQ trade was made").isEqualTo(RfqEvent.RISK_TRADED);
                    return;
                }
            }
        }
    }

    /// A UDP port free now, for a reader's replays.
    private static int freeUdpPort() {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Waits until matching has journaled a fill after the reported position.
    private static void awaitUnreportedFill(final ConfigurableApplicationContext venue) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!unreportedFill(venue)) {
            assertThat(System.nanoTime()).as("an unreported fill").isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    private static boolean unreportedFill(final ConfigurableApplicationContext venue) {
        EventLogTailer tailer = venue.getBean(EventLogTailerSupplier.class)
                .openAt(venue.getBean(SessionJournalPosition.class).reported());
        try {
            for (MatchingEvent event = tailer.poll(); event != null; event = tailer.poll()) {
                if (event.execType() == ExecType.FILL.wireValue() && event.fillQuantity() > 0) {
                    return true;
                }
            }
            return false;
        } finally {
            tailer.close();
        }
    }

    private ConfigurableApplicationContext start(final int port, final int fixpPort, final String first,
            final String... settings) {
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.order-entry.fixp.enabled=true",
                "--market.order-entry.fixp.port=" + fixpPort,
                "--market.order-entry.fixp.bind-host=127.0.0.1",
                "--market.persistence.enabled=true",
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.persistence.session-path=" + dir.resolve("sessions"),
                "--market.eod.output-dir=" + dir.resolve("eod"),
                "--test.ask-first=" + first));
        String[] clients = {MOVER, OTHER, "BINARY"};
        for (int i = 0; i < clients.length; i++) {
            String firm = "--market.firms[" + i + "].";
            args.addAll(List.of(firm + "name=Firm " + i, firm + "id=" + (i + 1), firm + "smp-enabled=false",
                    firm + "sessions[0].target-comp-id=" + clients[i],
                    firm + "sessions[0].cancel-on-disconnect=false",
                    firm + "sessions[0].allowed-instruments=*",
                    clients[i].equals("BINARY") ? firm + "sessions[0].protocol=FIXP"
                            : firm + "sessions[0].heartbeat-interval=30"));
        }
        for (final String setting : settings) { // in place of this method's own
            args.removeIf(arg -> arg.startsWith(setting.substring(0, setting.indexOf('=') + 1)));
            args.add(setting);
        }
        if (args.contains("--market.firms[0].sessions[0].protocol=FIXP")) {
            args.removeIf(arg -> arg.startsWith("--market.firms[0].sessions[0].heartbeat-interval="));
        }
        AskFirst.asked = "";
        ConfigurableApplicationContext venue;
        try {
            venue = new SpringApplicationBuilder(AskFirst.class, MarketApplication.class)
                    .bannerMode(Banner.Mode.OFF).profiles("restart-test", "restart-test-rfq")
                    .web(WebApplicationType.NONE).run(args.toArray(new String[0]));
        } finally {
            AskFirst.probe = null;
        }
        venue.getBean(MarketStateManager.class).open();
        return venue;
    }

    /// Asks for one bean before the venue's own are created, and records it if recovery had not
    /// started. It is the first source, so its bean is the first created.
    @Configuration
    static class AskFirst {

        /// The probe's step while RFQ's catch-up takes a trade.
        static final String IN_CATCH_UP = "in RFQ's catch-up";

        private static volatile String asked = "";
        /// Called at points of the next start: three between its steps, and [#IN_CATCH_UP].
        private static volatile @Nullable BiConsumer<ConfigurableListableBeanFactory, String> probe;

        /// Calls the probe once the first step of the recovery is done, before RFQ's catch-up, and after
        /// it, before the second step applies the price updates.
        @Bean
        static InstantiationAwareBeanPostProcessor prober(final ConfigurableListableBeanFactory beans) {
            return new InstantiationAwareBeanPostProcessor() {
                @Override
                public @Nullable Object postProcessBeforeInstantiation(final Class<?> type, final String name) {
                    if (name.equals("rfqResponsePoller") || name.equals("sessionContextRecoveryHook")) {
                        probe("before " + name);
                    }
                    return null;
                }

                @Override
                public Object postProcessAfterInitialization(final Object bean, final String name) {
                    if (name.equals("orderContextRecovery")) {
                        probe("after " + name);
                    } else if (bean instanceof PositionFillHandler positions) {
                        holdInCatchUp(positions);
                    }
                    return bean;
                }

                /// RFQ's catch-up, on the thread that starts the venue, asks this for each trade it takes.
                private void holdInCatchUp(final PositionFillHandler positions) {
                    Thread starting = Thread.currentThread();
                    EffectiveConfigLookup real = beans.getBean(InstrumentEffectiveConfigResolver.class);
                    positions.setNotionalBasisLookup(new EffectiveConfigLookup() {
                        @Override
                        public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
                            if (Thread.currentThread() == starting) {
                                probe(IN_CATCH_UP);
                            }
                            return real.effectiveValue(instrumentId, field);
                        }
                    });
                }

                private void probe(final String step) {
                    BiConsumer<ConfigurableListableBeanFactory, String> current = probe;
                    if (current != null) {
                        current.accept(beans, step);
                    }
                }
            };
        }

        /// That the bean was asked for.
        record Asked(String name) {
        }

        @Bean
        Asked askedFirst(final ConfigurableListableBeanFactory beans,
                @Value("${test.ask-first:}") final String name) {
            if (!name.isEmpty()) {
                if (!beans.containsSingleton("orderContextRecovery")) {
                    asked = name;
                }
                beans.getBean(name);
            }
            return new Asked(name);
        }
    }
}
