/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import com.soliscode.market.transport.codec.sbe.RfqEventCodec;
import com.soliscode.market.transport.codec.sbe.generated.GroupSizeEncodingEncoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqBestExecutionEncoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder;

/// T-0614 (ADR 066): the RFQ service's place on the shard: its shard number and its sizes.
public final class RfqProtocol {

    /// ADR 048's number reserved for RFQ, beyond the matching shards (`FillIdAllocator.MAX_SHARD` is 14).
    public static final int SHARD = 15;
    /// ADR 066, section 3: the longest request, header included.
    public static final int MAX_REQUEST_LENGTH = 65_536;
    /// ADR 066, section 3: the longest output record, header included.
    public static final int MAX_RECORD_LENGTH = 32_768;
    /// The shortest body of an RFQ event record: the codec's prefix and fixed block.
    public static final int SHORTEST_EVENT_BODY = RfqEventCodec.PREFIX_LENGTH + RfqEventEncoder.BLOCK_LENGTH;
    /// The lengths of RFQ's records, for the readers of its recording.
    public static final RecordShape SHAPE = new RecordShape(SHORTEST_EVENT_BODY, MAX_RECORD_LENGTH);
    /// The longest event body a record holds.
    public static final int MAX_EVENT_BODY = MAX_RECORD_LENGTH - ClusterProtocol.OUT_BODY_OFFSET;

    private RfqProtocol() {
    }

    /// The longest best-execution event body for a number of dealers and quotes: the event's block and text
    /// header, the record's block, both groups at those counts, and both strings at their caps.
    ///
    /// @param dealers the dealers a record lists
    /// @param quotes the quotes a record lists
    /// @return the length
    public static int bestExecutionBodyLength(final int dealers, final int quotes) {
        return RfqEventCodec.PREFIX_LENGTH + RfqEventEncoder.BLOCK_LENGTH + Integer.BYTES
                + RfqBestExecutionEncoder.BLOCK_LENGTH
                + GroupSizeEncodingEncoder.ENCODED_LENGTH
                + dealers * RfqBestExecutionEncoder.DealersEncoder.sbeBlockLength()
                + GroupSizeEncodingEncoder.ENCODED_LENGTH
                + quotes * RfqBestExecutionEncoder.QuotesEncoder.sbeBlockLength()
                + RfqBestExecutionEncoder.endTextHeaderLength() + RfqEventCodec.MAX_TEXT_BYTES
                + RfqBestExecutionEncoder.selectionStrategyHeaderLength() + 64;
    }
}
