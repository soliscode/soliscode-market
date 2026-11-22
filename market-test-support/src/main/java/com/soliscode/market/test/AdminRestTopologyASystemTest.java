/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.test.fix.ArtioFixTestClient;

import io.aeron.driver.MediaDriver;

/// JUnit 5 abstract base class for system tests that need the admin REST
/// endpoints reachable over HTTP with API key authentication.
///
/// Uses `webEnvironment=RANDOM_PORT` so the embedded web server
/// starts on an ephemeral port. Distinct CompIDs
/// (`AMARKET / ARTIOACLIENT1 / ARTIOMDACLIENT1`) prevent session
/// collisions with the standard topology-A context.
///
/// `@DirtiesContext(AFTER_CLASS)` tears down the context so the
/// web server port and FIX sessions are freed before the next test class.
///
/// T-0131 — Artio infrastructure added: `autowiredMediaDriver` for child
/// tests that need to construct ArtioFixTestClient/ArtioMarketDataTestClient
/// against the venue's embedded Artio MediaDriver, plus
/// `additionalArtioOrderEntryClient(senderCompId)` mirroring the helper on
/// the other Topology-A bases. The `topology-a-admin-rest` profile YAML
/// includes ARTIOACLIENT1 / ARTIOMDACLIENT1 sibling sessions.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-admin-rest"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class AdminRestTopologyASystemTest {

    /// Topology A's session-layer Artio engine binds OE on streams 13/14
    /// (mirrors IncrementalTopologyASystemTest's pinning).
    protected static final int OE_INBOUND_STREAM_ID  = 13;
    /// Topology A's session-layer Artio engine outbound OE Aeron stream id.
    protected static final int OE_OUTBOUND_STREAM_ID = 14;

    /// The random HTTP port assigned to the embedded admin web server.
    @LocalServerPort
    protected int adminPort;

    /// Venue's embedded Aeron `MediaDriver` — needed by child tests to
    /// construct Artio FIX clients against the same Aeron directory.
    /// Protected so child tests can construct their own per-class clients
    /// (e.g. via `@BeforeAll`) without going through the per-test tracker
    /// that [#additionalArtioOrderEntryClient] uses.
    protected @Nullable MediaDriver autowiredMediaDriver;

    /// Tracker for `additionalArtioOrderEntryClient`-spawned clients; stopped
    /// on `@AfterEach` so a dynamic-session test class doesn't leak Artio
    /// libraries across test methods.
    private final CopyOnWriteArrayList<ArtioFixTestClient> additionalArtioClients =
            new CopyOnWriteArrayList<>();

    /// Creates an AdminRestTopologyASystemTest.
    protected AdminRestTopologyASystemTest() {}

    private static final class SharedPorts {
        private static volatile int oePortValue = -1;
        private static volatile int mdPortValue = -1;

        static synchronized int oePort() {
            if (oePortValue < 0) {
                oePortValue = SharedPortAllocator.allocate();
            }
            return oePortValue;
        }

        static synchronized int mdPort() {
            if (mdPortValue < 0) {
                mdPortValue = SharedPortAllocator.allocate();
            }
            return mdPortValue;
        }
    }

    /// Receives the venue's `MediaDriver` (method injection: the test instance is autowired by Spring's
    /// test context, and a field is never injected).
    ///
    /// @param bean the venue's bean
    @Autowired
    void injectAutowiredMediaDriver(final MediaDriver bean) {
        this.autowiredMediaDriver = bean;
    }

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
    }

    /// T-0131 — Artio sibling helper. Returns a fresh `ArtioFixTestClient`
    /// connected to the venue's OE port via the autowired Aeron MediaDriver.
    /// The client is tracked in `additionalArtioClients` and stopped on
    /// `@AfterEach`.
    ///
    /// @param senderCompId the SenderCompID (must match a configured session
    ///                     or be added at runtime via MembershipService)
    /// @return a started [ArtioFixTestClient]
    protected ArtioFixTestClient additionalArtioOrderEntryClient(final String senderCompId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; the topology-a-admin-rest profile "
                        + "enables Artio so the bean is wired by ArtioInfrastructureConfiguration.");
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.oePort(), senderCompId, "AMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        additionalArtioClients.add(client);
        return client;
    }

    /// Stops Artio clients spawned by [#additionalArtioOrderEntryClient].
    @AfterEach
    void stopAdditionalArtioClients() {
        for (final ArtioFixTestClient client : additionalArtioClients) {
            try {
                client.stop();
            } catch (final RuntimeException e) {
                // Best-effort teardown; the next test re-creates as needed.
            }
        }
        additionalArtioClients.clear();
    }

    /// Finds a free ephemeral port.
    ///
    /// @return a free port number
    protected static int findFreePort() {
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (final java.io.IOException e) {
            throw new UncheckedIOException("Failed to find free port", e);
        }
    }
}
