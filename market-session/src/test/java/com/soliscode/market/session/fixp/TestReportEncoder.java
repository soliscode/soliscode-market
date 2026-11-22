/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;

import org.agrona.MutableDirectBuffer;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderEncoder;

/// A [FixpReportEncoder] standing in for T-0433's: each message a frame of
/// [FixpFixture#REPORT_LENGTH] bytes whose template says which method wrote it (10, 11, 12, as the
/// schema's) and whose body is a marker counting the messages written.
final class TestReportEncoder implements FixpReportEncoder {

    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private long written;

    @Override
    public int executionReport(final OeExecReportView view, final boolean possResend, final MutableDirectBuffer buffer,
            final int offset) {
        return write(10, buffer, offset);
    }

    @Override
    public int cancelReject(final OeCancelRejectView view, final MutableDirectBuffer buffer, final int offset) {
        return write(11, buffer, offset);
    }

    @Override
    public int massCancelReport(final OeMassCancelReportView view, final MutableDirectBuffer buffer, final int offset) {
        return write(12, buffer, offset);
    }

    private int write(final int templateId, final MutableDirectBuffer buffer, final int offset) {
        int length = FixpFixture.REPORT_LENGTH;
        Sofh.write(buffer, offset, length);
        header.wrap(buffer, offset + Sofh.HEADER_LENGTH).blockLength(length - Sofh.MIN_FRAME_LENGTH)
                .templateId(templateId).schemaId(FixpOutboundHeader.APPLICATION_SCHEMA_ID).version(1);
        buffer.putLong(offset + FixpOutboundHeader.MIN_LENGTH, ++written, ByteOrder.LITTLE_ENDIAN);
        return length;
    }
}
