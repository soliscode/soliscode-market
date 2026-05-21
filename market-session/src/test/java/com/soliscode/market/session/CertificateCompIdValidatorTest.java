package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `CertificateCompIdValidator` — mTLS CN-to-SenderCompID validation.
@Tag("unit")
class CertificateCompIdValidatorTest {

    @Test
    void validate_returnsTrue_whenMtlsDisabled() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(false);
        assertThat(v.validate("CLIENT1", null)).isTrue();
    }

    @Test
    void validate_returnsFalse_whenMtlsEnabled_andCnNull() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(true);
        assertThat(v.validate("CLIENT1", null)).isFalse();
    }

    @Test
    void validate_returnsFalse_whenMtlsEnabled_andCnEmpty() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(true);
        assertThat(v.validate("CLIENT1", "")).isFalse();
    }

    @Test
    void validate_returnsFalse_whenMtlsEnabled_andCnMismatch() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(true);
        assertThat(v.validate("CLIENT1", "CLIENT2")).isFalse();
    }

    @Test
    void validate_returnsTrue_whenMtlsEnabled_andCnMatchesSenderCompId() {
        CertificateCompIdValidator v = new CertificateCompIdValidator(true);
        assertThat(v.validate("CLIENT1", "CLIENT1")).isTrue();
    }
}
