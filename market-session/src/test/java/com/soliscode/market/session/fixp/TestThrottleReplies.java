/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.session.OrderEntrySink;

/// [FixpThrottleReplies] standing in for [FixpOrderRequests] in the tests of the throttle's flow,
/// whose messages are markers rather than requests: a throttle reject is a BusinessMessageReject,
/// BusinessRejectReason [#APPLICATION_NOT_AVAILABLE], with the throttle's text; a catalog refusal
/// [UnsupportedMessageReject]'s; each warning is kept.
final class TestThrottleReplies implements FixpThrottleReplies {

    /// FIX 4.4's BusinessRejectReason 4, application not available.
    static final int APPLICATION_NOT_AVAILABLE = 4;

    final List<String> warnings = new ArrayList<>();

    private final SbeReportEncoder encoder = new SbeReportEncoder();
    private final UnsupportedMessageReject unsupported = new UnsupportedMessageReject();
    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);

    @Override
    public boolean reject(final FixpSession session, final long seqNo, final int templateId, final DirectBuffer buffer,
            final int offset, final int length, final String text) {
        int frameLength = encoder.businessReject(seqNo, templateId, APPLICATION_NOT_AVAILABLE, "", text, frame, 0);
        return session.append(frame, 0, frameLength, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)
                != FixpSession.NOT_APPENDED;
    }

    @Override
    public boolean unsupported(final FixpSession session, final long seqNo, final int templateId, final String text) {
        return unsupported.reject(session, seqNo, templateId, text);
    }

    @Override
    public void warn(final FixpSession session, final String text) {
        warnings.add(text);
    }
}
