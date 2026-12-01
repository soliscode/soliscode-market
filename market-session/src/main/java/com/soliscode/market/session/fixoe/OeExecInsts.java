/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;

/// The plugin API's execution instructions and the venue's flags ([ExecInstFlags]).
public final class OeExecInsts {

    /// A request with an instruction its dialect does not map, or a malformed one.
    public static final int UNKNOWN = -1;

    private static final OeExecInst[] ALL = OeExecInst.values();

    private OeExecInsts() {
    }

    /// Returns an instruction's flag.
    ///
    /// @param instruction the instruction
    /// @return its [ExecInstFlags] flag, 0 for [OeExecInst#UNKNOWN]
    public static int flag(final OeExecInst instruction) {
        return switch (instruction) {
            case ALL_OR_NONE -> ExecInstFlags.AON;
            case PARTICIPATE_DONT_INITIATE -> ExecInstFlags.PDI;
            case DO_NOT_INCREASE -> ExecInstFlags.DNI;
            case DO_NOT_REDUCE -> ExecInstFlags.DNR;
            case SUSPEND -> ExecInstFlags.SUSPEND;
            case CANCEL_IF_NOT_BEST -> ExecInstFlags.CINB;
            case UNKNOWN -> ExecInstFlags.NONE;
        };
    }

    /// Returns whether a mask has an instruction.
    ///
    /// @param flags the [ExecInstFlags], or [#UNKNOWN]
    /// @param instruction the instruction
    /// @return whether it has it
    public static boolean has(final int flags, final OeExecInst instruction) {
        if (instruction == OeExecInst.UNKNOWN || flags == UNKNOWN) {
            return instruction == OeExecInst.UNKNOWN && flags == UNKNOWN;
        }
        return (flags & flag(instruction)) != 0;
    }

    /// Returns a request's flags.
    ///
    /// @param view the request
    /// @return its [ExecInstFlags], or [#UNKNOWN]
    public static int flags(final OeNewOrderView view) {
        if (view.execInst(OeExecInst.UNKNOWN)) {
            return UNKNOWN;
        }
        int flags = ExecInstFlags.NONE;
        for (final OeExecInst instruction : ALL) {
            if (view.execInst(instruction)) {
                flags |= flag(instruction);
            }
        }
        return flags;
    }

    /// Returns a report's flags.
    ///
    /// @param view the report
    /// @return its [ExecInstFlags]
    public static int flags(final OeExecReportView view) {
        int flags = ExecInstFlags.NONE;
        for (final OeExecInst instruction : ALL) {
            if (view.execInst(instruction)) {
                flags |= flag(instruction);
            }
        }
        return flags;
    }

    /// Reads FIX 4.4's and FIXP's `ExecInst (18)` ([ExecInstFlags#parse]).
    ///
    /// @param raw the field as sent, its values separated by spaces
    /// @return the [ExecInstFlags], or [#UNKNOWN]
    public static int parse(final CharSequence raw) {
        Integer parsed = ExecInstFlags.parse(raw);
        return parsed != null ? parsed : UNKNOWN;
    }
}
