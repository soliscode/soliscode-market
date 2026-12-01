/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.DailySequenceReset;
import com.soliscode.market.session.OeOutboundSender;
import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.SequenceResets;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.MutableOeRejectView;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.engine.SessionInfo;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182 (Feature 040 §6.2): each FIX version's order-entry session, on a real Artio engine, library
/// and archive set up as the venue's are, by the bytes a client gets. The venue's own store, Logon
/// authentication, held sessions, daily reset and sender run against them.
@Tag("integration")
@Timeout(120)
class OrderEntrySessionKeysIT {

    private static final String VENUE = "VENUE";
    private static final String CLIENT = "CLIENT1";
    private static final String V44 = "FIX.4.4";
    private static final String VT = "FIXT.1.1";
    private static final LocalDate DAY = LocalDate.of(2026, 1, 5);
    private static final int FIRST_PORT = 21_000;
    private static final int PORTS = 9_000;
    /// Two processes start far apart, most likely: 97 ports for each process id.
    private static final AtomicInteger NEXT_PORT =
            new AtomicInteger((int) (ProcessHandle.current().pid() * 97 % PORTS));

    @TempDir
    Path dir;

    @Test
    @DisplayName("a participant moved to SP2 and back has each version's own numbers, messages and resends, across "
            + "restarts and a daily reset")
    void aMovedParticipantHasEachVersionsOwnSession() throws Exception {
        long id44;
        long idT;
        int sent44;
        int sentT;
        try (Venue v = new Venue(dir, V44); Client c = new Client(v.port, CLIENT, V44, 1, "")) {
            assertThat(c.logon()).startsWith("8=FIX.4.4|").contains("|34=1|").doesNotContain("|1137=");
            id44 = v.idOf(V44);
            v.report(v.live(id44), "A1");
            await("the live report", () -> c.reports().contains("A1"));
            c.close();
            sent44 = v.reportOffline("A2");
            try (Client fixt = new Client(v.port, CLIENT, VT, 1, "1137=9|")) {
                await("the refusal", () -> !fixt.of("5").isEmpty());
                assertThat(fixt.of("5").getFirst())
                        .contains("|58=BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIXT.1.1|");
            }
            v.requireNoErrors();
        }

        try (Venue v = new Venue(dir, VT)) {
            assertThat(v.offline.participants()).as("the FIX 4.4 session is not current").isEmpty();
            assertThat(v.offline.sessionFor(CLIENT)).as("no SP2 session before its first Logon").isNull();
            assertThat(v.idOf(V44)).as("the same session after a restart").isEqualTo(id44);
            try (Client c = new Client(v.port, CLIENT, VT, 1, "1137=9|")) {
                assertThat(c.logon()).startsWith("8=FIXT.1.1|").contains("|34=1|").contains("|1137=9|");
                idT = v.idOf(VT);
                assertThat(idT).isNotEqualTo(id44);
                v.report(v.live(idT), "T1");
                await("the report", () -> c.reports().contains("T1"));
                c.send("2", "7=1|16=0|");
                await("the resend", () -> c.of("8", "j").stream().anyMatch(m -> m.contains("|43=Y|")));
                c.send("1", "112=END|");
                await("the end of the resend", () -> c.of("0").stream().anyMatch(m -> m.contains("|112=END|")));
                assertThat(c.in).allMatch(m -> m.startsWith("8=FIXT.1.1|"));
                assertThat(c.reports()).containsOnly("T1");
                c.requireNoKeyFields();
            }
            sentT = v.reportOffline("T2");
            v.requireNoErrors();
        }

        try (Venue v = new Venue(dir, V44)) {
            assertThat(v.offline.participants()).containsExactly(CLIENT);
            assertThat(v.idOf(VT)).isEqualTo(idT);
            try (Client c = new Client(v.port, CLIENT, V44, 2, "")) {
                assertThat(c.logon()).contains("|34=" + (sent44 + 1) + "|");
                c.send("2", "7=" + sent44 + "|16=0|");
                await("the offline report", () -> c.reports().contains("A2"));
                assertThat(c.reports()).containsOnly("A2");
                assertThat(c.in).allMatch(m -> m.startsWith("8=FIX.4.4|"));
                c.requireNoKeyFields();
            }
            v.awaitHeld();
            v.reset().onDayEnd(DAY);
            assertThat(v.resets.awaitingFirstLogon(CLIENT, V44)).isTrue();
            assertThat(v.resets.awaitingFirstLogon(CLIENT, VT)).isTrue();
            v.reportOffline("A3");
            try (Client c = new Client(v.port, CLIENT, V44, 1, "")) {
                c.logon();
                c.send("2", "7=1|16=0|");
                await("a report made since the reset", () -> c.reports().contains("A3"));
                assertThat(c.reports()).as("nothing from before the reset").containsOnly("A3");
            }
            v.awaitHeld();
            v.requireNoErrors();
        }

        try (Venue v = new Venue(dir, VT)) {
            assertThat(v.resets.awaitingFirstLogon(CLIENT, V44)).isFalse();
            assertThat(v.resets.awaitingFirstLogon(CLIENT, VT)).as("kept across a restart").isTrue();
            assertThat(sentT).isGreaterThan(1);
            v.reportOffline("T3");
            try (Client c = new Client(v.port, CLIENT, VT, 1, "1137=9|")) {
                assertThat(c.logon()).contains("|1137=9|");
                c.send("2", "7=1|16=0|");
                await("a report made since the reset", () -> c.reports().contains("T3"));
                assertThat(c.reports()).as("not T2").containsOnly("T3");
            }
            v.requireNoErrors();
        }
    }

    @Test
    @DisplayName("after a move back, a Logon that goes on gets a report made before it, and 141=Y or 1 does not")
    void afterAMoveBackOnlyALogonThatGoesOnGetsEarlierReports() throws Exception {
        for (final String how : new String[] {"goes on", "141=Y", "at 1"}) {
            Path store = Files.createDirectory(dir.resolve(how.replace("=", "")));
            try (Venue v = new Venue(store, V44); Client c = new Client(v.port, CLIENT, V44, 1, "")) {
                c.logon();
                v.live(v.idOf(V44)); // acquired: this Venue holds no session it acquires disconnected
                c.close();
                v.awaitHeld();
            }
            try (Venue v = new Venue(store, VT); Client c = new Client(v.port, CLIENT, VT, 1, "1137=9|")) {
                c.logon();
                v.live(v.idOf(VT));
                c.close();
                v.awaitHeld();
            }
            try (Venue v = new Venue(store, V44)) {
                int sent = v.reportOffline("BEFORE");
                boolean goesOn = how.equals("goes on");
                try (Client c = new Client(v.port, CLIENT, V44, goesOn ? 2 : 1, how.equals("141=Y") ? "141=Y|" : "")) {
                    c.logon();
                    c.send("2", "7=" + (goesOn ? sent : 1) + "|16=0|");
                    if (goesOn) {
                        await("the report", () -> !c.reports().isEmpty());
                        assertThat(c.reports()).as(how).containsOnly("BEFORE");
                    } else {
                        await("the resend, of the Logon alone", () -> !c.of("4").isEmpty());
                        assertThat(c.reports()).as(how).isEmpty();
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("an end-of-day marker resets a store once, and the same one resets it again once it was emptied, so "
            + "the end-of-day reports are finished before an upgrade")
    void theSameMarkerAfterTheStoreWasEmptied() throws Exception {
        for (final boolean emptied : new boolean[] {false, true}) {
            Path first = Files.createDirectory(dir.resolve("marker" + emptied));
            try (Venue v = new Venue(first, V44)) {
                v.reset().onDayEnd(DAY);
                assertThat(v.resets.isReset(DAY)).isTrue();
            }
            Path store = emptied ? Files.createDirectory(dir.resolve("emptied")) : first;
            try (Venue v = new Venue(store, V44)) {
                assertThat(v.resets.isReset(DAY)).isEqualTo(!emptied);
                try (Client c = new Client(v.port, CLIENT, V44, 1, "")) {
                    c.logon();
                    v.live(v.idOf(V44));
                }
                int sent = v.reportOffline("KEPT");
                assertThat(sent).isGreaterThan(1);
                v.reset().onDayEnd(DAY);
                assertThat(v.resets.awaitingFirstLogon(CLIENT, V44)).as("reset again").isEqualTo(emptied);
                try (Client c = new Client(v.port, CLIENT, V44, emptied ? 1 : 2, "")) {
                    c.logon();
                    c.send("2", "7=1|16=0|");
                    if (emptied) {
                        await("the resend, of the Logon alone", () -> !c.of("4").isEmpty());
                        assertThat(c.reports()).as("lost").isEmpty();
                    } else {
                        await("the report", () -> c.reports().contains("KEPT"));
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("moved, reset and moved back, a Logon at 1 gets a report made before it, and one with 141=Y does not")
    void movedResetAndMovedBack() throws Exception {
        for (final String afresh : new String[] {"", "141=Y|"}) {
            Path store = Files.createDirectory(dir.resolve("reset" + afresh.length()));
            try (Venue v = new Venue(store, V44)) {
                try (Client c = new Client(v.port, CLIENT, V44, 1, "")) {
                    c.logon();
                    v.live(v.idOf(V44));
                }
                v.reportOffline("BEFORE");
            }
            try (Venue v = new Venue(store, VT)) {
                try (Client c = new Client(v.port, CLIENT, VT, 1, "1137=9|")) {
                    c.logon();
                    v.live(v.idOf(VT));
                }
                v.awaitHeld();
                v.reset().onDayEnd(DAY);
            }
            try (Venue v = new Venue(store, V44)) {
                v.reportOffline("SINCE");
                try (Client c = new Client(v.port, CLIENT, V44, 1, afresh)) {
                    c.logon();
                    c.send("2", "7=1|16=0|");
                    if (afresh.isEmpty()) {
                        await("the report since the reset", () -> c.reports().contains("SINCE"));
                        assertThat(c.reports()).containsOnly("SINCE");
                    } else {
                        await("the resend, of the Logon alone", () -> !c.of("4").isEmpty());
                        assertThat(c.reports()).isEmpty();
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("a participant registered as away at the daily reset gets a report made since it, at its Logon at 1, "
            + "but not with 141=Y, and one that is logged on is not awaited")
    void aParticipantRegisteredAsAwayKeepsReportsMadeSinceTheReset() throws Exception {
        for (final String version : new String[] {V44, VT}) {
            String applVerId = version.equals(VT) ? "1137=9|" : "";
            for (final String afresh : new String[] {"", "141=Y|"}) {
                Path store = Files.createDirectory(dir.resolve(version + afresh.length()));
                try (Venue v = new Venue(store, version)) {
                    try (Client c = new Client(v.port, CLIENT, version, 1, applVerId)) {
                        c.logon();
                        v.live(v.idOf(version));
                    }
                    v.reportOffline("BEFORE");
                    v.resetWithHeldRegisteredAway().onDayEnd(DAY);
                    v.reportOffline("SINCE");
                    boolean awaited = v.resets.awaitingFirstLogon(CLIENT, version);
                    try (Client c = new Client(v.port, CLIENT, version, 1, applVerId + afresh)) {
                        c.logon();
                        c.send("2", "7=1|16=0|");
                        if (afresh.isEmpty()) {
                            await("the report since the reset, on " + version, () -> c.reports().contains("SINCE"));
                            assertThat(c.reports()).containsOnly("SINCE");
                        } else {
                            await("the resend, of the Logon alone", () -> !c.of("4").isEmpty());
                            assertThat(c.reports()).isEmpty();
                        }
                        assertThat(awaited).as("awaited, %s%s", version, afresh).isTrue();
                        v.live(v.idOf(version));
                        v.reset().onDayEnd(DAY.plusDays(1));
                        assertThat(v.resets.awaitingFirstLogon(CLIENT, version)).as("logged on").isFalse();
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("a Logon that resets while connected, which the library answers, gets 1137=9")
    void aLogonThatResetsWhileConnectedGets1137() throws Exception {
        try (Venue v = new Venue(dir, VT); Client c = new Client(v.port, CLIENT, VT, 1, "1137=9|")) {
            c.logon();
            // Past message 1: at 1, Artio takes the client's reset as the answer to its own, with no reply.
            v.report(v.live(v.idOf(VT)), "T1");
            await("the report", () -> c.reports().contains("T1"));
            c.seq = 1;
            c.send("A", "98=0|108=30|141=Y|1137=9|");
            await("the second reply", () -> c.of("A").size() == 2);
            assertThat(c.of("A")).allMatch(m -> m.startsWith("8=FIXT.1.1|") && m.contains("|1137=9|"));
            assertThat(c.of("A").getLast()).contains("|34=1|").contains("|141=Y|");
            v.requireNoErrors();
        }
    }

    @Test
    @DisplayName("only a lookup's local location id is its version, and one with no version ends and finds nothing")
    void onlyTheLocalLocationIdIsTheVersion() throws Exception {
        try (Venue v = new Venue(dir, V44); Client c = new Client(v.port, CLIENT, V44, 1, "143=FIXT.1.1|142=X|")) {
            assertThat(c.logon()).startsWith("8=FIX.4.4|");
            c.requireNoKeyFields();
            long id = v.idOf(V44);
            assertThat(v.idOf(VT)).as("143 chooses nothing").isEqualTo(-1L);
            assertThat(v.lookup(null, null, V44, null)).isEqualTo(id);
            assertThat(v.lookup(null, null, VT, null)).isNull();
            assertThat(v.lookup(V44, null, null, null)).isNull();
            assertThat(v.lookup(null, V44, null, null)).isNull();
            assertThat(v.lookup(null, null, null, V44)).isNull();
            assertThat(v.lookup(null, null, null, null)).isNull();
            v.requireNoErrors();
        }
    }

    @Test
    @DisplayName("a later message with another CompID is refused, naming the field")
    void aLaterMessageWithAnotherCompIdIsRefused() throws Exception {
        for (final String version : List.of(V44, VT)) {
            String logonFields = version.equals(VT) ? "1137=9|" : "";
            for (final String tag : List.of("49", "56")) {
                try (Venue v = new Venue(dir.resolve(version + tag), version);
                        Client c = new Client(v.port, CLIENT, version, 1, logonFields)) {
                    c.logon();
                    v.live(v.idOf(version));
                    c.wrongCompIdTag = tag;
                    c.send("1", "112=WRONG|");
                    await("the refusal", () -> !c.of("3").isEmpty());
                    assertThat(c.of("3").getFirst()).startsWith("8=" + version + "|").contains("|371=" + tag + "|");
                    assertThat(c.of("0")).as("the test request is not answered").isEmpty();
                }
            }
        }
    }

    @Test
    @DisplayName("a wrong 1137 is refused, and so is one that is missing")
    void aWrong1137IsRefused() throws Exception {
        try (Venue v = new Venue(dir, VT)) {
            for (final Map.Entry<String, String> wrong : Map.of("1137=8|", "8", "", "<absent>").entrySet()) {
                try (Client c = new Client(v.port, CLIENT, VT, 1, wrong.getKey())) {
                    await("the refusal", () -> !c.of("5").isEmpty());
                    assertThat(c.of("5").getFirst()).startsWith("8=FIXT.1.1|")
                            .contains("|58=APPLVERID_MISMATCH: expected=9 received=" + wrong.getValue() + "|");
                }
            }
        }
    }

    /// A free port, given once in this process. The engine binds it only after the driver and the archive
    /// have started, so it is below the ports the system gives to outgoing connections (from 32768 on
    /// Linux, and 49152 on macOS): none of those can take it meanwhile.
    private static int freePort() throws IOException {
        for (int tries = 0; tries < PORTS; tries++) {
            int candidate = FIRST_PORT + Math.floorMod(NEXT_PORT.getAndIncrement(), PORTS);
            try (ServerSocket probe = new ServerSocket(candidate, 1, InetAddress.getByName("127.0.0.1"))) {
                return probe.getLocalPort();
            } catch (final BindException e) {
                // in use: the next one
            }
        }
        throw new IllegalStateException("no free port from " + FIRST_PORT);
    }

    private static void await(final String what, final BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out waiting for %s", what).isLessThan(deadline);
            LockSupport.parkNanos(1_000_000L);
        }
    }

    /// The venue's order-entry engine, library and store, in one process, with its participants on
    /// one version's dialect.
    private static final class Venue implements AutoCloseable {
        private final int port;
        private final Map<Long, Session> sessions = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
        private final MediaDriver driver;
        private final OrderEntrySessionStore store;
        private final SequenceResets resets;
        private final OeSessionDialects dialects;
        private final OeOutboundSender sender;
        private final FixEngine engine;
        private final FixLibrary library;
        private final MdArtioLibraryConfiguration.LibraryPoller poller;
        private final OfflineSessions offline;

        Venue(final Path dir, final String version) throws IOException {
            port = freePort();
            ArtioTempArtifacts temp = ArtioTempArtifacts.in(dir.toString());
            // A new driver for each start, so that a restart keeps the store's files alone.
            driver = MediaDriver.launch(new MediaDriver.Context()
                    .aeronDirectoryName(temp.newPath("aeron").toString())
                    .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
            store = new OrderEntrySessionStore(dir.resolve("sessions"), driver.aeronDirectoryName(), temp);
            resets = new SequenceResets(store.sequenceResetsFile());
            dialects = dialects(version);
            sender = new OeOutboundSender(dialects);
            OrderEntryAuthenticationStrategy credentials = new OrderEntryAuthenticationStrategy(
                    new PasswordAuthenticator(),
                    new AuthFailureThrottler(5, Duration.ofSeconds(60), Duration.ofSeconds(60)));
            credentials.setSequenceResets(resets);

            EngineConfiguration e = new EngineConfiguration().bindTo("127.0.0.1", port)
                    .libraryAeronChannel("aeron:ipc").lookupDefaultAcceptorfixDictionary(true)
                    .messageValidationStrategy(MessageValidationStrategy.none()).printStartupWarnings(false)
                    .authenticationStrategy(new OrderEntryLogonAuthenticationStrategy(credentials, dialects,
                            (venue, client) -> false))
                    .monitoringFile(temp.newPath("engine-monitoring").toString());
            e.errorHandlerFactory(buffer -> error -> errors.add("engine: " + error));
            e.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
            SessionArtioLibraryConfiguration.applyStores(e, credentials, store, null);
            SessionArtioLibraryConfiguration.applySetup(e, dialects.setup());
            engine = FixEngine.launch(e);

            LibraryConfiguration l = new LibraryConfiguration().libraryAeronChannels(List.of("aeron:ipc"));
            l.sessionAcquireHandler((session, info) -> acquired(session));
            l.sessionExistsHandler((lib, id, lc, ls, ll, rc, rs, rl, seq, index) ->
                    lib.requestSession(id, FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY, 5_000L));
            l.monitoringFile(temp.newMonitoringFile("library"));
            l.errorHandlerFactory(buffer -> error -> errors.add("library: " + error));
            l.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
            SessionArtioLibraryConfiguration.applySessions(l, dialects.setup());
            library = FixLibrary.connect(l);
            offline = new OfflineSessions(library, engine, VENUE, dialects);
            poller = new MdArtioLibraryConfiguration.LibraryPoller(library, 1);
            poller.start();
            await("the library", library::isConnected);
            offline.holdKnown();
        }

        private static OeSessionDialects dialects(final String version) {
            List<OeFixFormatPlugin> plugins = List.of(new Fix44OeStandardPlugin(), new Fix50Sp2OeStandardPlugin());
            String mapped = plugins.stream().map(p -> p.manifest()).filter(m -> m.beginString().equals(version))
                    .findFirst().orElseThrow().formatId();
            SessionDialectResolver resolver = new SessionDialectResolver(Map.of(CLIENT, mapped), id -> plugins.stream()
                    .map(p -> p.manifest()).filter(m -> m.formatId().equals(id)).findFirst()
                    .map(DialectIdentity::of).or(Optional::empty), "fix.4.4.oe.standard");
            return new OeSessionDialects(plugins, "fix.4.4.oe.standard", resolver, true,
                    OeSessionSetup.byVersion(OeFixConfiguration.SESSION_BEGIN_STRING),
                new Fix44OeStandardPlugin());
        }

        private SessionHandler acquired(final Session session) {
            CompositeKey key = session.compositeKey();
            String version = dialects.setup().versionOf(key);
            String why = dialects.onAcquired(session.id(), key.remoteCompId(), session.connectionId(), version);
            if (why != null) {
                errors.add(why);
            }
            if (!offline.onAcquired(session) && session.state() != SessionState.DISCONNECTED) {
                resets.loggedOn(key.remoteCompId(), version);
                sessions.put(session.id(), session);
                offline.onLoggedOn(session);
            }
            return new Handler(this);
        }

        private void disconnected(final Session session) {
            sessions.remove(session.id());
            if (dialects.isCurrent(session.compositeKey())) {
                offline.hold(session.id());
            }
        }

        long idOf(final String version) {
            return engine.allSessions().stream()
                    .filter(i -> dialects.setup().versionOf(i.sessionKey()).equals(version))
                    .mapToLong(SessionInfo::sessionId).findFirst().orElse(-1L);
        }

        Session live(final long id) {
            await("session " + id, () -> {
                Session session = sessions.get(id);
                return session != null && session.isActive();
            });
            return Objects.requireNonNull(sessions.get(id));
        }

        void awaitHeld() {
            await("the held session", () -> sessions.isEmpty() && offline.participants().contains(CLIENT));
        }

        /// Sends a message on a session in its dialect, with `text` to know it by.
        void report(final Session session, final String text) {
            MutableOeRejectView view = new MutableOeRejectView();
            view.set("D", 0, text);
            assertThat(sender.sendBusinessReject(session, view)).as(text).isPositive();
        }

        int reportOffline(final String text) {
            awaitHeld();
            Session session = Objects.requireNonNull(offline.sessionFor(CLIENT));
            assertThat(session.isConnected()).isFalse();
            report(session, text);
            return session.lastSentMsgSeqNum();
        }

        DailySequenceReset reset() {
            return new DailySequenceReset(engine, VENUE, () -> List.copyOf(sessions.values()), offline, resets,
                    dialects.setup());
        }

        /// A reset that has the held sessions as the venue has those registered as away: among the
        /// registered sessions, and not held.
        DailySequenceReset resetWithHeldRegisteredAway() {
            return new DailySequenceReset(engine, VENUE, offline::sessions,
                    new OfflineSessions(library, engine, VENUE, dialects), resets, dialects.setup());
        }

        @Nullable Long lookup(final @Nullable String localSub, final @Nullable String remoteSub,
                final @Nullable String localLocation, final @Nullable String remoteLocation) {
            Reply<Long> reply = engine.lookupSessionId(VENUE, CLIENT, localSub, remoteSub, localLocation,
                    remoteLocation);
            await("the lookup", () -> !reply.isExecuting());
            return reply.resultIfPresent();
        }

        void requireNoErrors() {
            assertThat(errors).isEmpty();
        }

        @Override
        public void close() {
            poller.stop();
            library.close();
            engine.close();
            store.close();
            driver.close();
        }
    }

    private record Handler(Venue venue) implements SessionHandler {
        @Override
        public Action onMessage(final DirectBuffer buffer, final int offset, final int length, final int libraryId,
                final Session session, final int sequenceIndex, final long messageType, final long timestampInNs,
                final long position, final OnMessageInfo messageInfo) {
            return Action.CONTINUE;
        }

        @Override
        public void onTimeout(final int libraryId, final Session session) {
        }

        @Override
        public void onSlowStatus(final int libraryId, final Session session, final boolean hasBecomeSlow) {
        }

        @Override
        public Action onDisconnect(final int libraryId, final Session session, final DisconnectReason reason) {
            venue.disconnected(session);
            return Action.CONTINUE;
        }

        @Override
        public void onSessionStart(final Session session) {
        }
    }

    /// A client on a plain socket, which keeps each message it gets, with `|` for SOH.
    private static final class Client implements AutoCloseable {
        private final List<String> in = new CopyOnWriteArrayList<>();
        private final String compId;
        private final String version;
        private final Socket socket;
        private int seq;
        private String wrongCompIdTag = "";

        Client(final int port, final String compIdArg, final String versionArg, final int firstSeq,
                final String logonFields) throws IOException {
            this.compId = compIdArg;
            this.version = versionArg;
            this.seq = firstSeq;
            this.socket = new Socket("127.0.0.1", port);
            Thread.ofPlatform().daemon().name("client").start(this::read);
            send("A", "98=0|108=30|" + logonFields);
        }

        void send(final String type, final String body) throws IOException {
            String now = LocalDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS"));
            // Fields 142 and 143 are the header's.
            String rest = "35=" + type + "|49=" + compId("49", compId) + "|56=" + compId("56", VENUE)
                    + "|34=" + seq++ + "|52=" + now + "|"
                    + header(body) + body.replace(header(body), "");
            String head = ("8=" + version + "|9=" + rest.length() + "|" + rest).replace('|', '\u0001');
            int sum = head.chars().sum() & 0xFF;
            socket.getOutputStream().write((head + String.format("10=%03d\u0001", sum))
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
        }

        private String compId(final String tag, final String right) {
            return wrongCompIdTag.equals(tag) ? "OTHER" : right;
        }

        private static String header(final String body) {
            int at = body.indexOf("143=");
            return at < 0 ? "" : body.substring(at);
        }

        private void read() {
            try {
                InputStream stream = socket.getInputStream();
                ByteArrayOutputStream message = new ByteArrayOutputStream();
                for (int b = stream.read(); b >= 0; b = stream.read()) {
                    message.write(b);
                    String text = b == 1 ? message.toString(StandardCharsets.US_ASCII).replace('\u0001', '|') : "";
                    if (text.matches(".*\\|10=\\d{3}\\|")) {
                        in.add(text);
                        message.reset();
                    }
                }
            } catch (final IOException e) {
                in.add("closed: " + e.getMessage());
            }
        }

        List<String> of(final String... types) {
            return in.stream().filter(m -> List.of(types).stream().anyMatch(t -> m.contains("|35=" + t + "|")))
                    .toList();
        }

        String logon() {
            await("the Logon reply", () -> !of("A", "5").isEmpty());
            assertThat(of("A")).as("the Logon was accepted: %s", in).isNotEmpty();
            return of("A").getFirst();
        }

        /// The texts of the venue's messages, resent ones too.
        List<String> reports() {
            return of("j").stream().map(m -> m.replaceAll(".*\\|58=([^|]*)\\|.*", "$1")).toList();
        }

        void requireNoKeyFields() {
            assertThat(in).noneMatch(m -> m.matches(".*\\|(50|57|142|143)=.*"));
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
