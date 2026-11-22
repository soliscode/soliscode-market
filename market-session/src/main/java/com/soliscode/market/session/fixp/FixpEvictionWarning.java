/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;

import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.fixp.sbe.oe.generated.ExecutionReportEncoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.MessageHeaderDecoder;

/// [FixpEvictionListener#warning]: a WARN naming the configured session, the number and, for an
/// ExecutionReport, its ExecID (Feature 042 design §3.4, RTX-4; T-0433), decoded from the stored
/// message. Any other message (a reject, a mass cancel report, a NotApplied of the session schema)
/// is named by its template. A message too short for its ExecID is named without it: the listener
/// never throws.
///
/// Thread safety: stateless; it allocates only to log.
final class FixpEvictionWarning implements FixpEvictionListener {

    static final FixpEvictionWarning INSTANCE = new FixpEvictionWarning();

    private static final Logger LOG = LoggerFactory.getLogger(FixpEvictionListener.class);

    private static final int TEMPLATE_ID_OFFSET = Sofh.HEADER_LENGTH + MessageHeaderDecoder.templateIdEncodingOffset();
    private static final int EXEC_ID_OFFSET = FixpOutboundHeader.SEQ_NUM_OFFSET
            + ExecutionReportEncoder.execIdEncodingOffset();
    private static final int EXEC_ID_LENGTH = ExecutionReportEncoder.execIdLength();

    private FixpEvictionWarning() {
    }

    @Override
    public void evictedUnsent(final String label, final long seqNo, final DirectBuffer buffer, final int offset,
            final int length) {
        if (length < TEMPLATE_ID_OFFSET + Short.BYTES) {
            LOG.warn("FIXP {}: message {} evicted from retention before any connection wrote it", label, seqNo);
            return;
        }
        int templateId = buffer.getShort(offset + TEMPLATE_ID_OFFSET, ByteOrder.LITTLE_ENDIAN) & 0xFFFF;
        boolean application = FixpOutboundHeader.isApplication(buffer, offset);
        if (application && templateId == ExecutionReportEncoder.TEMPLATE_ID
                && length >= EXEC_ID_OFFSET + EXEC_ID_LENGTH) {
            LOG.warn("FIXP {}: message {} (ExecutionReport ExecID={}) evicted from retention before any connection"
                    + " wrote it", label, seqNo, execId(buffer, offset + EXEC_ID_OFFSET));
        } else {
            LOG.warn("FIXP {}: message {} ({} template {}) evicted from retention before any connection wrote it",
                    label, seqNo, application ? "application" : "session", templateId);
        }
    }

    private static String execId(final DirectBuffer buffer, final int at) {
        int n = 0;
        while (n < EXEC_ID_LENGTH && buffer.getByte(at + n) != 0) {
            n++;
        }
        return buffer.getStringWithoutLengthAscii(at, n);
    }
}
