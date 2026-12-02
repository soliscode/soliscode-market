/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.matching.MatchingShard;
import com.soliscode.market.transport.aeron.AeronTransport;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// A child process of the spike's multi-process runs: one cluster member, or today's matching
/// process on the T-0092 Aeron matching channel (the baseline). Every 50 ms it writes its status to
/// a properties file: role, command and event numbers, digests, bytes allocated by the matching
/// thread, and GC counts and times. It runs until it is killed.
///
/// Arguments: `member <memberId> <memberCount> <basePort> <dir> <fresh> <idle> <heartbeatTimeoutMs>
/// <outputChannel> <status>` or `baseline <commandsPort> <eventsPort> <dir> <idle> <status>`.
public final class SpikeProcessMain {

    /// The receive window the cluster's output channel has too, so that both paths are tuned alike.
    static final String WINDOW = "|so-rcvbuf=2m|rcv-wnd=2m";

    private static final int INSTRUMENTS = 4;
    private static final int CAPACITY = 1 << 15;

    private SpikeProcessMain() {
    }

    /// Runs the process.
    ///
    /// @param args see the class comment
    public static void main(final String[] args) {
        if ("member".equals(args[0])) {
            member(Arrays.copyOfRange(args, 1, args.length));
        } else {
            baseline(Arrays.copyOfRange(args, 1, args.length));
        }
    }

    private static void member(final String[] args) {
        int memberId = Integer.parseInt(args[0]);
        int count = Integer.parseInt(args[1]);
        int basePort = Integer.parseInt(args[2]);
        File dir = new File(args[3]);
        boolean fresh = Boolean.parseBoolean(args[4]);
        String idle = args[5];
        long heartbeatTimeoutMs = Long.parseLong(args[6]);
        String outputChannel = args[7];
        Path status = Path.of(args[8]);
        List<String> hosts = java.util.Collections.nCopies(count, "localhost");
        SpikeVenue venue = new SpikeVenue(INSTRUMENTS, CAPACITY);
        MatchingClusteredService service = new MatchingClusteredService(venue,
                outputChannel, SpikeCluster.OUTPUT_STREAM_ID, 1 << 16);
        // T-0533: the member records its output, with a second venue to fill a gap from.
        OutputRecorder recorder = MatchingClusterMember.launch(new MatchingClusterMember.Spec(memberId, hosts,
                basePort, dir, fresh, idle, heartbeatTimeoutMs), service,
                MatchingClusterMember.Recording.of(venue, 0L)).recorder();
        LagSampler lag = new LagSampler(recorder);
        Path fill = fillFile(status);
        report(status, service::serviceThreadId, properties -> {
            // T-0533: the recorder's lag (sampled every millisecond), and a fill when the test asks for one.
            properties.setProperty("recordingState", Integer.toString(recorder.state()));
            properties.setProperty("recordingFills", Long.toString(recorder.fills()));
            properties.setProperty("recordingBehind", Long.toString(recorder.behind()));
            properties.setProperty("recordingLagMaxBytes", Long.toString(lag.max));
            properties.setProperty("recordingLagSumBytes", Long.toString(lag.sum));
            properties.setProperty("recordingLagSamples", Long.toString(lag.samples));
            properties.setProperty("recordingStalledOffers",
                    Long.toString(service.recordingHandover().stalledOffers()));
            try {
                if (Files.deleteIfExists(fill)) {
                    recorder.fillNow();
                }
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            properties.setProperty("role", service.role().name());
            properties.setProperty("commandNumber", Long.toString(service.commandNumber()));
            properties.setProperty("eventNumber", Long.toString(service.eventNumber()));
            properties.setProperty("stateDigest", Long.toString(service.stateDigest()));
            properties.setProperty("canonicalDigest", Long.toString(service.canonicalDigest()));
            properties.setProperty("digestCommandNumber", Long.toString(service.digestCommandNumber()));
            properties.setProperty("logPosition", Long.toString(service.logPosition()));
            properties.setProperty("outputOfferFailures", Long.toString(service.outputOfferFailures()));
        });
    }

    @SuppressWarnings("unchecked")
    private static void baseline(final String[] args) {
        int commandsPort = Integer.parseInt(args[0]);
        int eventsPort = Integer.parseInt(args[1]);
        File dir = new File(args[2]);
        Path status = Path.of(args[4]);
        MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(new File(dir, "driver").getAbsolutePath())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
        Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        AeronTransport<MatchingCommand, MatchingEvent> transport = AeronTransport.matchingSide(aeron, new SbeCodec(),
                new AeronTransport.Endpoint("aeron:udp?endpoint=localhost:" + commandsPort + WINDOW, 10),
                new AeronTransport.Endpoint("aeron:udp?endpoint=localhost:" + eventsPort + WINDOW, 11), 1_000);
        MatchingVenue venue = new SpikeVenue(INSTRUMENTS, CAPACITY)
                .create((Transport<Object, Object>) (Transport<?, ?>) transport);
        MatchingInstruments instruments = venue.instruments();
        MatchingShard shard = new MatchingShard(0, instruments, transport, null);
        Thread thread = new Thread(shard, "matching-0");
        thread.start();
        report(status, thread::threadId, properties -> {
            properties.setProperty("role", "BASELINE");
            properties.setProperty("commandNumber", Long.toString(instruments.lastSequence()));
        });
    }

    /// T-0533: the file that asks a member for a fill of its output recording.
    ///
    /// @param status the member's status file
    /// @return the file
    static Path fillFile(final Path status) {
        return status.resolveSibling(status.getFileName() + ".fill");
    }

    /// T-0533: samples the recorder's lag every millisecond: the publication's position less the
    /// position that the archive has written.
    private static final class LagSampler {
        private volatile long max;
        private volatile long sum;
        private volatile long samples;

        LagSampler(final OutputRecorder recorder) {
            Thread thread = new Thread(() -> {
                long total = 0;
                long count = 0;
                long highest = 0;
                while (true) {
                    if (recorder.state() == OutputRecorder.WRITING) {
                        long lag = recorder.lagBytes();
                        highest = Math.max(highest, lag);
                        total += lag;
                        count++;
                        max = highest;
                        sum = total;
                        samples = count;
                    }
                    LockSupport.parkNanos(1_000_000L);
                }
            }, "recording-lag-sampler");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private interface Fields {
        void fill(Properties properties);
    }

    private static void report(final Path status, final LongSupplier matchingThreadId, final Fields fields) {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        Path temporary = status.resolveSibling(status.getFileName() + ".tmp");
        while (true) {
            Properties properties = new Properties();
            fields.fill(properties);
            long threadId = matchingThreadId.getAsLong();
            properties.setProperty("matchingAllocatedBytes",
                    Long.toString(threadId > 0 ? threads.getThreadAllocatedBytes(threadId) : -1L));
            long collections = 0;
            long collectionMillis = 0;
            for (final GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                collections += Math.max(0, gc.getCollectionCount());
                collectionMillis += Math.max(0, gc.getCollectionTime());
            }
            properties.setProperty("gcCount", Long.toString(collections));
            properties.setProperty("gcMillis", Long.toString(collectionMillis));
            properties.setProperty("pid", Long.toString(ProcessHandle.current().pid()));
            try (var out = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                properties.store(out, null);
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            try {
                Files.move(temporary, status, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
    }
}
