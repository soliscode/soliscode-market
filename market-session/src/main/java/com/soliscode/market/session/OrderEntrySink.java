/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;

/// Where an order-entry session's reports go, whichever protocol it speaks (Feature 042 design
/// §4.2). The outbound poller fills a protocol-neutral report view per event, resolves the order's
/// session and hands the view to its sink: FIX's sends it through Artio, FIXP's numbers and stores
/// it for its connection to write.
///
/// A message from matching's event journal carries the journal's shard and position, so that a sink
/// that keeps what it is given (FIXP's) can skip an event it already holds when a restart's catch-up
/// routes it again (design §3.6); positions are compared only within one shard. A message the session
/// layer produces itself carries shard [#NO_SHARD] and is never skipped.
public interface OrderEntrySink {

    /// The shard of a message that does not come from matching's event journal.
    int NO_SHARD = -1;

    /// The journal position of a message that does not come from matching's event journal.
    long NO_POSITION = -1L;

    /// What a sink that stores its messages (FIXP's) returns when its store refused one: the message is
    /// lost, and the session's connection ends (Feature 042 design §9). No FIX send returns it.
    long NOT_STORED = Long.MIN_VALUE;

    /// Returns the client's CompID on the session, the participant whose orders it carries.
    ///
    /// @return the CompID, or `null` when unknown
    @Nullable String participantCompId();

    /// Returns whether a report given now is the session's live traffic. A sink that is not live is
    /// a session with no connection, which keeps its reports for the next one; the poller treats its
    /// session as logged off (the cancel-all of its last disconnect).
    ///
    /// @return whether it is live
    boolean isLive();

    /// How many reports this sink has dropped, since it was made, before any connection sent
    /// them: a session that keeps its own reports drops its oldest when its store is full. A
    /// session with no store of its own drops none.
    ///
    /// @return the count
    default long droppedUnsent() {
        return 0L;
    }

    /// Sends an `ExecutionReport`.
    ///
    /// @param view the report
    /// @param possResend whether a gateway before this one may have sent it (T-0513, ADR 056)
    /// @param shard the shard of the journal it comes from, or [#NO_SHARD]
    /// @param journalPosition its position in that journal, or [#NO_POSITION]
    /// @return a non-negative value once sent or stored; negative if it was not
    long report(OeExecReportView view, boolean possResend, int shard, long journalPosition);

    /// Sends an `OrderCancelReject`.
    ///
    /// @param view the reject
    /// @param shard the shard of the journal it comes from, or [#NO_SHARD]
    /// @param journalPosition its position in that journal, or [#NO_POSITION]
    /// @return a non-negative value once sent or stored; negative if it was not
    long cancelReject(OeCancelRejectView view, int shard, long journalPosition);

    /// T-0513 (ADR 056, section 5): sends an `OrderCancelReject` again, which a gateway before this
    /// one may have sent: marked `PossResend=Y` where the session's protocol has the mark.
    ///
    /// @param view the reject
    /// @param shard the shard of the journal it comes from
    /// @param journalPosition its position in that journal
    /// @return a non-negative value once sent or stored; negative if it was not
    default long cancelRejectAgain(final OeCancelRejectView view, final int shard, final long journalPosition) {
        return cancelReject(view, shard, journalPosition);
    }

    /// Sends an `OrderMassCancelReport`.
    ///
    /// @param view the report
    /// @param shard the shard of the journal it comes from, or [#NO_SHARD]
    /// @param journalPosition its position in that journal, or [#NO_POSITION]
    /// @return a non-negative value once sent or stored; negative if it was not
    long massCancelReport(OeMassCancelReportView view, int shard, long journalPosition);

    /// Returns whether this sink and `other` deliver to the same session (two sinks may wrap one).
    ///
    /// @param other the other sink
    /// @return whether they do
    @SuppressWarnings("ReferenceEquality") // by default, one sink per session: the same sink, the same session
    default boolean sameSessionAs(final OrderEntrySink other) {
        return this == other;
    }
}
