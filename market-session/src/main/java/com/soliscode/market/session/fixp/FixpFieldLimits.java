/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.session.fixp.sbe.oe.generated.ExecutionReportEncoder;

/// The venue's own values that the SBE application schema's fixed-length fields must hold (Feature
/// 042 design §5.3): an instrument's Symbol (`char[16]`), SecurityID (`char[12]`) and SecurityType
/// (`char[16]`), and an Account (`char[16]`). A client's values are bounded by the fields it sends
/// them in; the venue's would not fit an ExecutionReport, so with FIXP enabled the start-up refuses
/// reference data holding one (T-0439 calls [#problems]).
///
/// Thread safety: stateless.
public final class FixpFieldLimits {

    /// The longest Symbol.
    public static final int SYMBOL = ExecutionReportEncoder.symbolLength();

    /// The longest SecurityID.
    public static final int SECURITY_ID = ExecutionReportEncoder.securityIdLength();

    /// The longest SecurityType.
    public static final int SECURITY_TYPE = ExecutionReportEncoder.securityTypeLength();

    /// The longest Account.
    public static final int ACCOUNT = ExecutionReportEncoder.accountLength();

    /// The longest ClOrdID (T-0439: an order recovered at start-up is checked against it).
    public static final int CL_ORD_ID = ExecutionReportEncoder.clOrdIdLength();

    /// The longest OrigClOrdID.
    public static final int ORIG_CL_ORD_ID = ExecutionReportEncoder.origClOrdIdLength();

    private FixpFieldLimits() {
    }

    /// Returns what does not fit, one line each.
    ///
    /// @param instruments the configured instruments
    /// @param accounts the configured accounts
    /// @return the problems, empty when everything fits
    public static List<String> problems(final Collection<Instrument> instruments, final Collection<String> accounts) {
        List<String> problems = new ArrayList<>();
        for (final Instrument instrument : instruments) {
            check(problems, "instrument " + instrument.symbol(), "symbol", instrument.symbol(), SYMBOL);
            check(problems, "instrument " + instrument.symbol(), "security-id", instrument.reference().securityId(),
                    SECURITY_ID);
            check(problems, "instrument " + instrument.symbol(), "security-type",
                    instrument.reference().securityType(), SECURITY_TYPE);
        }
        for (final String account : accounts) {
            check(problems, "account " + account, "name", account, ACCOUNT);
        }
        return problems;
    }

    private static void check(final List<String> problems, final String owner, final String field,
            final @Nullable String value, final int limit) {
        if (value != null && value.length() > limit) {
            problems.add(owner + ": " + field + " is " + value.length() + " characters, over the binary order-entry"
                    + " field's " + limit);
        }
    }
}
