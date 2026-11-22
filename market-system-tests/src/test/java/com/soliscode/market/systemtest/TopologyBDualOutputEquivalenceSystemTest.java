/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.adminui.VenueDataSourcePlugin;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.kafka.EmbeddedKafkaBroker;
import com.soliscode.market.eventfeed.kafka.EventFeedProperties;
import com.soliscode.market.eventfeed.kafka.EventFeedService;
import com.soliscode.market.eventfeed.kafka.FeedTopics;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.plugin.kafka.KafkaConsumerPlugin;

import io.aeron.driver.MediaDriver;

import static com.soliscode.market.systemtest.KafkaFeedTestSupport.TIMEOUT;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.await;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0195 — the dual-output equivalence test (ADR-037 Consequences): the admin UI's two sources show
/// the same rows.
///
/// One Topology B venue runs a scenario — resting orders, trades, a halt and resume, a kill switch
/// and its release, a config reset — while both outputs of the feed core run over its logs: the dev
/// venue data-source plugin (`soliscode.market-venue`, no Kafka), and the production path, the Kafka
/// output (`market-event-feed`) into an embedded broker, read back by WebUI's stock
/// `soliscode.kafka-consumer`. Every table's rows, as each plugin hands them to a view (WebUI
/// `FieldMap`s by `RecordKey`), must be identical apart from `ts` — the wall-clock time each output
/// emitted the row.
@Tag("system")
class TopologyBDualOutputEquivalenceSystemTest {

    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int AAPL = 1;
    private static final int UNUSED_ACCOUNT = 9_902;
    private static final Principal OPERATOR = new Principal("operator", Set.of("VENUE_OPERATOR"), "test");

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> closeables = new ArrayList<>();
    private EmbeddedKafkaBroker broker;
    private ConfigurableApplicationContext venue;
    private ArtioFixTestClient orders;
    private long correlation;

    @BeforeEach
    void freshState() {
        closeables.clear();
    }

    @AfterEach
    void stopAll() throws Exception {
        for (int i = closeables.size() - 1; i >= 0; i--) {
            closeables.get(i).close();
        }
        if (orders != null) {
            orders.stop();
        }
        if (venue != null) {
            venue.close();
        }
        if (broker != null) {
            broker.close();
        }
        orders = null;
        venue = null;
        broker = null;
    }

    @Test
    @DisplayName("the dev plugin and the kafka path show the same rows for every table")
    void theDevPluginAndTheKafkaPathShowTheSameRowsForEveryTable() throws Exception {
        Path work = Files.createTempDirectory(tempDir, "test");
        broker = EmbeddedKafkaBroker.start(work.resolve("broker"));
        Path root = work.resolve("venue");
        Path adminBroadcast = root.resolve("admin-broadcast");
        venue = KafkaFeedTestSupport.startVenue(root, adminBroadcast);
        venue.getBean(MarketStateManager.class).open();
        String aeron = venue.getBean(MediaDriver.class).aeronDirectoryName();
        int oePort = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
        orders = PooledArtioClientSupport.startOeClient("localhost", oePort, "ARTIOKFPOOLOE", "TBDUALOUT", aeron,
                OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, venue);
        VenuePaths paths = new VenuePaths(root.resolve("commands"), root.resolve("events"), adminBroadcast);
        List<String> tables = VenueProjections.STANDARD_STATE_ENTITIES;

        // Dev output: the venue data-source plugin over the venue's queues.
        Map<String, View> dev = subscribeAll(devPlugin(paths), tables, table -> Map.of());
        // Production output: the Kafka feed, read by WebUI's stock Kafka consumer.
        EventFeedService feed = new EventFeedService(new EventFeedProperties("DUAL", "market",
                broker.bootstrapServers(), paths.commandLogDir().toString(), paths.eventLogDir().toString(),
                paths.adminBroadcastDir().toString(), null, work.resolve("feed.checkpoint").toString(), null, null,
                2_000L, "SBE", 0, (short) 0, 0L, 5L, 2_000L, 10_000L, 100L, 100L, Map.of()));
        feed.start();
        closeables.add(feed);
        FeedTopics topics = new FeedTopics("market", "DUAL");
        Map<String, View> prod = subscribeAll(kafkaPlugin(), tables,
                table -> Map.of("topic", topics.state(table)));

        rest('1', 97, 3);
        rest('2', 110, 4);
        trade(100);
        trade(101);
        AdminCommandRouter router = venue.getBean(AdminCommandRouter.class);
        admin(router, AdminCommandType.HALT_INSTRUMENT, c -> c.withInstrumentId(AAPL));
        admin(router, AdminCommandType.RESUME_INSTRUMENT, c -> c.withInstrumentId(AAPL));
        admin(router, AdminCommandType.KILL_SWITCH_ACCOUNT, c -> c.withAccountId(UNUSED_ACCOUNT));
        admin(router, AdminCommandType.KILL_SWITCH_FIRM, c -> c.withFirmId(UNUSED_ACCOUNT));
        admin(router, AdminCommandType.UNBLOCK_TARGET, c -> c.withFirmId(UNUSED_ACCOUNT)
                .withParameter(KillSwitchScope.FIRM.wireValue()));
        SystemConfigService config = venue.getBean(SystemConfigService.class);
        config.reset(config.catalog().all().iterator().next(), OPERATOR, "baseline")
                .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        await("the dev view to show the trades", () -> dev.get("trade-stats").has(Integer.toString(AAPL),
                "tradeCount", 2L));
        await("both views to agree on every table", () -> tables.stream()
                .allMatch(table -> dev.get(table).rows().equals(prod.get(table).rows())));
        for (final String table : List.of("instrument-status", "book", "trade-stats", "kill-switch")) {
            assertThat(dev.get(table).rows()).as("%s is exercised", table).isNotEmpty();
        }
        assertThat(dev.get("kill-switch").rows().keySet()).as("the released block is gone in both")
                .containsExactly("ACCOUNT:" + UNUSED_ACCOUNT);
    }

    // ------------------------------------------------------------------

    private DataSourcePlugin devPlugin(final VenuePaths paths) {
        VenueDataSourcePlugin plugin = new VenueDataSourcePlugin();
        start(plugin, Map.of("commandLogDir", paths.commandLogDir().toString(),
                "eventLogDir", paths.eventLogDir().toString(),
                "adminBroadcastDir", paths.adminBroadcastDir().toString(),
                "statusIntervalMs", "100"));
        return plugin;
    }

    private DataSourcePlugin kafkaPlugin() {
        KafkaConsumerPlugin plugin = new KafkaConsumerPlugin();
        start(plugin, Map.of("bootstrapServers", broker.bootstrapServers(),
                "groupId", "t0195-" + UUID.randomUUID(), "autoOffsetReset", "earliest"));
        return plugin;
    }

    private void start(final DataSourcePlugin plugin, final Map<String, String> config) {
        VirtualThreadScheduler scheduler = new VirtualThreadScheduler();
        closeables.add(scheduler);
        plugin.init(new SimplePluginContext(plugin.descriptor().pluginId(), config, scheduler));
        plugin.start();
        closeables.add(plugin::stop);
    }

    private Map<String, View> subscribeAll(final DataSourcePlugin plugin, final List<String> tables,
            final Function<String, Map<String, String>> sourceOptions) {
        Map<String, View> views = new HashMap<>();
        for (final String table : tables) {
            View view = new View();
            TableSpec spec = new TableSpec(table, List.of("k"),
                    TableSchema.of(TableSchema.column("k", FieldType.STRING)), sourceOptions.apply(table));
            Subscription subscription = plugin.subscribe(spec, view);
            closeables.add(subscription::close);
            views.put(table, view);
        }
        return views;
    }

    private void admin(final AdminCommandRouter router, final AdminCommandType type,
            final UnaryOperator<SimpleAdminCommand> target) {
        router.route(target.apply(new SimpleAdminCommand().withCommandType(type.wireValue()).withInstrumentId(-1)
                .withCorrelationId(++correlation).withPrincipal(OPERATOR).withReason("equivalence")), "test");
    }

    private void trade(final long price) {
        rest('1', price, 5);
        String sell = send('2', price, 5);
        while (orders.awaitExecReportWithType(sell, 'F', TIMEOUT).getDouble(FixTags.LEAVES_QTY) > 0) {
            // read every fill
        }
    }

    private void rest(final char side, final long price, final long qty) {
        String id = send(side, price, qty);
        orders.awaitExecReportWithType(id, '0', TIMEOUT);
    }

    private String send(final char side, final long price, final long qty) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        orders.send(ArtioNewOrderSingleBuilder.create().clOrdId(id).symbol("AAPL").side(side).orderType('2')
                .quantity(Long.toString(qty)).price(Long.toString(price)).build(), id);
        return id;
    }

    /// A table as a WebUI view holds it: rows by key, each without `ts` (the output's emission time).
    private static final class View implements SubscriptionListener {

        private final Map<String, FieldMap> rows = new ConcurrentHashMap<>();

        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
            rows.put(key.value(), withoutTimestamp(fields));
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap patch) {
            rows.merge(key.value(), withoutTimestamp(patch), FieldMap::merge);
        }

        @Override
        public void onDelete(final RecordKey key) {
            rows.remove(key.value());
        }

        @Override
        public void onClear() {
            rows.clear();
        }

        Map<String, FieldMap> rows() {
            return new TreeMap<>(rows);
        }

        boolean has(final String key, final String column, final Object value) {
            FieldMap row = rows.get(key);
            return row != null && value.equals(row.get(column));
        }

        private static FieldMap withoutTimestamp(final FieldMap fields) {
            FieldMap.Builder copy = FieldMap.builder();
            for (final String column : fields.columns()) {
                if (!FeedRow.TIMESTAMP.equals(column)) {
                    copy.put(column, fields.get(column));
                }
            }
            return copy.build();
        }
    }
}
