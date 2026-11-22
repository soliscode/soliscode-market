/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `CertificateCompIdValidator` — mTLS CN-to-SenderCompID validation.
@Tag("unit")
class CertificateCompIdValidatorTest {

    @Test
    @DisplayName("validate returns true when mtls disabled")
    void validateReturnsTrueWhenMtlsDisabled() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(false);
        assertThat(v.validate("CLIENT1", null)).isTrue();
    }

    @Test
    @DisplayName("validate returns false when mtls enabled and cn null")
    void validateReturnsFalseWhenMtlsEnabledAndCnNull() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(true);
        assertThat(v.validate("CLIENT1", null)).isFalse();
    }

    @Test
    @DisplayName("validate returns false when mtls enabled and cn empty")
    void validateReturnsFalseWhenMtlsEnabledAndCnEmpty() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(true);
        assertThat(v.validate("CLIENT1", "")).isFalse();
    }

    @Test
    @DisplayName("validate returns false when mtls enabled and cn mismatch")
    void validateReturnsFalseWhenMtlsEnabledAndCnMismatch() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(true);
        assertThat(v.validate("CLIENT1", "CLIENT2")).isFalse();
    }

    @Test
    @DisplayName("validate returns true when mtls enabled and cn matches sender comp id")
    void validateReturnsTrueWhenMtlsEnabledAndCnMatchesSenderCompId() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(true);
        assertThat(v.validate("CLIENT1", "CLIENT1")).isTrue();
    }
}
