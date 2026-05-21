package com.soliscode.market.test;

import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/// JUnit 5 abstract base class for system tests that need the admin REST
/// endpoints reachable over HTTP with API key authentication.
///
/// Uses `webEnvironment=RANDOM_PORT` so the embedded web server
/// starts on an ephemeral port. Distinct CompIDs
/// (`AMARKET / ACLIENT1 / MDACLIENT1`) prevent QFJ session
/// collisions with the standard topology-A context.
///
/// `@DirtiesContext(AFTER_CLASS)` tears down the context so the
/// web server port and QFJ sessions are freed before the next test class.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-admin-rest"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class AdminRestTopologyASystemTest {

    /// The random HTTP port assigned to the embedded admin web server.
    @LocalServerPort
    protected int adminPort;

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

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
    }

    /// Finds a free ephemeral port.
    ///
    /// @return a free port number
    protected static int findFreePort() {
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (java.io.IOException e) {
            throw new RuntimeException("Failed to find free port", e);
        }
    }
}
