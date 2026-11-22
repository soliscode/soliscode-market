/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.session.artiogen.builder.InstrumentEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: [FixInstrumentFields] writes each reference field the instrument has, and only those.
@Tag("unit")
class FixInstrumentFieldsTest {

    private final FixInstrumentFields fields = new FixInstrumentFields();

    @Test
    @DisplayName("every reference field is written when the instrument has it")
    void everyReferenceFieldIsWritten() {
        InstrumentEncoder enc = new InstrumentEncoder();
        fields.reference(enc, new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP,
                new BigDecimal("4.5"), LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD"));
        assertThat(enc.securityIDAsString()).isEqualTo("91282CJL6");
        assertThat(enc.securityIDSourceAsString()).isEqualTo("1");
        assertThat(enc.securityTypeAsString()).isEqualTo("TNOTE");
        assertThat(enc.hasMaturityDate()).isTrue();
        assertThat(enc.hasIssueDate()).isTrue();
        assertThat(enc.hasCouponRate()).isTrue();
    }

    @Test
    @DisplayName("a SecurityID without its source, and the fields an instrument lacks, are not written")
    void aSecurityIdWithoutItsSourceIsNotWritten() {
        InstrumentEncoder enc = new InstrumentEncoder();
        fields.reference(enc, new InstrumentReference(null, "91282CJL6", null, null, null, null, "USD"));
        assertThat(enc.hasSecurityID()).isFalse();
        assertThat(enc.hasSecurityType()).isFalse();
        assertThat(enc.hasMaturityDate()).isFalse();
        assertThat(enc.hasIssueDate()).isFalse();
        assertThat(enc.hasCouponRate()).isFalse();

        InstrumentEncoder typeOnly = new InstrumentEncoder();
        fields.reference(typeOnly, new InstrumentReference("TBILL", null, null, null, null, null, null));
        assertThat(typeOnly.securityTypeAsString()).isEqualTo("TBILL");
        assertThat(typeOnly.hasSecurityID()).isFalse();

        InstrumentEncoder none = new InstrumentEncoder();
        fields.reference(none, InstrumentReference.NONE);
        assertThat(none.hasSecurityID()).isFalse();
    }
}
