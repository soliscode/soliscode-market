/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;

import uk.co.real_logic.artio.session.Session;

/// A FIX session's [OrderEntrySink]: each report is encoded and sent at once on its Artio session,
/// logged on or held offline (Artio numbers an offline session's messages and keeps them for the
/// participant's resend request, ADR 045), so the sink is always live. The poller resolves which
/// Artio session it is, and falls back to the offline one when a send fails.
final class ArtioSessionSink implements OrderEntrySink {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioSessionSink.class);

    private final Session session;
    private final OeOutboundSender sender;

    /// Creates the sink of a session.
    ///
    /// @param sessionArg the Artio session
    /// @param senderArg the order-entry dialect's sender
    ArtioSessionSink(final Session sessionArg, final OeOutboundSender senderArg) {
        this.session = sessionArg;
        this.sender = senderArg;
    }

    /// Returns the Artio session.
    ///
    /// @return the session
    Session session() {
        return session;
    }

    @Override
    public @Nullable String participantCompId() {
        return session.compositeKey().remoteCompId();
    }

    @Override
    public boolean isLive() {
        return true;
    }

    @Override
    public long report(final OeExecReportView view, final boolean possResend, final int shard,
                       final long journalPosition) {
        return sender.sendExecutionReport(session, view, possResend);
    }

    @Override
    public long cancelReject(final OeCancelRejectView view, final int shard, final long journalPosition) {
        return sender.sendOrderCancelReject(session, view);
    }

    @Override
    public long cancelRejectAgain(final OeCancelRejectView view, final int shard, final long journalPosition) {
        return sender.sendOrderCancelReject(session, view, true);
    }

    @Override
    public long massCancelReport(final OeMassCancelReportView view, final int shard, final long journalPosition) {
        long pos;
        try {
            pos = sender.sendMassCancelReport(session, view);
        } catch (final RuntimeException e) {
            // the mass cancel goes on, as when the report cannot be encoded (Feature 040 §6.3)
            LOG.error("OrderMassCancelReport failed session={}", session.compositeKey(), e);
            return OeOutboundSender.ENCODE_FAILED;
        }
        if (pos < 0L) {
            LOG.warn("Could not send OrderMassCancelReport rc={} session={}", pos, session.compositeKey());
        }
        return pos;
    }

    @Override
    public boolean sameSessionAs(final OrderEntrySink other) {
        // Artio Sessions by identity: the same object is the same session, live or held offline.
        return other instanceof ArtioSessionSink artio && wraps(artio.session);
    }

    /// Returns whether this sink sends on a session (the same Artio object).
    ///
    /// @param other the session
    /// @return whether it does
    @SuppressWarnings("ReferenceEquality")
    boolean wraps(final Session other) {
        return other == session;
    }

    @Override
    public String toString() {
        return String.valueOf(session.compositeKey());
    }

    /// A time as a FIX UTC timestamp (`YYYYMMDD-HH:mm:ss.SSS`).
    ///
    /// @param millis milliseconds since the epoch
    /// @return the timestamp
    static String utcTimestamp(final long millis) {
        LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
        return String.format("%04d%02d%02d-%02d:%02d:%02d.%03d",
                ldt.getYear(), ldt.getMonthValue(), ldt.getDayOfMonth(),
                ldt.getHour(), ldt.getMinute(), ldt.getSecond(),
                ldt.getNano() / 1_000_000);
    }
}
