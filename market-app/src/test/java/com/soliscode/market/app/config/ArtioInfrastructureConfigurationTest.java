/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.engine.EngineConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The market-data FIX engine's set-up ([ArtioInfrastructureConfiguration#artioFixEngine]): its
/// FIXT.1.1 Logon handling where the plugins give it (T-0034), its acceptor bound at start, or
/// left for a slot (T-0266), and its media driver.
@Tag("unit")
class ArtioInfrastructureConfigurationTest {

    @Test
    @DisplayName("the FIXT.1.1 Logon strategies are registered only where the plugins give them")
    void theLogonStrategiesAreRegisteredWhereGiven() {
        EngineConfiguration plain = new EngineConfiguration();
        Object defaultAuth = plain.authenticationStrategy();
        ArtioInfrastructureConfiguration.applyLogonStrategies(plain, null, null);
        assertThat(plain.authenticationStrategy()).isSameAs(defaultAuth);

        EngineConfiguration cfg = new EngineConfiguration();
        MdLogonAuthenticationStrategy auth = mock(MdLogonAuthenticationStrategy.class);
        MdFixtLogonCustomisationStrategy customisation = mock(MdFixtLogonCustomisationStrategy.class);
        ArtioInfrastructureConfiguration.applyLogonStrategies(cfg, auth, customisation);
        assertThat(cfg.authenticationStrategy()).isSameAs(auth);
        assertThat(cfg.sessionCustomisationStrategy()).isSameAs(customisation);
    }

    @Test
    @DisplayName("with market data enabled the acceptor is bound at start to the market-data port")
    void theAcceptorIsBoundAtStart() {
        EngineConfiguration cfg = new EngineConfiguration();
        ArtioInfrastructureConfiguration.applyAcceptor(cfg, artio(true, ""), 9877, "", new BoundPorts());
        assertThat(cfg.bindAddress().getPort()).isEqualTo(9877);
        assertThat(cfg.bindAtStartup()).isTrue();
    }

    @Test
    @DisplayName("a market-data process of a scaled-out layer leaves its acceptor unbound until it holds a slot")
    void aSlotProcessLeavesItsAcceptorUnbound() {
        EngineConfiguration cfg = new EngineConfiguration();
        ArtioInfrastructureConfiguration.applyAcceptor(cfg, artio(true, ""), 9877, "md-1", new BoundPorts());
        assertThat(cfg.bindAddress().getPort()).isEqualTo(9877);
        assertThat(cfg.bindAtStartup()).isFalse();

        assertThatThrownBy(() -> ArtioInfrastructureConfiguration.applyAcceptor(new EngineConfiguration(),
                artio(true, ""), 0, "md-1", new BoundPorts()))
                .as("a port the venue chooses could not be reported")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("market.market-data.port=0 is not supported here");
    }

    @Test
    @DisplayName("with market data disabled no acceptor is set")
    void withMarketDataDisabledNoAcceptor() {
        EngineConfiguration cfg = new EngineConfiguration();
        ArtioInfrastructureConfiguration.applyAcceptor(cfg, artio(false, ""), 0, "md-1", new BoundPorts());
        assertThat(cfg.hasBindAddress()).isFalse();
    }

    @Test
    @DisplayName("the engine runs on the embedded driver, else on the configured directory")
    void theEngineRunsOnTheEmbeddedDriverElseTheConfiguredOne() {
        MediaDriver driver = mock(MediaDriver.class);
        when(driver.aeronDirectoryName()).thenReturn("/dev/shm/embedded");
        EngineConfiguration embedded = new EngineConfiguration();
        ArtioInfrastructureConfiguration.applyAeronDirectory(embedded, driver, artio(true, "/dev/shm/configured"));
        assertThat(embedded.aeronContext().aeronDirectoryName()).isEqualTo("/dev/shm/embedded");

        EngineConfiguration configured = new EngineConfiguration();
        ArtioInfrastructureConfiguration.applyAeronDirectory(configured, null, artio(true, "/dev/shm/configured"));
        assertThat(configured.aeronContext().aeronDirectoryName()).isEqualTo("/dev/shm/configured");

        EngineConfiguration neither = new EngineConfiguration();
        String aeronDefault = neither.aeronContext().aeronDirectoryName();
        ArtioInfrastructureConfiguration.applyAeronDirectory(neither, null, artio(true, ""));
        assertThat(neither.aeronContext().aeronDirectoryName()).isEqualTo(aeronDefault);
    }

    private static ArtioProperties artio(final boolean marketData, final String aeronDirectory) {
        return new ArtioProperties(true, false, aeronDirectory, "SHARED", ArtioProperties.Engine.defaults(),
                new ArtioProperties.MarketData(marketData, 9877, 0, 1, 2), null, 0L);
    }
}
