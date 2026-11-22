/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;

/// Writes the outbound application messages of the venue's SBE schema from the order-entry report
/// views (Feature 042 design §5.2, tech design decision 6), for the [FixpSessionSink] to number and
/// store. T-0433 supplies it with the application schema's generated codec.
///
/// Each method writes a whole frame at `offset`: the SOFH, the SBE message header and the venue's
/// header ([FixpOutboundHeader], whose `seqNum` and `sendingTimeEpochNs` [FixpSession#append] fills),
/// then the message. One encoder per sink, called under the session's lock.
public interface FixpReportEncoder {

    /// Writes an ExecutionReport.
    ///
    /// @param view the report
    /// @param possResend whether it may have been sent before (a spare's takeover, ADR 043)
    /// @param buffer where to write, at least [FixpSettings#MAX_FRAME_BYTES] from `offset`
    /// @param offset where the frame starts
    /// @return the frame's length
    int executionReport(OeExecReportView view, boolean possResend, MutableDirectBuffer buffer, int offset);

    /// Writes an OrderCancelReject.
    ///
    /// @param view the reject
    /// @param buffer where to write, at least [FixpSettings#MAX_FRAME_BYTES] from `offset`
    /// @param offset where the frame starts
    /// @return the frame's length
    int cancelReject(OeCancelRejectView view, MutableDirectBuffer buffer, int offset);

    /// Writes an OrderMassCancelReport.
    ///
    /// @param view the report
    /// @param buffer where to write, at least [FixpSettings#MAX_FRAME_BYTES] from `offset`
    /// @param offset where the frame starts
    /// @return the frame's length
    int massCancelReport(OeMassCancelReportView view, MutableDirectBuffer buffer, int offset);
}
