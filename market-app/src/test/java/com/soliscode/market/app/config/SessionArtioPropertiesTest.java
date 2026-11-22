/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies [ArtioProperties.Session] binding defaults and clamping.
/// The session-layer Artio infrastructure ([SessionArtioLibraryConfiguration])
/// activates only when `market.artio.session.enabled=true`; defaults
/// must keep it off and the per-role ports must be non-zero so the
/// `bindTo` call doesn't fail on `EngineConfiguration`.
@Tag("unit")
class SessionArtioPropertiesTest {

    @Test
    @DisplayName("defaults off with sensible ports")
    void defaultsOffWithSensiblePorts() {
        ArtioProperties.Session s = ArtioProperties.Session.defaults();
        assertThat(s.enabled()).isFalse();
        assertThat(s.orderEntryPort()).isEqualTo(9876);
        assertThat(s.adminPort()).isEqualTo(9878);
        assertThat(s.dropCopyPort()).isEqualTo(9879);
        assertThat(s.libraryPollIdleMs()).isZero();
    }

    @Test
    @DisplayName("canonical constructor clamps negative ports")
    void canonicalConstructorClampsNegativePorts() {
        ArtioProperties.Session s = new ArtioProperties.Session(
                /* enabled */ true,
                /* orderEntryPort */ -1,
                /* adminPort */ 0,
                /* dropCopyPort */ -100,
                /* libraryPollIdleMs */ -5);
        assertThat(s.orderEntryPort()).isEqualTo(9876);
        assertThat(s.adminPort()).isEqualTo(9878);
        assertThat(s.dropCopyPort()).isEqualTo(9879);
        assertThat(s.libraryPollIdleMs()).isZero();
    }

    @Test
    @DisplayName("canonical constructor preserves valid values")
    void canonicalConstructorPreservesValidValues() {
        ArtioProperties.Session s = new ArtioProperties.Session(
                true, 11111, 11112, 11113, 7);
        assertThat(s.enabled()).isTrue();
        assertThat(s.orderEntryPort()).isEqualTo(11111);
        assertThat(s.adminPort()).isEqualTo(11112);
        assertThat(s.dropCopyPort()).isEqualTo(11113);
        assertThat(s.libraryPollIdleMs()).isEqualTo(7);
    }

    @Test
    @DisplayName("artio properties defaults have session tree")
    void artioPropertiesDefaultsHaveSessionTree() {
        ArtioProperties p = new ArtioProperties();
        assertThat(p.session()).isNotNull();
        assertThat(p.session().enabled()).isFalse();
    }

    @Test
    @DisplayName("artio properties canonical constructor handles null session")
    void artioPropertiesCanonicalConstructorHandlesNullSession() {
        ArtioProperties p = new ArtioProperties(
                /* enabled */ false, /* externalDriver */ false,
                /* aeronDirectory */ "", /* mediaDriverThreadingMode */ "",
                /* engine */ null, /* marketData */ null, /* session */ null,
                /* clientLivenessTimeoutSeconds */ 0L);
        assertThat(p.session()).isEqualTo(ArtioProperties.Session.defaults());
    }
}
