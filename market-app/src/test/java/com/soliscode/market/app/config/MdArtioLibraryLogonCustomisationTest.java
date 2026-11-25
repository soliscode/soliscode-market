/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.session.SessionCustomisationStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0455: the market-data library's FIXT.1.1 Logon customisation
/// ([MdArtioLibraryConfiguration#applyLogonCustomisation]), the engine's own, so the Logons a library
/// session writes itself (the reply to a `ResetSeqNumFlag=Y` Logon) carry `DefaultApplVerID`.
@Tag("unit")
class MdArtioLibraryLogonCustomisationTest {

    @Test
    @DisplayName("the library is given the FIXT.1.1 Logon customisation where the plugins give it")
    void theLibraryIsGivenTheCustomisationWhereGiven() {
        LibraryConfiguration plain = new LibraryConfiguration();
        SessionCustomisationStrategy artioDefault = plain.sessionCustomisationStrategy();
        MdArtioLibraryConfiguration.applyLogonCustomisation(plain, null);
        assertThat(plain.sessionCustomisationStrategy()).isSameAs(artioDefault);

        LibraryConfiguration cfg = new LibraryConfiguration();
        MdFixtLogonCustomisationStrategy customisation = new MdFixtLogonCustomisationStrategy("9");
        MdArtioLibraryConfiguration.applyLogonCustomisation(cfg, customisation);
        assertThat(cfg.sessionCustomisationStrategy()).isSameAs(customisation);
    }
}
