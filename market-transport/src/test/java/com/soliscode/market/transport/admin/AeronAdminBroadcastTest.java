package com.soliscode.market.transport.admin;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 — the admin broadcast channel over Aeron: a reader applies every record of the writer's
/// history once and in order, whether it started before or after the writer published.
@Tag("unit")
class AeronAdminBroadcastTest {

    private static final int BROADCAST_STREAM = 4001;
    private static final int REQUEST_STREAM = 4002;

    private @Nullable MediaDriver driver;
    private @Nullable Aeron aeron;
    private final List<String> readerEndpoints = new ArrayList<>();
    private String requests = "";

    @BeforeEach
    void startDriver(final @TempDir Path dir) throws IOException {
        readerEndpoints.add("aeron:udp?endpoint=localhost:" + freePort());
        readerEndpoints.add("aeron:udp?endpoint=localhost:" + freePort());
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .aeronDirectoryName(dir.resolve("aeron").toString())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        requests = "aeron:udp?endpoint=localhost:" + freePort();
    }

    @AfterEach
    void stopDriver() {
        if (aeron != null) {
            aeron.close();
        }
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("a reader that starts after the writer published gets the whole history in order")
    void aReaderThatStartsAfterTheWriterPublishedGetsTheWholeHistoryInOrder() {
        try (AdminBroadcastChannel writer = writer()) {
            writer.publish(record("k1", 1L), 0, record("k1", 1L).length);
            writer.publish(record("k2", 2L), 0, record("k2", 2L).length);

            try (AdminBroadcastChannel reader = reader(0)) {
                List<String> applied = drainUntil(reader, 2);

                assertThat(applied).containsExactly("k1=1", "k2=2");

                // And what is published after it joined.
                writer.publish(record("k3", 3L), 0, record("k3", 3L).length);
                assertThat(drainUntil(reader, 1)).containsExactly("k3=3");
            }
        }
    }

    @Test
    @DisplayName("two readers each apply every record once")
    void twoReadersEachApplyEveryRecordOnce() {
        try (AdminBroadcastChannel writer = writer();
             AdminBroadcastChannel first = reader(0);
             AdminBroadcastChannel second = reader(1)) {
            List<String> firstApplied = new ArrayList<>();
            List<String> secondApplied = new ArrayList<>();
            // Both readers reach the writer and have asked for (an empty) history.
            pollFor(first, firstApplied, 200);
            pollFor(second, secondApplied, 200);

            for (int i = 1; i <= 50; i++) {
                byte[] r = record("k" + i, i);
                writer.publish(r, 0, r.length);
            }
            long deadline = System.nanoTime() + 10_000_000_000L;
            while ((firstApplied.size() < 50 || secondApplied.size() < 50) && System.nanoTime() < deadline) {
                first.poll(d -> firstApplied.add(text(d)));
                second.poll(d -> secondApplied.add(text(d)));
            }
            // A little longer: a replay must not apply anything twice.
            pollFor(first, firstApplied, 200);
            pollFor(second, secondApplied, 200);

            List<String> expected = new ArrayList<>();
            for (int i = 1; i <= 50; i++) {
                expected.add("k" + i + "=" + i);
            }
            assertThat(firstApplied).isEqualTo(expected);
            assertThat(secondApplied).isEqualTo(expected);
        }
    }

    /// T-0266: a reader the writer was not started with (a process added by a scale-up) registers
    /// its endpoint, and gets the history and what follows.
    @Test
    @DisplayName("a reader the writer does not know registers and gets the history")
    void aReaderTheWriterDoesNotKnowRegistersAndGetsTheHistory() {
        try (AdminBroadcastChannel writer = AdminBroadcastChannel.aeronWriter(aeron(), "aeron:udp?control-mode=manual",
                BROADCAST_STREAM, List.of(readerEndpoints.get(0)), requests, REQUEST_STREAM, 2_000)) {
            writer.publish(record("k1", 1L), 0, record("k1", 1L).length);
            try (AdminBroadcastChannel reader = reader(1)) {
                assertThat(drainUntil(reader, 1)).containsExactly("k1=1");
                writer.publish(record("k2", 2L), 0, record("k2", 2L).length);
                assertThat(drainUntil(reader, 1)).containsExactly("k2=2");
            }
        }
    }

    @Test
    @DisplayName("a reader does not publish and a writer reads nothing")
    void aReaderDoesNotPublishAndAWriterReadsNothing() {
        try (AdminBroadcastChannel writer = writer(); AdminBroadcastChannel reader = reader(0)) {
            assertThat(writer.poll(d -> { })).isFalse();
            byte[] r = record("k", 1L);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> reader.publish(r, 0, r.length))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    /// The writer sends to every reader's own endpoint (a manual multi-destination channel); the
    /// readers' endpoints are decided before the writer is opened, as the orchestrator does.
    private AdminBroadcastChannel writer() {
        return AdminBroadcastChannel.aeronWriter(aeron(), "aeron:udp?control-mode=manual", BROADCAST_STREAM,
                readerEndpoints, requests, REQUEST_STREAM, 2_000);
    }

    private AdminBroadcastChannel reader(final int i) {
        return AdminBroadcastChannel.aeronReader(aeron(), readerEndpoints.get(i), BROADCAST_STREAM, requests,
                REQUEST_STREAM);
    }

    private static List<String> drainUntil(final AdminBroadcastChannel reader, final int count) {
        List<String> applied = new ArrayList<>();
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (applied.size() < count) {
            assertThat(System.nanoTime()).as("%d records arrive; got %s", count, applied).isLessThan(deadline);
            reader.poll(d -> applied.add(text(d)));
        }
        return applied;
    }

    private static void pollFor(final AdminBroadcastChannel reader, final List<String> applied, final long millis) {
        long until = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < until) {
            reader.poll(d -> applied.add(text(d)));
        }
    }

    private static String text(final AdminBroadcastFrame.Decoded decoded) {
        AdminBroadcastFrame.Entry entry = decoded.entries().get(0);
        return entry.keyName() + "=" + entry.asLong();
    }

    private Aeron aeron() {
        Aeron client = aeron;
        assertThat(client).isNotNull();
        return client;
    }

    private static byte[] record(final String keyName, final long value) {
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(scratch, (byte) 0x41, 1L, 0L, "test", List.of("VENUE_OPERATOR"),
                "unit test", List.of(new AdminBroadcastFrame.Entry(keyName, AdminBroadcastFrame.TypeTag.LONG,
                        AdminBroadcastFrame.encodeLong(value))));
        byte[] out = new byte[len];
        System.arraycopy(scratch, 0, out, 0, len);
        return out;
    }

    private static int freePort() throws IOException {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
