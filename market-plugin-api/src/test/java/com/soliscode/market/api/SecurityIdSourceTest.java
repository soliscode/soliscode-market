/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 041: a SecurityID is checked against its scheme, check digit included.
@Tag("unit")
class SecurityIdSourceTest {

    @Test
    @DisplayName("a CUSIP may hold the characters *, @ and #, each with its own value")
    void aCusipMayHoldTheSpecialCharacters() {
        assertThat(SecurityIdSource.CUSIP.invalidReason("9128*@#A7")).isNull();
        assertThat(SecurityIdSource.CUSIP.invalidReason("9128*@#A8"))
                .isEqualTo("has the wrong check digit (expected 7)");
    }

    @Test
    @DisplayName("a CUSIP with a lower-case letter or of the wrong length is refused")
    void aCusipWithALowerCaseLetterIsRefused() {
        assertThat(SecurityIdSource.CUSIP.invalidReason("91282cJL6")).isEqualTo("has a character a CUSIP cannot");
        assertThat(SecurityIdSource.CUSIP.invalidReason("91282CJL")).isEqualTo("is not 9 characters");
    }

    @Test
    @DisplayName("an ISIN is checked for length, country code, characters and check digit")
    void anIsinIsChecked() {
        assertThat(SecurityIdSource.ISIN.invalidReason("US0378331005")).isNull();
        assertThat(SecurityIdSource.ISIN.invalidReason("GB00B03MLX29")).as("letters in the body").isNull();
        assertThat(SecurityIdSource.ISIN.invalidReason("US037833100")).isEqualTo("is not 12 characters");
        assertThat(SecurityIdSource.ISIN.invalidReason("1S0378331005"))
                .isEqualTo("does not start with a country code");
        assertThat(SecurityIdSource.ISIN.invalidReason("U10378331005"))
                .isEqualTo("does not start with a country code");
        assertThat(SecurityIdSource.ISIN.invalidReason("US03783310-5")).isEqualTo("has a character an ISIN cannot");
        assertThat(SecurityIdSource.ISIN.invalidReason("US0378331006"))
                .isEqualTo("has the wrong check digit (expected 5)");
    }

    @Test
    @DisplayName("a scheme without a check digit takes any non-blank id, and no scheme takes a blank one")
    void aSchemeWithoutACheckDigitTakesAnyNonBlankId() {
        assertThat(SecurityIdSource.RIC.invalidReason("IBM.N")).isNull();
        assertThat(SecurityIdSource.SEDOL.invalidReason(" ")).isEqualTo("is blank");
    }
}
