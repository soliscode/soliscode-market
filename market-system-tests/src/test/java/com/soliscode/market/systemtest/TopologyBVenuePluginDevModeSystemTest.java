/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.adminui.VenueDataSourcePlugin;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/// T-0198 / ADR-037 dev mode: the admin-ui venue data-source plugin, embedded as it would be in the
/// WebUI monolith, against a real running Topology B venue with **no Kafka** on the classpath.
///
/// A test projection over the event log exercises all three table mappings on live venue traffic:
/// the source opening triggers a cold-start `clear`, a resting order `upsert`s its row, and its
/// cancel `delete`s it. The `feed-status` table reports the venue sources open, and the absent
/// admin-broadcast directory (single-JVM Topology B writes none) is never created (rule I-2).
///
/// The event-log directory is handed to the plugin through a symlink created only AFTER the test
/// has subscribed, so the source opens — and the cold-start `clear` is delivered — after the
/// subscription, deterministically.
///
/// Uses MSFT, which no other Topology B class trades, so the shared venue cannot match the order.
@Tag("system")
class TopologyBVenuePluginDevModeSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String ORDERS = "orders";
    private static final int ORDER_ID_TAG = 37;

    @TempDir
    Path pluginWork;

    private VenueDataSourcePlugin plugin;

    @AfterEach
    void stopPlugin() {
        if (plugin != null) {
            plugin.stop();
        }
    }

    @Test
    @DisplayName("dev mode plugin serves live venue tables with no kafka")
    void devModePluginServesLiveVenueTablesWithNoKafka() throws Exception {
        assertThatThrownBy(() -> Class.forName("org.apache.kafka.clients.consumer.KafkaConsumer"))
                .as("dev mode runs with no Kafka on the classpath")
                .isInstanceOf(ClassNotFoundException.class);

        Path eventLogLink = pluginWork.resolve("event-log");
        Path absentBroadcast = pluginWork.resolve("admin-broadcast");
        plugin = new VenueDataSourcePlugin(VenueProjections.builder().eventLog(new OrdersProjection()).build());
        plugin.init(new SimplePluginContext("venue", Map.of(
                "commandLogDir", commandLogPath(),
                "eventLogDir", eventLogLink.toString(),
                "adminBroadcastDir", absentBroadcast.toString(),
                "statusIntervalMs", "100"), new VirtualThreadScheduler()));
        plugin.start();

        View orders = new View();
        View status = new View();
        plugin.subscribe(TableSpec.of(ORDERS, List.of("orderId")), orders);
        plugin.subscribe(TableSpec.of("feed-status", List.of("feed")), status);

        Files.createSymbolicLink(eventLogLink, Path.of(eventLogPath()));
        await(() -> !orders.deliveries().isEmpty());
        assertThat(orders.deliveries().get(0)).as("cold start clears before replaying the venue log")
                .isEqualTo("clear");

        String clOrdId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("MSFT").side('1').orderType('2').quantity("100").price("99").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        String orderId = ack.getString(ORDER_ID_TAG);
        await(() -> orders.leaves(orderId) == 100L);

        String cancelId = uid();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(clOrdId).clOrdId(cancelId).symbol("MSFT").side('1').build());
        artioOrderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);
        await(() -> !orders.view.containsKey(RecordKey.of(orderId)));
        assertThat(orders.deliveries()).contains("delete:" + orderId);

        await(() -> Boolean.TRUE.equals(status.bool("eventLogOpen"))
                && Boolean.TRUE.equals(status.bool("commandLogOpen")));
        assertThat(status.bool("adminBroadcastOpen")).isFalse();
        assertThat(Files.exists(absentBroadcast)).as("absent venue queue never created (I-2)").isFalse();

        try (SnapshotResult snapshot = plugin.snapshot(TableSpec.of(ORDERS, List.of("orderId")),
                SnapshotRequest.of(100_000))) {
            List<RecordKey> keys = new ArrayList<>();
            snapshot.rows().forEachRemaining(e -> keys.add(e.getKey()));
            assertThat(keys).doesNotContain(RecordKey.of(orderId));
        }
    }

    private static void await(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("condition not met within " + TIMEOUT);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /// Open-order rows from execution reports: upsert while quantity is open, delete when none is.
    private static final class OrdersProjection implements Projection<MatchingEvent> {

        @Override
        public void onRecord(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
            if (event.eventType() != EventType.EXEC_REPORT.wireValue()) {
                return;
            }
            String key = Long.toString(event.orderId());
            if (event.leavesQuantity() > 0) {
                sink.upsert(ORDERS, key, FeedRow.builder(1, srcSeq, 0L)
                        .string("orderId", key).int64("leaves", event.leavesQuantity()).build());
            } else {
                sink.delete(ORDERS, key);
            }
        }

        @Override
        public void onSourceReset(final OpenResult reason, final FeedSink sink) {
            sink.clear(ORDERS);
        }
    }

    /// Applies deliveries to a local view, recording their order.
    private static final class View implements SubscriptionListener {

        private final Map<RecordKey, FieldMap> view = new ConcurrentHashMap<>();
        private final List<String> deliveries = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            view.put(key, fields);
            deliveries.add("record:" + key.value());
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap patch) {
            view.merge(key, patch, FieldMap::merge);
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

        List<String> deliveries() {
            synchronized (deliveries) {
                return List.copyOf(deliveries);
            }
        }

        long leaves(final String orderId) {
            FieldMap row = view.get(RecordKey.of(orderId));
            return row == null || row.getLong("leaves") == null ? -1L : row.getLong("leaves");
        }

        Boolean bool(final String column) {
            FieldMap row = view.get(RecordKey.of("feed"));
            return row == null ? null : row.getBool(column);
        }
    }
}
