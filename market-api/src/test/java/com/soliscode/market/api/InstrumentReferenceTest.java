/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 041 (T-0294): an instrument's reference data, its validation (RD-2) and its FIX forms.
@Tag("unit")
class InstrumentReferenceTest {

    private static InstrumentReference treasury(final String cusip) {
        return new InstrumentReference("TNOTE", cusip, SecurityIdSource.CUSIP, new BigDecimal("4.125"),
                LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD");
    }

    @Test
    @DisplayName("a treasury note is valid and its fix forms are computed")
    void aTreasuryNoteIsValidAndItsFixFormsAreComputed() {
        InstrumentReference r = treasury("91282CJL6");
        assertThat(r.problems()).isEmpty();
        assertThat(r.couponMantissa()).isEqualTo(4125);
        assertThat(r.couponScale()).isEqualTo(3);
        assertThat(r.fixMaturityDate()).isEqualTo("20331115");
        assertThat(r.fixIssueDate()).isEqualTo("20231115");
        assertThat(r.isEmpty()).isFalse();
        assertThat(InstrumentReference.NONE.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("a whole coupon is written without decimals")
    void aWholeCouponIsWrittenWithoutDecimals() {
        InstrumentReference r = new InstrumentReference(null, null, null, new BigDecimal("5.000"), null, null, null);
        assertThat(r.couponMantissa()).isEqualTo(5);
        assertThat(r.couponScale()).isZero();
        InstrumentReference hundred = new InstrumentReference(null, null, null, new BigDecimal("1E+2"), null, null,
                null);
        assertThat(hundred.couponMantissa()).isEqualTo(100);
        assertThat(hundred.couponScale()).isZero();
    }

    @Test
    @DisplayName("the derived components are recomputed whatever is passed")
    void theDerivedComponentsAreRecomputedWhateverIsPassed() {
        InstrumentReference r = new InstrumentReference("TBOND", null, null, new BigDecimal("2.5"),
                LocalDate.of(2050, 2, 15), null, null, 999L, 7, "garbage", "garbage");
        assertThat(r.couponMantissa()).isEqualTo(25);
        assertThat(r.couponScale()).isEqualTo(1);
        assertThat(r.fixMaturityDate()).isEqualTo("20500215");
        assertThat(r.fixIssueDate()).isNull();
    }

    @Test
    @DisplayName("each problem names its field")
    void eachProblemNamesItsField() {
        assertThat(treasury("91282CJL7").problems())
                .containsExactly("security-id 91282CJL7 has the wrong check digit (expected 6) for CUSIP");
        assertThat(new InstrumentReference(null, "91282CJL6", null, null, null, null, null).problems())
                .containsExactly("security-id needs a security-id-source");
        assertThat(new InstrumentReference(null, null, SecurityIdSource.ISIN, null, null, null, null).problems())
                .containsExactly("security-id-source needs a security-id");
        assertThat(new InstrumentReference(null, null, null, null, null, null, "usd").problems())
                .containsExactly("currency usd is not three upper-case letters (ISO 4217)");
        assertThat(new InstrumentReference(null, null, null, new BigDecimal("-1"), null, null, null).problems())
                .containsExactly("coupon-rate -1 is not between 0 and 100");
        assertThat(new InstrumentReference(null, null, null, new BigDecimal("1.0000000001"), null, null, null)
                .problems()).containsExactly("coupon-rate 1.0000000001 has more than 9 decimals");
        assertThat(new InstrumentReference(null, null, null, null, LocalDate.of(2030, 1, 1), LocalDate.of(2031, 1, 1),
                null).problems()).containsExactly("issue-date 2031-01-01 is after maturity-date 2030-01-01");
    }

    @Test
    @DisplayName("cusips and isins are checked by their check digits")
    void cusipsAndIsinsAreCheckedByTheirCheckDigits() {
        assertThat(SecurityIdSource.CUSIP.invalidReason("037833100")).as("Apple").isNull();
        assertThat(SecurityIdSource.CUSIP.invalidReason("912810TM0")).isNull();
        assertThat(SecurityIdSource.CUSIP.invalidReason("91282CJL")).isEqualTo("is not 9 characters");
        assertThat(SecurityIdSource.CUSIP.invalidReason("91282cJL6")).isEqualTo("has a character a CUSIP cannot");
        assertThat(SecurityIdSource.ISIN.invalidReason("US0378331005")).isNull();
        assertThat(SecurityIdSource.ISIN.invalidReason("US0378331006"))
                .isEqualTo("has the wrong check digit (expected 5)");
        assertThat(SecurityIdSource.ISIN.invalidReason("1S0378331005")).isEqualTo("does not start with a country code");
        assertThat(SecurityIdSource.RIC.invalidReason("AAPL.O")).as("no check digit to check").isNull();
        assertThat(SecurityIdSource.SEDOL.invalidReason(" ")).isEqualTo("is blank");
    }

    @Test
    @DisplayName("security id sources map to their fix values")
    void securityIdSourcesMapToTheirFixValues() {
        assertThat(SecurityIdSource.CUSIP.fixValue()).isEqualTo("1");
        assertThat(SecurityIdSource.ISIN.fixValue()).isEqualTo("4");
        assertThat(SecurityIdSource.fromFix("4")).isEqualTo(SecurityIdSource.ISIN);
        assertThat(SecurityIdSource.fromFix("8")).isEqualTo(SecurityIdSource.EXCHANGE_SYMBOL);
        assertThat(SecurityIdSource.fromFix("Z")).isNull();
    }

    @Test
    @DisplayName("a block is empty only with every field absent")
    void aBlockIsEmptyOnlyWithEveryFieldAbsent() {
        assertThat(new InstrumentReference(null, null, null, null, null, null, null).isEmpty()).isTrue();
        assertThat(new InstrumentReference("T", null, null, null, null, null, null).isEmpty()).isFalse();
        assertThat(new InstrumentReference(null, "X", null, null, null, null, null).isEmpty()).isFalse();
        assertThat(new InstrumentReference(null, null, SecurityIdSource.RIC, null, null, null, null).isEmpty())
                .isFalse();
        assertThat(new InstrumentReference(null, null, null, BigDecimal.ONE, null, null, null).isEmpty()).isFalse();
        assertThat(new InstrumentReference(null, null, null, null, LocalDate.of(2030, 1, 1), null, null).isEmpty())
                .isFalse();
        assertThat(new InstrumentReference(null, null, null, null, null, LocalDate.of(2020, 1, 1), null).isEmpty())
                .isFalse();
        assertThat(new InstrumentReference(null, null, null, null, null, null, "USD").isEmpty()).isFalse();
    }

    @Test
    @DisplayName("an instrument normalizes a missing reference")
    void anInstrumentNormalizesAMissingReference() {
        Instrument i = new Instrument(1, "UST10Y", PriceScale.UNIT, 0L, 0L, 1L, 0L, TradingMode.ORDER, 1L, 0L,
                false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L, InstrumentConfigOverrides.NONE, null);
        assertThat(i.reference()).isSameAs(InstrumentReference.NONE);
        Instrument withRef = i.withReference(treasury("91282CJL6"), 5L);
        assertThat(withRef.reference().securityId()).isEqualTo("91282CJL6");
        assertThat(withRef.withHalted(6L).reference()).as("copies keep it").isEqualTo(withRef.reference());
    }
}
