/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.engine.EngineConfiguration;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0155 / T-0092 — a session engine knows its acceptor's address but does not bind it at launch:
/// [SessionArtioLibraryConfiguration.EngineBinder] binds it once the library is connected, or, in a
/// cold spare, once the orchestrator names the host active. Artio's `bindTo` turns
/// `bindAtStartup` back on, so the order of the two matters.
class SessionEngineBindingTest {

    @Test
    @DisplayName("the acceptor is known but not bound at launch")
    void theAcceptorIsKnownButNotBoundAtLaunch() {
        EngineConfiguration cfg = new EngineConfiguration();

        SessionArtioLibraryConfiguration.bindLater(cfg, "127.0.0.1", 50_000);

        assertThat(cfg.bindAtStartup()).isFalse();
        assertThat(cfg.hasBindAddress()).isTrue();
    }
}
