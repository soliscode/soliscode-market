/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.fixp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.test.SharedPortAllocator;

/// Feature 042 PERF-2 (design §11, T-0450) on Topology B: the socket transport between session and
/// matching, the command and event logs persisted, and both protocols' sessions kept under
/// `market.persistence.session-path` (FIX's engine logs, FIXP's mapped message stores). Session and
/// matching share this JVM, as in the module's other Topology B benchmarks.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-b", "fixp-perf"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FixpVsFixLatencyTopologyBIT extends FixpVsFixHarness {

    private static final String ROOT = System.getProperty("java.io.tmpdir") + File.separator
            + "market-perf-fixp-vs-fix-" + ProcessHandle.current().pid() + "-" + System.nanoTime() + File.separator;

    static {
        // the logs and the mapped stores outlive the venue; this fork is the class's alone
        Runtime.getRuntime().addShutdownHook(new Thread(() -> deleteQuietly(Path.of(ROOT)), "fixp-perf-cleanup"));
    }

    FixpVsFixLatencyTopologyBIT() {
        super("B");
    }

    private static void deleteQuietly(final Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (final IOException e) {
            // best effort: a temporary directory left behind
        }
    }

    private static final class SharedPorts {
        private static volatile int transportPortValue = -1;

        static synchronized int transportPort() {
            if (transportPortValue < 0) {
                transportPortValue = SharedPortAllocator.allocate();
            }
            return transportPortValue;
        }
    }

    @DynamicPropertySource
    static void configureTopologyB(final DynamicPropertyRegistry registry) {
        registry.add("market.transport.bind-port", SharedPorts::transportPort);
        registry.add("market.persistence.command-log-path", () -> ROOT + "commands");
        registry.add("market.persistence.event-log-path", () -> ROOT + "events");
        registry.add("market.persistence.snapshot-path", () -> ROOT + "snapshots");
        registry.add("market.persistence.session-path", () -> ROOT + "sessions");
        registry.add("market.admin.broadcast.log-path", () -> ROOT + "admin-broadcast");
    }
}
