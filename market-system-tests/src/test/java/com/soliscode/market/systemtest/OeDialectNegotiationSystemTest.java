/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.plugin.PluginApiVersion;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.ResumingOrderEntryClient.Message;
import com.soliscode.market.test.fix.ResumingOrderEntryClient.Report;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderMassCancelRequestBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0181 (Feature 040 Rules NEG-1 to NEG-6, DEC-4): order-entry sessions each use the dialect their
/// Logon negotiated. The venue loads a second FIX.4.4-family dialect, `test.stub.fix.4.4.oe`, from
/// its plugin directory (`dialect-plugin/src`, compiled here against the `market-plugin-api` jar
/// alone), and maps one participant to it; `OE_DIALECT_NEGOTIATION` is on (the platform-full
/// baseline). The stub upper-cases a lower-case `Symbol` before decoding, marks its reports'
/// `Text (58)`, and does not take a mass cancel, so each direction of a session's dialect shows:
///   - the mapped participant's `55=aapl` order is decoded by the stub and acknowledged in it, while
///     an unmapped participant's is decoded by the default dialect, which leaves it unknown;
///   - the mapped participant's mass cancel is refused with a `35=j`, `380=3`;
///   - a fill made while the mapped participant is logged off is resent, on its next Logon, in the
///     stub dialect;
///   - a FIXT.1.1 Logon from a participant bound to a FIX 4.4 dialect is refused with a FIXT.1.1
///     `Logout` that says why.
@Tag("system")
class OeDialectNegotiationSystemTest {

    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String STUB_FORMAT_ID = "test.stub.fix.4.4.oe";
    private static final String MAPPED = "DIALECTSTUB";
    private static final String PLAIN = "DIALECTPLAIN";
    private static final String FIXT_CLIENT = "DIALECTFIXT";
    private static final String STUB_TEXT = "stub dialect";
    private static final int TAG_TEXT = 58;
    private static final int TAG_BUSINESS_REJECT_REASON = 380;
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @TempDir
    Path dir;

    @Test
    @DisplayName("each session is decoded and encoded by its Logon's dialect, offline reports too")
    void eachSessionIsDecodedAndEncodedByItsLogonsDialect() throws Exception {
        Path plugins = Files.createDirectory(dir.resolve("plugins"));
        compileStub(plugins.resolve("stub-dialect.jar"));
        int port = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(port, plugins);
        ResumingOrderEntryClient mapped = new ResumingOrderEntryClient(MAPPED, ACCEPTOR_COMP_ID);
        ResumingOrderEntryClient plain = new ResumingOrderEntryClient(PLAIN, ACCEPTOR_COMP_ID);
        try {
            assertThat(venue.getBean(OeSessionDialects.class).negotiation()).as("negotiation is on").isTrue();
            venue.getBean(MarketStateManager.class).open();
            assertThat(mapped.connect("localhost", port, true, TIMEOUT)).as("the mapped logon").isTrue();
            assertThat(plain.connect("localhost", port, true, TIMEOUT)).as("the unmapped logon").isTrue();

            // Inbound and outbound through the stub: its lower-case symbol is taken, its Text set.
            String buyId = id();
            mapped.send(order(buyId, "aapl", '1', "10", "1"));
            Report ack = mapped.awaitReport(buyId, '0', TIMEOUT);
            assertThat(ack).as("the stub decoded 55=aapl as AAPL").isNotNull();
            assertThat(Objects.requireNonNull(ack).view().getString(TAG_TEXT)).isEqualTo(STUB_TEXT);

            // The unmapped session's are the default dialect's.
            String lower = id();
            plain.send(order(lower, "aapl", '2', "1", "100"));
            assertThat(plain.awaitReport(lower, '8', TIMEOUT)).as("the default dialect leaves 55=aapl unknown")
                    .isNotNull();
            String upper = id();
            plain.send(order(upper, "AAPL", '2', "1", "100"));
            Report plainAck = plain.awaitReport(upper, '0', TIMEOUT);
            assertThat(plainAck).isNotNull();
            assertThat(Objects.requireNonNull(plainAck).view().isSetField(TAG_TEXT)).as("no stub Text").isFalse();

            // A message type the stub does not declare.
            mapped.send(ArtioOrderMassCancelRequestBuilder.create().clOrdId(id()).massCancelRequestType('7')
                    .build());
            Message reject = mapped.awaitMessage(m -> "j".equals(m.msgType()), TIMEOUT);
            assertThat(reject).as("the mass cancel's 35=j").isNotNull();
            assertThat(Objects.requireNonNull(reject).view().getInt(TAG_BUSINESS_REJECT_REASON)).isEqualTo(3);
            assertThat(reject.view().getString(TAG_TEXT))
                    .isEqualTo("Unsupported message type for dialect " + STUB_FORMAT_ID);

            // A fill while the mapped participant is logged off is resent in its dialect.
            mapped.logout();
            awaitHeld(venue, MAPPED);
            String sellId = id();
            plain.send(order(sellId, "AAPL", '2', "10", "1"));
            assertThat(plain.awaitReport(sellId, 'F', TIMEOUT)).as("the sell fills the buy").isNotNull();
            assertThat(mapped.reconnect("localhost", port, TIMEOUT)).as("the mapped logon again").isTrue();
            Report fill = mapped.awaitReport(buyId, 'F', TIMEOUT);
            assertThat(fill).as("the fill made while logged off").isNotNull();
            assertThat(Objects.requireNonNull(fill).possDup()).as("fetched by resend").isTrue();
            assertThat(fill.view().getString(TAG_TEXT)).as("in the stub dialect").isEqualTo(STUB_TEXT);

            // A FIXT.1.1 Logon from a participant bound to the FIX 4.4 default.
            String logout = rawLogon(port, "FIXT.1.1", FIXT_CLIENT);
            assertThat(logout).startsWith("8=FIXT.1.1|").contains("|35=5|")
                    .contains("|58=BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIXT.1.1|");
        } finally {
            mapped.close();
            plain.close();
            venue.close();
        }
    }

    private static Encoder order(final String clOrdId, final String symbol, final char side, final String quantity,
            final String price) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity(quantity).price(price).build();
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 12);
    }

    private static void awaitHeld(final ConfigurableApplicationContext venue, final String compId) {
        OfflineSessions offline = venue.getBean(OfflineSessions.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!offline.participants().contains(compId)) {
            assertThat(System.nanoTime()).as("%s's session is held offline", compId).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    /// Sends a Logon over a plain socket and returns what the venue answers until it closes the
    /// connection, `|` for SOH.
    private static String rawLogon(final int port, final String beginString, final String sender)
            throws IOException {
        String time = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS"));
        String body = "35=A|34=1|49=" + sender + "|52=" + time + "|56=" + ACCEPTOR_COMP_ID
                + "|98=0|108=30|141=Y|1137=9|";
        String head = "8=" + beginString + "|9=" + body.length() + "|";
        String message = (head + body).replace('|', '\u0001');
        int sum = 0;
        for (final byte b : message.getBytes(StandardCharsets.US_ASCII)) {
            sum += b;
        }
        String framed = message + String.format("10=%03d\u0001", sum % 256);
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout((int) TIMEOUT.toMillis());
            OutputStream out = socket.getOutputStream();
            out.write(framed.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream read = new ByteArrayOutputStream();
            byte[] chunk = new byte[1024];
            try {
                for (int n = in.read(chunk); n >= 0; n = in.read(chunk)) {
                    read.write(chunk, 0, n);
                }
            } catch (final SocketTimeoutException e) {
                // what came before the timeout is the answer
            }
            return read.toString(StandardCharsets.US_ASCII).replace('\u0001', '|');
        }
    }

    /// Compiles the stub's sources with only the plugin API jar on the class path, and packs them with
    /// their service file.
    private void compileStub(final Path jar) throws IOException, URISyntaxException {
        Path api = Path.of(PluginApiVersion.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (Files.isDirectory(api)) {
            // A reactor build gives the module's classes, not its jar: they are the artifact's contents.
            Path packed = dir.resolve("market-plugin-api.jar");
            pack(packed, api, api);
            api = packed;
        }
        Path sources = Path.of(Objects.requireNonNull(getClass().getClassLoader().getResource("dialect-plugin/src"),
                "dialect-plugin/src").toURI());
        JavaCompiler javac = Objects.requireNonNull(ToolProvider.getSystemJavaCompiler(), "the JDK's compiler");
        Path classes = Files.createDirectory(dir.resolve("classes"));
        List<String> args = new ArrayList<>(List.of("--release", "25", "-proc:none", "-classpath", api.toString(),
                "-d", classes.toString()));
        try (Stream<Path> files = Files.walk(sources)) {
            files.filter(f -> f.toString().endsWith(".java")).forEach(f -> args.add(f.toString()));
        }
        assertThat(javac.run(null, null, null, args.toArray(new String[0]))).as("javac's exit code").isZero();
        pack(jar, classes, classes, sources.resolve("META-INF"), sources);
    }

    /// Packs directories into a jar, each entry named relative to its root: `(dir, root)` pairs.
    private static void pack(final Path jar, final Path... dirsAndRoots) throws IOException {
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(file)) {
            for (int i = 0; i < dirsAndRoots.length; i += 2) {
                Path root = dirsAndRoots[i + 1];
                try (Stream<Path> files = Files.walk(dirsAndRoots[i])) {
                    for (final Path f : files.filter(Files::isRegularFile)
                            .filter(p -> !p.toString().endsWith(".java")).toList()) {
                        out.putNextEntry(new JarEntry(root.relativize(f).toString().replace('\\', '/')));
                        Files.copy(f, out);
                        out.closeEntry();
                    }
                }
            }
        }
    }

    private ConfigurableApplicationContext startVenue(final int port, final Path plugins) throws IOException {
        Path work = Files.createDirectory(dir.resolve("venue"));
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + work.resolve("commands"),
                "--market.persistence.event-log-path=" + work.resolve("events"),
                "--market.persistence.snapshot-path=" + work.resolve("snapshots"),
                "--market.persistence.enabled=true",
                "--market.plugins.directory=" + plugins,
                "--market.oe-fix.dialects." + MAPPED + "=" + STUB_FORMAT_ID));
        String[] clients = {MAPPED, PLAIN, FIXT_CLIENT};
        for (int i = 0; i < clients.length; i++) {
            // A firm each: no self-match prevention between them.
            String firm = "--market.firms[" + i + "].";
            args.addAll(List.of(firm + "name=Dialect firm " + i, firm + "id=" + (i + 1), firm + "smp-enabled=false",
                    firm + "sessions[0].target-comp-id=" + clients[i],
                    firm + "sessions[0].heartbeat-interval=30",
                    firm + "sessions[0].cancel-on-disconnect=false",
                    firm + "sessions[0].allowed-instruments=*"));
        }
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
