/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/// An instrument's reference data (Feature 041, T-0294): what a bond such as a U.S. Treasury is,
/// beyond its trading rules. Every field is optional; [#NONE] has none.
///
/// The last four components are the FIX forms of the coupon and dates, derived by the compact
/// constructor from the others (any value passed for them is replaced), so that encoders write
/// them without allocating. Build one with the seven-argument constructor.
///
/// @param securityType     FIX SecurityType (167), e.g. `TNOTE`, `TBOND`, `TBILL`, `CS`
/// @param securityId       FIX SecurityID (48), e.g. a CUSIP
/// @param securityIdSource FIX SecurityIDSource (22); set exactly when `securityId` is
/// @param couponRate       FIX CouponRate (223), a percent such as `4.125`
/// @param maturityDate     FIX MaturityDate (541)
/// @param issueDate        FIX IssueDate (225)
/// @param currency         FIX Currency (15), ISO 4217
/// @param couponMantissa   derived: the coupon's mantissa at [#couponScale] decimals (0 without one)
/// @param couponScale      derived: the coupon's decimals, 0 or more
/// @param fixMaturityDate  derived: the maturity date as `YYYYMMDD`, or `null`
/// @param fixIssueDate     derived: the issue date as `YYYYMMDD`, or `null`
@NullMarked
public record InstrumentReference(
        @Nullable String securityType,
        @Nullable String securityId,
        @Nullable SecurityIdSource securityIdSource,
        @Nullable BigDecimal couponRate,
        @Nullable LocalDate maturityDate,
        @Nullable LocalDate issueDate,
        @Nullable String currency,
        long couponMantissa,
        int couponScale,
        @Nullable String fixMaturityDate,
        @Nullable String fixIssueDate
) {

    /// No reference data.
    public static final InstrumentReference NONE = new InstrumentReference(null, null, null, null, null, null, null);

    private static final DateTimeFormatter FIX_DATE = DateTimeFormatter.BASIC_ISO_DATE;

    /// Derives the FIX forms from the fields.
    public InstrumentReference {
        if (couponRate != null && couponRate.signum() >= 0
                && couponRate.compareTo(BigDecimal.valueOf(100)) <= 0) {
            BigDecimal c = couponRate.stripTrailingZeros();
            if (c.scale() < 0) {
                c = c.setScale(0);
            }
            couponScale = c.scale();
            couponMantissa = c.unscaledValue().longValueExact();
        } else {
            couponScale = 0;
            couponMantissa = 0L;
        }
        fixMaturityDate = maturityDate == null ? null : maturityDate.format(FIX_DATE);
        fixIssueDate = issueDate == null ? null : issueDate.format(FIX_DATE);
    }

    /// A reference block from its fields.
    ///
    /// @param securityTypeArg     FIX SecurityType (167), or `null`
    /// @param securityIdArg       FIX SecurityID (48), or `null`
    /// @param securityIdSourceArg FIX SecurityIDSource (22), or `null`
    /// @param couponRateArg       CouponRate (223), a percent, or `null`
    /// @param maturityDateArg     MaturityDate (541), or `null`
    /// @param issueDateArg        IssueDate (225), or `null`
    /// @param currencyArg         Currency (15), or `null`
    public InstrumentReference(final @Nullable String securityTypeArg, final @Nullable String securityIdArg,
            final @Nullable SecurityIdSource securityIdSourceArg, final @Nullable BigDecimal couponRateArg,
            final @Nullable LocalDate maturityDateArg, final @Nullable LocalDate issueDateArg,
            final @Nullable String currencyArg) {
        this(securityTypeArg, securityIdArg, securityIdSourceArg, couponRateArg, maturityDateArg, issueDateArg,
                currencyArg, 0L, 0, null, null);
    }

    /// Whether the block holds anything.
    ///
    /// @return `true` if every field is absent
    public boolean isEmpty() {
        return securityType == null && securityId == null && securityIdSource == null && couponRate == null
                && maturityDate == null && issueDate == null && currency == null;
    }

    /// What is wrong with the block (Feature 041 RD-2), one entry per problem, each naming its field
    /// as in the settings (`security-id`, `coupon-rate`, …).
    ///
    /// @return the problems; empty when the block is valid
    public List<String> problems() {
        List<String> problems = new ArrayList<>();
        addSecurityIdProblems(problems);
        if (securityType != null && (securityType.isBlank() || securityType.length() > 32)) {
            problems.add("security-type must be 1 to 32 characters");
        }
        if (currency != null && !currency.matches("[A-Z]{3}")) {
            problems.add("currency " + currency + " is not three upper-case letters (ISO 4217)");
        }
        addCouponRateProblems(problems);
        if (issueDate != null && maturityDate != null && issueDate.isAfter(maturityDate)) {
            problems.add("issue-date " + issueDate + " is after maturity-date " + maturityDate);
        }
        return problems;
    }

    private void addSecurityIdProblems(final List<String> problems) {
        if ((securityId == null) != (securityIdSource == null)) {
            problems.add(securityId == null ? "security-id-source needs a security-id"
                    : "security-id needs a security-id-source");
        }
        if (securityId != null && securityIdSource != null) {
            String why = securityIdSource.invalidReason(securityId);
            if (why != null) {
                problems.add("security-id " + securityId + " " + why + " for " + securityIdSource);
            }
        }
    }

    private void addCouponRateProblems(final List<String> problems) {
        if (couponRate == null) {
            return;
        }
        if (couponRate.signum() < 0 || couponRate.compareTo(BigDecimal.valueOf(100)) > 0) {
            problems.add("coupon-rate " + couponRate.toPlainString() + " is not between 0 and 100");
        } else if (couponRate.stripTrailingZeros().scale() > 9) {
            problems.add("coupon-rate " + couponRate.toPlainString() + " has more than 9 decimals");
        }
    }
}
