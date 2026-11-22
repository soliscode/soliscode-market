/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.aeron.Aeron;
import io.aeron.AeronCounters;
import io.aeron.ExclusivePublication;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.driver.status.StreamCounter;
import uk.co.real_logic.artio.engine.EngineConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0295: an Artio engine does not start while its library streams still carry publications on
/// its media driver, and the driver's counters can be listed for a report.
@Tag("integration")
class DriverCountersTest {

    private static final int[] OE_STREAMS = {13, 14};

    @Test
    @DisplayName("publications on finds ipc publications on the streams only")
    void publicationsOnFindsIpcPublicationsOnTheStreamsOnly() {
        CountersManager counters = counters();
        publication(counters, "pub-pos (exclusive): 1871 -942633727 13 aeron:ipc", 13, "aeron:ipc");
        publication(counters, "pub-pos (exclusive): 2265 -942633694 14 aeron:ipc", 14, "aeron:ipc");
        publication(counters, "pub-pos (exclusive): 2297 -942633690 3 aeron:ipc", 3, "aeron:ipc");
        publication(counters, "pub-pos (exclusive): 9 -1 13 aeron:udp?endpoint=localhost:20121", 13,
                "aeron:udp?endpoint=localhost:20121");
        counters.allocate("sub-pos: 2256 -942633727 13 aeron:ipc?alias=inboundIndexer @140224",
                AeronCounters.DRIVER_SUBSCRIBER_POSITION_TYPE_ID);

        assertThat(DriverCounters.publicationsOn(counters, OE_STREAMS)).containsExactly(
                "pub-pos (exclusive): 1871 -942633727 13 aeron:ipc",
                "pub-pos (exclusive): 2265 -942633694 14 aeron:ipc");
    }

    @Test
    @DisplayName("describe lists publications images and recordings only")
    void describeListsPublicationsImagesAndRecordingsOnly() {
        CountersManager counters = counters();
        counters.allocate("pub-pos (sampled): 7 1234 14 aeron:ipc", AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID);
        counters.allocate("sub-pos: 9 1234 14 aeron:ipc @0", AeronCounters.DRIVER_SUBSCRIBER_POSITION_TYPE_ID);
        counters.allocate("rec-pos: 3 1234 14 aeron:ipc?session-id=1234",
                AeronCounters.ARCHIVE_RECORDING_POSITION_TYPE_ID);
        counters.allocate("bytes sent", 0);

        assertThat(DriverCounters.describe(counters)).contains("pub-pos (sampled): 7 1234", "sub-pos: 9 1234",
                "rec-pos: 3 1234").doesNotContain("bytes sent");
    }

    @Test
    @DisplayName("counters that cannot be read say why")
    void countersThatCannotBeReadSayWhy() {
        assertThat(DriverCounters.describe((String) null)).contains("no media-driver directory");
        assertThat(DriverCounters.describe("/nonexistent/aeron-dir")).startsWith("(counters unreadable:");
    }

    @Test
    @DisplayName("a driver that has not started does not hold the engine back")
    void aDriverThatHasNotStartedDoesNotHoldTheEngineBack(@TempDir final Path dir) {
        DriverCounters.awaitStreamsFree("oe-engine", dir.toString(), OE_STREAMS, Duration.ofSeconds(5),
                System::nanoTime);
        DriverCounters.awaitStreamsFree("oe-engine", "", OE_STREAMS, Duration.ofSeconds(5), System::nanoTime);
    }

    @Test
    @DisplayName("an engine waits for a predecessors publication to go and refuses to start while it stays")
    void anEngineWaitsForAPredecessorsPublicationToGoAndRefusesToStartWhileItStays() throws Exception {
        Path dir = Files.createTempDirectory("driver-counters-");
        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                     .aeronDirectoryName(dir.resolve("aeron-" + UUID.randomUUID()).toString())
                     .threadingMode(ThreadingMode.SHARED)
                     .publicationLingerTimeoutNs(Duration.ofMillis(200).toNanos())
                     .dirDeleteOnStart(true)
                     .dirDeleteOnShutdown(true));
             Aeron predecessor = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {
            String aeronDir = driver.aeronDirectoryName();
            DriverCounters.awaitStreamsFree("oe-engine", aeronDir, OE_STREAMS, Duration.ofSeconds(1), System::nanoTime);

            ExclusivePublication left = predecessor.addExclusivePublication("aeron:ipc", 13);
            assertThatThrownBy(() -> DriverCounters.awaitStreamsFree("oe-engine", aeronDir, OE_STREAMS,
                    Duration.ofMillis(300), System::nanoTime))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Artio engine 'oe-engine' cannot start")
                    .hasMessageContaining(" 13 aeron:ipc");

            ExclusivePublication elsewhere = predecessor.addExclusivePublication("aeron:ipc", 3);
            left.close();
            DriverCounters.awaitStreamsFree("oe-engine", aeronDir, OE_STREAMS, Duration.ofSeconds(10),
                    System::nanoTime);
            assertThat(elsewhere.isClosed()).as("a publication on another stream does not hold the engine back")
                    .isFalse();
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    @Test
    @DisplayName("an engine that logs nothing starts at once beside another on the same streams")
    void anEngineThatLogsNothingStartsAtOnceBesideAnotherOnTheSameStreams() throws Exception {
        Path dir = Files.createTempDirectory("driver-counters-");
        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                     .aeronDirectoryName(dir.resolve("aeron-" + UUID.randomUUID()).toString())
                     .threadingMode(ThreadingMode.SHARED)
                     .dirDeleteOnStart(true)
                     .dirDeleteOnShutdown(true));
             Aeron neighbour = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {
            neighbour.addExclusivePublication("aeron:ipc", 1);
            EngineConfiguration cfg = new EngineConfiguration()
                    .logInboundMessages(false)
                    .logOutboundMessages(false)
                    .inboundLibraryStream(1)
                    .outboundLibraryStream(2);
            cfg.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
            long start = System.nanoTime();

            DriverCounters.awaitStreamsFree("md-engine", cfg);

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    private static CountersManager counters() {
        return new CountersManager(new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)));
    }

    private static void publication(final CountersManager counters, final String label, final int streamId,
            final String channel) {
        counters.allocate(label, AeronCounters.DRIVER_PUBLISHER_POS_TYPE_ID, key -> {
            key.putInt(StreamCounter.STREAM_ID_OFFSET, streamId);
            key.putStringAscii(StreamCounter.CHANNEL_OFFSET, channel);
        });
    }
}
