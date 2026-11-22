/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0262 — with `market.work-dir` set, every Artio and Aeron working file of the venue (the
/// media driver's directory, each engine's log directory and monitoring file, each library's
/// monitoring file) is under that directory while it runs, and the directory is gone when it
/// stops. Nothing of Artio's or Aeron's is left in the temporary folder, the test client's
/// library included.
@Tag("system")
class VenueWorkDirSystemTest {

    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "ARTIORCCLIENT1";

    @Test
    @DisplayName("a venue started and stopped leaves nothing in its work dir or in the temporary folder")
    void aVenueStartedAndStoppedLeavesNothingInItsWorkDirOrInTheTemporaryFolder() throws Exception {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        Set<String> before = artioAndAeronIn(tmp);
        Path data = Files.createTempDirectory("work-dir-data-");
        Path workDir = data.resolve("venue-work");
        int oePort = SharedPortAllocator.allocate();

        ConfigurableApplicationContext venue = startVenue(oePort, data, workDir);
        try {
            assertThat(names(workDir)).as("the venue's working files, under its work dir")
                    .anyMatch(n -> n.startsWith("aeron-market-"))
                    .anyMatch(n -> n.startsWith("artio-engine-"))
                    .anyMatch(n -> n.startsWith("artio-session-oe-"))
                    .anyMatch(n -> n.startsWith("artio-library-oe-"))
                    .anyMatch(n -> n.startsWith("artio-library-md-"));
            ArtioFixTestClient client = new ArtioFixTestClient("localhost", oePort, CLIENT_COMP_ID, ACCEPTOR_COMP_ID,
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    venue.getBean(MediaDriver.class).aeronDirectoryName());
            client.libraryStreamIds(13, 14);
            client.start();
            ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, CLIENT_COMP_ID, Duration.ofSeconds(10));
            client.stop();
        } finally {
            venue.close();
        }

        assertThat(workDir).as("the work dir, which the venue created, is removed").doesNotExist();
        assertThat(artioAndAeronIn(tmp)).as("nothing of Artio's or Aeron's left in the temporary folder")
                .isEqualTo(before);
        deleteTree(data);
    }

    private static Set<String> artioAndAeronIn(final Path dir) throws IOException {
        return names(dir).stream()
                .filter(n -> n.startsWith("artio-") || n.startsWith("aeron-") || n.startsWith("fix-library-")
                        || n.startsWith("fix-engine"))
                .collect(Collectors.toSet());
    }

    private static List<String> names(final Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> list = Files.list(dir)) {
            return list.map(p -> p.getFileName().toString()).toList();
        }
    }

    private static void deleteTree(final Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static ConfigurableApplicationContext startVenue(final int oePort, final Path data, final Path workDir) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + data.resolve("commands"),
                "--market.persistence.event-log-path=" + data.resolve("events"),
                "--market.persistence.snapshot-path=" + data.resolve("snapshots"),
                "--market.eod.output-dir=" + data.resolve("eod"),
                "--market.persistence.enabled=true",
                "--market.work-dir=" + workDir));
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
