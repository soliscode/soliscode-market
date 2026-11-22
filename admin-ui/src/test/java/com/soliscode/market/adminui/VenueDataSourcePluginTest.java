/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Plugin behaviour against real venue queue files: live tables, snapshot consistency, read-only
/// access (ADR-037 rule I-2), table mapping, health and lifecycle.
class VenueDataSourcePluginTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final TableSpec ORDERS = TableSpec.of("orders", List.of("orderId"));
    private static final TableSpec FEED_STATUS = TableSpec.of("feed-status", List.of("feed"));

    @TempDir
    Path tmp;

    private VenueDataSourcePlugin plugin;

    @AfterEach
    void stopPlugin() {
        if (plugin != null) {
            plugin.stop();
        }
    }

    @Test
    @DisplayName("serves live tables from the venue queues upsert delete and clear")
    void servesLiveTablesFromTheVenueQueuesUpsertDeleteAndClear() {
        Path venue = tmp.resolve("venue");
        TestSupport.writeExecReports(venue.resolve("events"), new long[][] {{1, 100}, {2, 50}});
        plugin = start(venue, Map.of());

        TestSupport.ViewListener orders = new TestSupport.ViewListener();
        plugin.subscribe(ORDERS, orders);
        TestSupport.await(() -> orders.view().size() == 2, TIMEOUT);

        TestSupport.writeExecReports(venue.resolve("events"), new long[][] {{1, 0}, {3, 70}});
        TestSupport.await(() -> orders.view().keySet().equals(
                java.util.Set.of(RecordKey.of("2"), RecordKey.of("3"))), TIMEOUT);
        assertThat(orders.deliveries()).contains("delete:1");

        TestSupport.ViewListener status = new TestSupport.ViewListener();
        plugin.subscribe(FEED_STATUS, status);
        TestSupport.await(() -> status.view().containsKey(RecordKey.of("feed"))
                && Boolean.TRUE.equals(status.view().get(RecordKey.of("feed")).getBool("eventLogOpen")), TIMEOUT);
    }

    @Test
    @DisplayName("cold start clears the table before replaying the venue log")
    void coldStartClearsTheTableBeforeReplayingTheVenueLog() {
        Path venue = tmp.resolve("venue");
        TestSupport.writeExecReports(venue.resolve("events"), new long[][] {{1, 100}});
        plugin = new VenueDataSourcePlugin(VenueProjections.builder().eventLog(new OrdersProjection()).build());
        plugin.init(TestSupport.context("venue", config(venue, Map.of())));
        plugin.start();
        TestSupport.ViewListener orders = new TestSupport.ViewListener();
        plugin.subscribe(ORDERS, orders);
        TestSupport.await(() -> orders.view().size() == 1, TIMEOUT);

        plugin.stop();
        plugin.start();
        TestSupport.ViewListener again = new TestSupport.ViewListener();
        plugin.subscribe(ORDERS, again);
        TestSupport.await(() -> again.view().size() == 1, TIMEOUT);
        assertThat(again.view()).containsOnlyKeys(RecordKey.of("1"));
    }

    @Test
    @DisplayName("snapshot followed by live deltas reproduces the table without duplicate row versions")
    void snapshotFollowedByLiveDeltasReproducesTheTableWithoutDuplicateRowVersions() {
        Path venue = tmp.resolve("venue");
        TestSupport.writeExecReports(venue.resolve("events"), new long[][] {{1, 100}, {2, 90}, {3, 80}});
        plugin = start(venue, Map.of());
        TestSupport.ViewListener live = new TestSupport.ViewListener();
        plugin.subscribe(ORDERS, live);
        TestSupport.await(() -> live.view().size() == 3, TIMEOUT);

        Map<RecordKey, FieldMap> view = new LinkedHashMap<>(snapshotRows(ORDERS, 100));
        int deliveredBeforeDeltas = live.deliveries().size();
        TestSupport.writeExecReports(venue.resolve("events"), new long[][] {{2, 0}, {4, 60}, {3, 40}});
        TestSupport.await(() -> live.view().size() == 3 && live.view().containsKey(RecordKey.of("4"))
                && live.view().get(RecordKey.of("3")).getLong("leaves") == 40L, TIMEOUT);

        for (final String delivery : live.deliveries().subList(deliveredBeforeDeltas, live.deliveries().size())) {
            String key = delivery.substring(delivery.indexOf(':') + 1).split("@")[0];
            if (delivery.startsWith("delete:")) {
                view.remove(RecordKey.of(key));
            } else {
                view.put(RecordKey.of(key), live.view().get(RecordKey.of(key)));
            }
        }
        assertThat(view).isEqualTo(snapshotRows(ORDERS, 100));
        List<String> recordVersions = live.deliveries().stream().filter(d -> d.startsWith("record:")).toList();
        assertThat(recordVersions).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("snapshot honours max rows")
    void snapshotHonoursMaxRows() {
        Path venue = tmp.resolve("venue");
        TestSupport.writeExecReports(venue.resolve("events"), new long[][] {{1, 100}, {2, 90}, {3, 80}});
        plugin = start(venue, Map.of());
        TestSupport.await(() -> snapshotRows(ORDERS, 100).size() == 3, TIMEOUT);

        try (SnapshotResult result = plugin.snapshot(ORDERS, SnapshotRequest.of(2))) {
            assertThat(count(result.rows())).isEqualTo(2);
            assertThat(result.truncated()).isTrue();
        }
    }

    @Test
    @DisplayName("absent venue queues are never created health stays up and feed status shows them closed")
    void absentVenueQueuesAreNeverCreatedHealthStaysUpAndFeedStatusShowsThemClosed() {
        Path venue = tmp.resolve("venue");
        plugin = start(venue, Map.of());
        TestSupport.ViewListener status = new TestSupport.ViewListener();
        plugin.subscribe(FEED_STATUS, status);
        TestSupport.await(() -> status.view().containsKey(RecordKey.of("feed")), TIMEOUT);
        assertThat(plugin.health().state()).isEqualTo(HealthStatus.State.UP);
        assertThat(status.view().get(RecordKey.of("feed")).getBool("eventLogOpen")).isFalse();
        assertThat(status.view().get(RecordKey.of("feed")).getString("feed")).isEqualTo("feed");

        assertThat(Files.exists(venue)).isFalse();
    }

    @Test
    @DisplayName("reading an existing venue queue writes nothing under it")
    void readingAnExistingVenueQueueWritesNothingUnderIt() throws Exception {
        Path venue = tmp.resolve("venue");
        TestSupport.writeExecReports(venue.resolve("events"), new long[][] {{1, 100}, {2, 90}});
        Map<String, String> before = listing(venue);
        plugin = start(venue, Map.of());
        TestSupport.ViewListener orders = new TestSupport.ViewListener();
        plugin.subscribe(ORDERS, orders);
        TestSupport.await(() -> orders.view().size() == 2, TIMEOUT);
        plugin.stop();
        plugin = null;

        assertThat(listing(venue)).isEqualTo(before);
    }

    @Test
    @DisplayName("a table override maps a table id to another entity")
    void aTableOverrideMapsATableIdToAnotherEntity() {
        Path venue = tmp.resolve("venue");
        TestSupport.writeExecReports(venue.resolve("events"), new long[][] {{7, 100}});
        plugin = start(venue, Map.of("table.open-orders", "orders"));
        TestSupport.ViewListener view = new TestSupport.ViewListener();
        plugin.subscribe(TableSpec.of("open-orders", List.of("orderId")), view);
        TestSupport.await(() -> view.view().containsKey(RecordKey.of("7")), TIMEOUT);
        assertThat(plugin.entityFor(TableSpec.of("feed-status", List.of("feed")))).isEqualTo("feed-status");
    }

    @Test
    void lifecycleAndConfigurationErrors() {
        VenueDataSourcePlugin fresh = new VenueDataSourcePlugin();
        assertThat(fresh.descriptor().pluginId()).isEqualTo(VenueDataSourcePlugin.PLUGIN_ID);
        assertThat(fresh.descriptor().spiVersion()).isEqualTo(VenueDataSourcePlugin.SPI_VERSION);
        assertThat(fresh.descriptor().capabilities()).containsExactlyInAnyOrder(
                Capability.SUBSCRIBE, Capability.SNAPSHOT);
        assertThat(fresh.health().state()).isEqualTo(HealthStatus.State.DOWN);
        assertThatThrownBy(fresh::start).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fresh.subscribe(ORDERS, new TestSupport.ViewListener()))
                .isInstanceOf(IllegalStateException.class);
        fresh.stop();

        assertThatThrownBy(() -> fresh.init(TestSupport.context("venue", Map.of("commandLogDir", "/x"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("eventLogDir");
        Map<String, String> badInterval = new HashMap<>(config(tmp.resolve("venue"), Map.of()));
        badInterval.put("statusIntervalMs", "0");
        assertThatThrownBy(() -> fresh.init(TestSupport.context("venue", badInterval)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private VenueDataSourcePlugin start(final Path venue, final Map<String, String> extra) {
        VenueDataSourcePlugin started =
                new VenueDataSourcePlugin(VenueProjections.builder().eventLog(new OrdersProjection()).build());
        started.init(TestSupport.context("venue", config(venue, extra)));
        started.start();
        started.start();
        assertThat(started.health().state()).isEqualTo(HealthStatus.State.UP);
        return started;
    }

    private static Map<String, String> config(final Path venue, final Map<String, String> extra) {
        Map<String, String> config = new HashMap<>();
        config.put("commandLogDir", venue.resolve("commands").toString());
        config.put("eventLogDir", venue.resolve("events").toString());
        config.put("adminBroadcastDir", venue.resolve("admin-broadcast").toString());
        config.put("statusIntervalMs", "20");
        config.putAll(extra);
        return config;
    }

    private Map<RecordKey, FieldMap> snapshotRows(final TableSpec table, final int maxRows) {
        Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        try (SnapshotResult result = plugin.snapshot(table, SnapshotRequest.of(maxRows))) {
            result.rows().forEachRemaining(e -> rows.put(e.getKey(), e.getValue()));
        }
        return rows;
    }

    private static int count(final Iterator<?> it) {
        int n = 0;
        while (it.hasNext()) {
            it.next();
            n++;
        }
        return n;
    }

    private static Map<String, String> listing(final Path root) throws Exception {
        Map<String, String> files = new java.util.TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (final Path p : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(p)) {
                    files.put(root.relativize(p).toString(), Files.size(p) + "@" + Files.getLastModifiedTime(p));
                }
            }
        }
        return files;
    }
}
