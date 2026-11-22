/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.session.artiogen.builder.InstrumentEncoder;

/// Feature 041 RD-5 (T-0294): writes an instrument's reference data into the generated Instrument
/// component (SecurityID, SecurityIDSource, SecurityType, MaturityDate, IssueDate, CouponRate),
/// for every outbound message that carries it: ExecutionReport, TradeCaptureReport,
/// SecurityStatus, SecurityList and SecurityDefinition. An instrument without reference data
/// writes none of them. The values are the reference's precomputed FIX forms, and the dates are
/// copied through this instance's scratch bytes, so nothing is allocated. An instance belongs to
/// one encoding thread.
public final class FixInstrumentFields {

    private final byte[] maturityDate = new byte[8];
    private final byte[] issueDate = new byte[8];

    /// Creates a writer for one encoding thread.
    public FixInstrumentFields() {
    }

    /// Writes the reference fields the instrument has.
    ///
    /// @param instrument the message's Instrument component, its Symbol already set
    /// @param reference  the instrument's reference data
    public void reference(final InstrumentEncoder instrument, final InstrumentReference reference) {
        if (reference.isEmpty()) {
            return;
        }
        if (reference.securityId() != null && reference.securityIdSource() != null) {
            instrument.securityID(reference.securityId());
            instrument.securityIDSource(reference.securityIdSource().fixValue());
        }
        if (reference.securityType() != null) {
            instrument.securityType(reference.securityType());
        }
        String maturity = reference.fixMaturityDate();
        if (maturity != null) {
            instrument.maturityDateAsCopy(maturityDate, 0, ascii(maturity, maturityDate));
        }
        String issue = reference.fixIssueDate();
        if (issue != null) {
            instrument.issueDateAsCopy(issueDate, 0, ascii(issue, issueDate));
        }
        if (reference.couponRate() != null) {
            instrument.couponRate(reference.couponMantissa(), reference.couponScale());
        }
    }

    private static int ascii(final String value, final byte[] into) {
        int n = Math.min(value.length(), into.length);
        for (int i = 0; i < n; i++) {
            into[i] = (byte) value.charAt(i);
        }
        return n;
    }
}
