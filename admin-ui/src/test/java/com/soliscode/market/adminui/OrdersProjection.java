/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.source.OpenResult;

/// Test projection over the event log exercising all three table mappings: an execution report with
/// open quantity upserts the order's row, one with no open quantity deletes it, and a source reset
/// clears the table.
final class OrdersProjection implements Projection<MatchingEvent> {

    static final String ENTITY = "orders";

    @Override
    public void onRecord(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
        if (event.eventType() != EventType.EXEC_REPORT.wireValue()) {
            return;
        }
        String key = Long.toString(event.orderId());
        if (event.leavesQuantity() > 0) {
            sink.upsert(ENTITY, key, FeedRow.builder(1, srcSeq, 0L)
                    .int64("orderId", event.orderId())
                    .int64("leaves", event.leavesQuantity())
                    .int64("cum", event.cumulativeQuantity())
                    .build());
        } else {
            sink.delete(ENTITY, key);
        }
    }

    @Override
    public void onSourceReset(final OpenResult reason, final FeedSink sink) {
        sink.clear(ENTITY);
    }
}
