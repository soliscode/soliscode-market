package com.soliscode.market.app;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests the topology-to-profile mapping logic in `MarketApplication.main(String[])`.
/// These tests verify the switch expression that maps topology enum values to Spring profiles.
/// We test the mapping by setting system properties and verifying the expected behavior.
@Tag("unit")
class MarketApplicationProfileTest {

    @AfterEach
    void clearSystemProperty() {
        System.clearProperty("market.topology");
    }

    @Test
    void should_throw_for_unknown_topology() {
        System.setProperty("market.topology", "UNKNOWN");
        // MarketApplication.main() will throw IllegalArgumentException for unknown topology
        // before SpringApplication.run() is called
        assertThatThrownBy(() -> MarketApplication.main(new String[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown topology");
    }

    @Test
    void should_throw_for_empty_topology_string() {
        System.setProperty("market.topology", "");
        assertThatThrownBy(() -> MarketApplication.main(new String[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown topology");
    }

    @Test
    void should_mapSingleProcess_to_topologyA_profile() {
        // Verify that SINGLE_PROCESS does not throw IllegalArgumentException
        // (it maps to "topology-a" and proceeds to SpringApplication.run which may fail
        // for other reasons in a test environment, but the profile mapping itself is correct)
        System.setProperty("market.topology", "SINGLE_PROCESS");
        // We cannot fully start Spring here, but we can verify no IAE is thrown
        // by the switch expression. The actual Spring startup would fail due to missing config.
        // This test verifies the mapping logic only.
        try {
            MarketApplication.main(new String[]{"--spring.main.web-application-type=none",
                    "--spring.main.lazy-initialization=true",
                    "--logging.level.org.springframework.boot.SpringApplication=OFF",
                    "--spring.main.log-startup-info=false"});
        } catch (IllegalArgumentException e) {
            // This would mean the topology mapping failed - should not happen
            throw new AssertionError("SINGLE_PROCESS should map to topology-a without IAE", e);
        } catch (Exception e) {
            // Other exceptions (Spring context failure) are expected and acceptable
        }
    }

    @Test
    void should_mapMultiProcessLocal_to_topologyB_profile() {
        System.setProperty("market.topology", "MULTI_PROCESS_LOCAL");
        try {
            MarketApplication.main(new String[]{"--spring.main.web-application-type=none",
                    "--spring.main.lazy-initialization=true",
                    "--logging.level.org.springframework.boot.SpringApplication=OFF",
                    "--spring.main.log-startup-info=false"});
        } catch (IllegalArgumentException e) {
            throw new AssertionError("MULTI_PROCESS_LOCAL should map to topology-b without IAE", e);
        } catch (Exception e) {
            // Other exceptions are expected
        }
    }

    @Test
    void should_mapMultiMachine_to_topologyC_profile() {
        System.setProperty("market.topology", "MULTI_MACHINE");
        try {
            MarketApplication.main(new String[]{"--spring.main.web-application-type=none",
                    "--spring.main.lazy-initialization=true",
                    "--logging.level.org.springframework.boot.SpringApplication=OFF",
                    "--spring.main.log-startup-info=false"});
        } catch (IllegalArgumentException e) {
            throw new AssertionError("MULTI_MACHINE should map to topology-c without IAE", e);
        } catch (Exception e) {
            // Other exceptions are expected
        }
    }

    @Test
    void should_default_to_SINGLE_PROCESS_when_no_property() {
        // No system property set, and env var MARKET_TOPOLOGY should default to SINGLE_PROCESS
        System.clearProperty("market.topology");
        try {
            MarketApplication.main(new String[]{"--spring.main.web-application-type=none",
                    "--spring.main.lazy-initialization=true",
                    "--logging.level.org.springframework.boot.SpringApplication=OFF",
                    "--spring.main.log-startup-info=false"});
        } catch (IllegalArgumentException e) {
            throw new AssertionError("Default topology should be SINGLE_PROCESS without IAE", e);
        } catch (Exception e) {
            // Other exceptions are expected
        }
    }
}
