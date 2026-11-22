/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import com.soliscode.market.api.EventType;
import com.soliscode.market.matching.EventLogWriter;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.assertj.core.api.Assertions.fail;

/// Shared helpers for the admin-ui plugin tests.
final class TestSupport {

    private TestSupport() {
    }

    /// Waits (parking, not sleeping) until `condition` holds, failing after `timeout`.
    static void await(final BooleanSupplier condition, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("condition not met within " + timeout);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }

    /// Appends execution reports `(orderId, leaves)` to the event log at `eventLogDir` with the real writer.
    static void writeExecReports(final Path eventLogDir, final long[][] orderIdAndLeaves) {
        try (EventLogWriter writer = new EventLogWriter(eventLogDir.toString())) {
            for (final long[] report : orderIdAndLeaves) {
                writer.append(new MutableMatchingEvent()
                        .eventType(EventType.EXEC_REPORT.wireValue())
                        .orderId(report[0]).execType(0)
                        .leavesQuantity(report[1]).cumulativeQuantity(100L - report[1])
                        .clOrdId("C" + report[0]));
            }
        }
    }

    /// A plugin context for `sourceId` over `config`, as the host would build it.
    static SimplePluginContext context(final String sourceId, final Map<String, String> config) {
        return new SimplePluginContext(sourceId, config, new VirtualThreadScheduler());
    }

    /// A listener that applies every delivery to a local view and records the deliveries.
    static final class ViewListener implements SubscriptionListener {

        private final Map<RecordKey, FieldMap> view = new java.util.concurrent.ConcurrentHashMap<>();
        private final List<String> deliveries = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            view.put(key, fields);
            deliveries.add("record:" + key.value() + "@" + fields.get("srcSeq"));
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap patch) {
            view.merge(key, patch, FieldMap::merge);
            deliveries.add("patch:" + key.value());
        }

        @Override
        public void onDelete(final RecordKey key) {
            view.remove(key);
            deliveries.add("delete:" + key.value());
        }

        @Override
        public void onClear() {
            view.clear();
            deliveries.add("clear");
        }

        Map<RecordKey, FieldMap> view() {
            return view;
        }

        List<String> deliveries() {
            synchronized (deliveries) {
                return List.copyOf(deliveries);
            }
        }
    }
}
