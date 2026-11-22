/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0120 — smoke test for the Artio + Aeron infrastructure scaffolding.
///
/// Boots an embedded `MediaDriver` + `FixEngine` (mirroring
/// `ArtioInfrastructureConfiguration` but without the full Spring context)
/// bound to an ephemeral localhost port. Opens a raw TCP socket to the
/// bound port, sends a hand-crafted FIX 4.4 Logon, and asserts the engine
/// responds with a Logon acknowledgement.
///
/// **Goal**: validate that the Aeron Media Driver and the Artio FixEngine
/// boot cleanly in this environment, accept TCP connections on a bound
/// FIX acceptor port, and handle the FIX session-layer Logon protocol
/// end-to-end.
///
/// **Scope**: T-0120 infrastructure-only. No application FIX message
/// handling; no Library is attached. The test verifies the Logon
/// round-trip the engine performs natively, not any per-role business
/// logic — that lands in T-0121 (MD) and T-0123 (session).
///
/// **Not via Artio TestKit**: the TestKit initiator
/// (`uk.co.real_logic.artio.system_tests.*`) is heavier — it stands up a
/// full `FixLibrary` to drive the initiator side. For a smoke test of
/// "engine accepts a Logon," a raw TCP + hand-crafted Logon frame is
/// simpler, more focused, and exercises the actual wire path participants
/// will use.
@Tag("integration")
final class ArtioInfrastructureSmokeTest {

    private static final char SOH = '';
    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    @Test
    void engineBootsAndAcceptsLogonRoundTrip() throws Exception {
        final int port = allocateEphemeralPort();
        final Path logDir = Files.createTempDirectory("artio-smoke-");

        MediaDriver driver = null;
        FixEngine engine = null;
        try {
            // 1. Bring up the Aeron Media Driver — same shape as
            //    ArtioInfrastructureConfiguration.aeronMediaDriver.
            driver = MediaDriver.launch(new MediaDriver.Context()
                    .threadingMode(ThreadingMode.SHARED)
                    .dirDeleteOnStart(true)
                    .dirDeleteOnShutdown(true));

            // 2. Bring up the FixEngine bound to the ephemeral port.
            EngineConfiguration cfg = new EngineConfiguration()
                    .bindTo("127.0.0.1", port)
                    .libraryAeronChannel("aeron:ipc")
                    .logFileDir(logDir.toString())
                    .deleteLogFileDirOnStart(true)
                    // Disable Aeron Archive integration — T-0120 ships
                    // in-memory persistence per ADR 032 Q2.
                    .logInboundMessages(false)
                    .logOutboundMessages(false)
                    .printStartupWarnings(false);
            cfg.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
            engine = FixEngine.launch(cfg);

            // 3. Open a TCP socket and send a FIX 4.4 Logon.
            byte[] response = sendLogonAndReadResponse(port);
            String responseString = new String(response, StandardCharsets.US_ASCII);

            // 4. Assert the engine responded with a Logon (35=A) at FIX 4.4.
            assertThat(responseString)
                    .as("Artio engine FIX response on Logon")
                    .startsWith("8=FIX.4.4" + SOH)
                    .contains(SOH + "35=A" + SOH);
        } finally {
            if (engine != null) {
                engine.close();
            }
            if (driver != null) {
                driver.close();
            }
            // logDir cleanup is best-effort — the temp directory may still
            // hold Artio replay-index files. The OS temp cleaner will
            // reclaim them eventually.
        }
    }

    private static int allocateEphemeralPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static byte[] sendLogonAndReadResponse(final int port) throws IOException {
        // Hand-crafted FIX 4.4 Logon: SenderCompID=SMOKE-INITIATOR,
        // TargetCompID=SMOKE-ACCEPTOR, MsgSeqNum=1, EncryptMethod=0 (None),
        // HeartBtInt=30, ResetSeqNumFlag=Y. The engine validates the frame
        // and responds with its own Logon (35=A) on success.
        final String sendingTime = SENDING_TIME_FMT.format(Instant.now());
        final String body =
                "35=A" + SOH
                + "34=1" + SOH
                + "49=SMOKE-INITIATOR-" + UUID.randomUUID().toString().substring(0, 8) + SOH
                + "56=SMOKE-ACCEPTOR" + SOH
                + "52=" + sendingTime + SOH
                + "98=0" + SOH
                + "108=30" + SOH
                + "141=Y" + SOH;
        final String beginAndLen = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH;
        final String unchecked = beginAndLen + body;
        final int checksum = computeChecksum(unchecked.getBytes(StandardCharsets.US_ASCII));
        final String frame = unchecked + "10=" + String.format("%03d", checksum) + SOH;

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), (int) Duration.ofSeconds(5).toMillis());
            socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());

            OutputStream out = socket.getOutputStream();
            out.write(frame.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            // Read response. Artio replies with its own Logon (typically
            // 100-200 bytes). Wait briefly to make sure the full frame
            // is buffered, then read what's available.
            final byte[] buf = new byte[2048];
            long deadline = System.currentTimeMillis() + Duration.ofSeconds(5).toMillis();
            int total = 0;
            while (total == 0 && System.currentTimeMillis() < deadline) {
                int available = socket.getInputStream().available();
                if (available > 0) {
                    total = socket.getInputStream().read(buf, 0, Math.min(buf.length, available));
                    break;
                }
                // 50 ms park between availability checks — short enough
                // that 5-second deadline still allows ~100 polls.
                LockSupport.parkNanos(50_000_000L);
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("Interrupted while waiting for FIX response");
                }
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
        for (final byte b : frameBytes) {
            sum += b & 0xFF;
        }
        return sum & 0xFF;
    }
}
