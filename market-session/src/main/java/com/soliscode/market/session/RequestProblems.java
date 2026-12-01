/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;

/// The platform's answers to what a dialect finds wrong with a request (Feature 040 §6.2, Rule
/// OEP-5): the dialect says what is wrong, and this says what the client is told.
final class RequestProblems {

    private static final int TAG_MASS_CANCEL_REQUEST_TYPE = 530;

    private RequestProblems() {
    }

    /// Returns the `Text (58)` for a problem.
    ///
    /// @param problem the problem
    /// @param dialect the dialect that found it
    /// @return the text
    static String text(final OeRequestProblem problem, final OeFixFormatPlugin dialect) {
        String field = problem.fieldName() + " (" + problem.tag() + ")";
        return switch (problem.kind()) {
            case UNSUPPORTED_FIELD -> "Unsupported on " + version(dialect.manifest()) + ": " + field;
            case UNSUPPORTED_VALUE -> "Unsupported on " + version(dialect.manifest()) + ": " + field + " value "
                    + problem.value();
            case MISSING_FIELD -> "Required field missing: " + field;
            case INVALID_VALUE -> "Invalid " + field;
            case REPEATED_FIELD -> "Repeated field: " + field;
        };
    }

    /// A dialect's FIX version, as a client knows it. One the venue has no name for is its
    /// `BeginString`, with its ApplVerID when it has one.
    private static String version(final OePluginManifest manifest) {
        String begin = manifest.beginString();
        String applVerId = manifest.applVerId().orElse("");
        String declared = begin.equals("FIXT.1.1") ? begin + " " + applVerId : begin;
        return switch (declared) {
            case "FIX.4.0", "FIXT.1.1 2" -> "FIX 4.0";
            case "FIX.4.1", "FIXT.1.1 3" -> "FIX 4.1";
            case "FIX.4.2", "FIXT.1.1 4" -> "FIX 4.2";
            case "FIX.4.3", "FIXT.1.1 5" -> "FIX 4.3";
            case "FIX.4.4", "FIXT.1.1 6" -> "FIX 4.4";
            case "FIXT.1.1 7" -> "FIX 5.0";
            case "FIXT.1.1 8" -> "FIX 5.0 SP1";
            case "FIXT.1.1 9" -> "FIX 5.0 SP2";
            default -> applVerId.isEmpty() ? begin : begin + " ApplVerID " + applVerId;
        };
    }

    /// Refuses a new order whose dialect finds something wrong. It is asked before anything else, so
    /// nothing has been looked up or stored.
    ///
    /// @param request the order
    /// @param orderId the order's id
    /// @param dialect the dialect that decoded it
    /// @param mapper the venue's reject mapper
    /// @param rejects where the refusal goes
    /// @return whether it was refused
    static boolean refused(final OeNewOrderView request, final long orderId,
            final OeFixFormatPlugin dialect, final RejectCodeMapper mapper, final RejectSink rejects) {
        OeRequestProblem problem = request.problem();
        if (problem == null) {
            return false;
        }
        RejectCause cause = switch (problem.kind()) {
            case MISSING_FIELD -> RejectCause.REQUIRED_FIELD_MISSING;
            case INVALID_VALUE, REPEATED_FIELD -> RejectCause.INVALID_REQUEST_FIELD;
            case UNSUPPORTED_FIELD, UNSUPPORTED_VALUE -> RejectCause.UNSUPPORTED_REQUEST_FIELD;
        };
        rejects.rejectOrderWithReason(orderId, mapper.ordRejReason(cause), text(problem, dialect));
        return true;
    }

    /// Refuses a cancel or a replace whose dialect finds something wrong. It is asked once the order it names could
    /// be cancelled or replaced, and before anything is changed, so the reject has the order's id and status.
    ///
    /// @param problem what its dialect finds wrong with it, or `null`
    /// @param order the order it names
    /// @param dialect the dialect that decoded it
    /// @param rejects where the refusal goes
    /// @return whether it was refused
    static boolean refused(final @Nullable OeRequestProblem problem, final MutableOrderContext order,
            final OeFixFormatPlugin dialect, final RejectSink rejects) {
        if (problem == null) {
            return false;
        }
        rejects.rejectCancel(OeCodes.CXL_REJ_OTHER, order, text(problem, dialect));
        return true;
    }

    /// Returns whether a mass cancel's problem can have no report (35=r), but only a business reject:
    /// its `MassCancelRequestType (530)` is missing, too long or repeated, so there is none to write.
    ///
    /// @param problem the mass cancel's problem
    /// @return whether it can have none
    static boolean noReport(final OeRequestProblem problem) {
        return switch (problem.kind()) {
            case MISSING_FIELD, INVALID_VALUE -> true;
            case REPEATED_FIELD -> problem.tag() == TAG_MASS_CANCEL_REQUEST_TYPE;
            case UNSUPPORTED_FIELD, UNSUPPORTED_VALUE -> false;
        };
    }

    /// Returns whether a throttled mass cancel can have no report (35=r), because its
    /// `MassCancelRequestType (530)` is missing, too long or repeated. The session's dialect reads it, as it
    /// does a request that is not throttled, so both have one result. FIX 4.4 finds nothing wrong.
    ///
    /// @param dialect the session's dialect
    /// @param request the throttled mass cancel
    /// @return whether it can have none
    static boolean noReport(final OeFixFormatPlugin dialect, final QueuedRequest request) {
        byte[] message = new byte[request.length()];
        request.buffer().getBytes(request.offset(), message);
        MassCancelProblem problem = new MassCancelProblem();
        dialect.decodeApplicationMessage(request.messageType(), message, 0, message.length, problem);
        OeRequestProblem found = problem.found;
        return found != null && noReport(found);
    }

    /// Keeps a mass cancel's problem.
    private static final class MassCancelProblem implements OeRequestSink {
        private @Nullable OeRequestProblem found;

        @Override
        public void onMassCancel(final OeMassCancelView view) {
            found = view.problem();
        }

        @Override
        public void onNewOrder(final OeNewOrderView view) {
            // not a mass cancel
        }

        @Override
        public void onCancel(final OeCancelView view) {
            // not a mass cancel
        }

        @Override
        public void onCancelReplace(final OeCancelReplaceView view) {
            // not a mass cancel
        }
    }
}
