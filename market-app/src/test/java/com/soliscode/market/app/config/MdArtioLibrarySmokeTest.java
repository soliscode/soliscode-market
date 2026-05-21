package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0121 — smoke test for the Artio engine with MD-role authentication
/// + validation strategy.
///
/// Validates that an Artio engine bound to the MD port and configured with
/// the canonical `MessageValidationStrategy` + `AuthenticationStrategy`
/// pair accepts a FIX 4.4 Logon over raw TCP and responds with a Logon
/// ack. No `FixLibrary` is attached — the Logon round-trip happens at
/// the engine's session-protocol layer.
///
/// **Library acquisition path is NOT exercised here.** Artio's
/// engine⟷library handoff requires `ArchivingMediaDriver` (Aeron Archive
/// configured with controlChannel + replicationChannel + the
/// versionCheck/MarkFile setup the canonical artio-system-tests
/// `TestFixtures.archiveContext()` provides). That wiring lands in a
/// future T-0121 session along with the real MD session handler that
/// decodes `35=V`. For now, `MdArtioLibraryConfiguration`'s `FixLibrary`
/// bean exists structurally but cannot acquire inbound sessions without
/// the Archive — gated off by default in `application.yml`.
@Tag("integration")
final class MdArtioLibrarySmokeTest {

    private static final char SOH = '\u0001';
    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final String ACCEPTOR_ID = "MD-SMOKE-ACCEPTOR";
    private static final String INITIATOR_ID = "MD-SMOKE-INITIATOR";

    @Test
    void engineAtMdPortAcceptsLogonWithValidationStrategy() throws Exception {
        final int port = allocateEphemeralPort();
        final Path logDir = Files.createTempDirectory("artio-md-smoke-");

        MediaDriver driver = null;
        FixEngine engine = null;
        try {
            driver = MediaDriver.launch(new MediaDriver.Context()
                    .threadingMode(ThreadingMode.SHARED)
                    .dirDeleteOnStart(true)
                    .dirDeleteOnShutdown(true));

            // Canonical acceptor validation pattern from
            // artio-system-tests SystemTestUtil: targetCompId == this
            // node's compId; senderCompId in the allowed initiator list.
            MessageValidationStrategy validation =
                    MessageValidationStrategy.targetCompId(ACCEPTOR_ID)
                            .and(MessageValidationStrategy.senderCompId(
                                    List.of(INITIATOR_ID)));

            EngineConfiguration cfg = new EngineConfiguration()
                    .bindTo("127.0.0.1", port)
                    .libraryAeronChannel("aeron:ipc")
                    .logFileDir(logDir.toString())
                    .deleteLogFileDirOnStart(true)
                    // T-0120/T-0121: in-memory persistence (ADR 032 Q2).
                    // Aeron Archive deferred to T-0123 along with
                    // warm-standby work.
                    .logInboundMessages(false)
                    .logOutboundMessages(false)
                    .printStartupWarnings(false)
                    .lookupDefaultAcceptorfixDictionary(true);
            cfg.messageValidationStrategy(validation);
            cfg.authenticationStrategy(AuthenticationStrategy.of(validation));
            cfg.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());

            engine = FixEngine.launch(cfg);

            byte[] response = sendLogonAndReadResponse(port);
            String responseString = new String(response, StandardCharsets.US_ASCII);

            assertThat(responseString)
                    .as("Artio engine FIX response on Logon (MD acceptor with validation)")
                    .startsWith("8=FIX.4.4" + SOH)
                    .contains(SOH + "35=A" + SOH)
                    .contains(SOH + "49=" + ACCEPTOR_ID + SOH)
                    .contains(SOH + "56=" + INITIATOR_ID + SOH);
        } finally {
            if (engine != null) {
                engine.close();
            }
            if (driver != null) {
                driver.close();
            }
        }
    }

    private static int allocateEphemeralPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static byte[] sendLogonAndReadResponse(final int port) throws IOException {
        final String sendingTime = SENDING_TIME_FMT.format(Instant.now());
        final String body =
                "35=A" + SOH
                + "34=1" + SOH
                + "49=" + INITIATOR_ID + SOH
                + "56=" + ACCEPTOR_ID + SOH
                + "52=" + sendingTime + SOH
                + "98=0" + SOH
                + "108=30" + SOH
                + "141=Y" + SOH;
        final String beginAndLen = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH;
        final String unchecked = beginAndLen + body;
        final int checksum = computeChecksum(unchecked.getBytes(StandardCharsets.US_ASCII));
        final String frame = unchecked + "10=" + String.format("%03d", checksum) + SOH;

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port),
                    (int) Duration.ofSeconds(5).toMillis());
            socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());

            OutputStream out = socket.getOutputStream();
            out.write(frame.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            byte[] buf = new byte[2048];
            long deadline = System.currentTimeMillis() + Duration.ofSeconds(5).toMillis();
            int total = 0;
            while (total == 0 && System.currentTimeMillis() < deadline) {
                int avail = socket.getInputStream().available();
                if (avail > 0) {
                    total = socket.getInputStream().read(buf, 0, Math.min(buf.length, avail));
                    break;
                }
                LockSupport.parkNanos(50_000_000L);
            }
            if (total <= 0) {
                throw new IOException("No FIX response received within 5s");
            }
            final byte[] response = new byte[total];
            System.arraycopy(buf, 0, response, 0, total);
            return response;
        }
    }

    private static int computeChecksum(final byte[] frameBytes) {
        int sum = 0;
        for (byte b : frameBytes) {
            sum += b & 0xFF;
        }
        return sum & 0xFF;
    }
}
