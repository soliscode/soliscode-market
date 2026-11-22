/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.reference.AdminRestSnapshotSource;
import com.soliscode.market.eventfeed.reference.ReferenceDataProjection;
import com.soliscode.market.eventfeed.reference.ReferenceEntities;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.venue.VenueFeed;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.test.SharedPortAllocator;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0189 comparison test: the market event feed's reference-data tables equal the venue's typed
/// admin REST view after a mutation sequence.
///
/// A standalone single-JVM Topology B venue (admin broadcast in PRIMARY mode, admin REST on a random
/// port) takes one batch of mutations **before** the feed starts — they reach the feed through the
/// cold-start REST snapshot plus the replayed broadcast — and a second batch **after**, which reaches
/// it live from the broadcast. The feed runs the production projection set over an in-memory sink;
/// its six reference tables must converge on the rows built from `GET /admin/…` (envelope fields
/// `v`/`srcSeq`/`ts` excluded, since snapshot and broadcast rows carry different provenance).
@Tag("system")
class TopologyBReferenceDataFeedSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Principal ADMIN =
            new Principal("feed-test", Set.of("VENUE_OPERATOR", "RISK_ADMIN", "FIRM_ADMIN"), "test:t0189");
    private static final Set<String> ENVELOPE = Set.of(FeedRow.VERSION, FeedRow.SOURCE_SEQ, FeedRow.TIMESTAMP);

    @TempDir
    Path work;

    private ConfigurableApplicationContext venue;
    private FeedRuntime feed;
    private Thread feedThread;

    @AfterEach
    void stopAll() throws InterruptedException {
        if (feed != null) {
            feed.stop();
            feedThread.join(TimeUnit.SECONDS.toMillis(10));
        }
        if (venue != null) {
            venue.close();
        }
    }

    @Test
    @DisplayName("reference tables converge on the admin rest view across snapshot and live broadcast")
    void referenceTablesConvergeOnTheAdminRestViewAcrossSnapshotAndLiveBroadcast() throws Exception {
        Path root = work.resolve("venue");
        Path adminBroadcast = root.resolve("admin-broadcast");
        venue = startVenue(root, adminBroadcast);
        int port = Integer.parseInt(venue.getEnvironment().getRequiredProperty("local.server.port"));
        MembershipService membership = venue.getBean(MembershipService.class);
        InstrumentService instruments = venue.getBean(InstrumentService.class);
        InstrumentGroupService groups = venue.getBean(InstrumentGroupService.class);
        SystemConfigService config = venue.getBean(SystemConfigService.class);
        ConfigKey<Long> liveKey = liveLongKey(config);

        // --- before the feed starts: snapshot + replay path ---
        membership.createFirm(new NewFirmRequest(901, "Feed Firm", false), ADMIN, "t0189").get();
        membership.createAccount(new NewAccountRequest(9001, 901, "Feed Acct", 1_000_000L, 1_000_000L,
                1_000L, 1_000L, 2_000L, 10_000L, 10_000_000L), ADMIN, "t0189").get();
        membership.addSession(new NewSessionRequest("FEEDT1", "FEEDS1", 901, SessionType.ORDER_ENTRY,
                Set.of(1), false), ADMIN, "t0189").get();
        // Tick 1, prices 0.0001 to 1000, at the venue's price scale (ADR 046).
        instruments.createInstrument(new NewInstrumentRequest(901, "FEED901", PriceScale.UNIT,
                PriceScale.UNIT / 10_000L, 1_000L * PriceScale.UNIT, 1L, 0L, TradingMode.ORDER,
                1L, 10_000_000L, false, null, 0, 0L, null), ADMIN, "t0189").get();
        groups.createGroup(new NewGroupRequest("feed-g1", "Feed G1", null, null, null, null, null, null, null,
                null), ADMIN, "t0189").get();
        config.set(liveKey, config.get(liveKey), ADMIN, "t0189").get();

        // --- start the feed ---
        InMemoryFeedSink sink = new InMemoryFeedSink();
        AdminRestSnapshotSource rest =
                new AdminRestSnapshotSource("http://127.0.0.1:" + port, null, Duration.ofSeconds(5));
        feed = VenueFeed.builder(
                        new VenuePaths(root.resolve("commands"), root.resolve("events"), adminBroadcast),
                        VenueProjections.standard(rest, System::currentTimeMillis))
                .sink(sink)
                .statusIntervalMillis(100L)
                .idleParkNanos(TimeUnit.MILLISECONDS.toNanos(1))
                .build();
        feedThread = new Thread(feed::run, "t0189-feed");
        feedThread.start();
        awaitConverged(sink, rest);

        // --- after the feed starts: live broadcast path ---
        membership.suspendFirm(901, ADMIN, "t0189").get();
        membership.closeAccount(9001, ADMIN, "t0189").get();
        membership.removeSession("FEEDS1", "FEEDT1", ADMIN, "t0189").get();
        instruments.haltInstrument(901, ADMIN, "t0189").get();
        groups.deleteGroup("feed-g1", ADMIN, "t0189").get();
        groups.createGroup(new NewGroupRequest("feed-g2", "Feed G2", null, null, null, null, null, null, null,
                null), ADMIN, "t0189").get();
        config.reset(liveKey, ADMIN, "t0189").get();

        awaitConverged(sink, rest);
        assertThat(sink.row(ReferenceEntities.FIRMS, "901").orElseThrow().fields()).containsEntry("suspended", true);
        assertThat(sink.row(ReferenceEntities.ACCOUNTS, "9001").orElseThrow().fields()).containsEntry("closed", true);
        assertThat(sink.row(ReferenceEntities.SESSIONS, "FEEDS1/FEEDT1").orElseThrow().fields())
                .containsEntry("removed", true);
        assertThat(sink.row(ReferenceEntities.INSTRUMENTS, "901").orElseThrow().fields()).containsEntry("halted", true);
        assertThat(sink.rows(ReferenceEntities.INSTRUMENT_GROUPS)).containsKey("feed-g2").doesNotContainKey("feed-g1");
    }

    private void awaitConverged(final InMemoryFeedSink sink, final AdminRestSnapshotSource rest) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        Map<String, Map<String, Map<String, Object>>> expected = Map.of();
        Map<String, Map<String, Map<String, Object>>> actual = Map.of();
        while (System.nanoTime() < deadline) {
            expected = restView(rest);
            actual = feedView(sink);
            if (actual.equals(expected)) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        assertThat(actual).as("feed reference tables vs admin REST view").isEqualTo(expected);
    }

    private static Map<String, Map<String, Map<String, Object>>> restView(final AdminRestSnapshotSource rest) {
        Map<String, Map<String, Map<String, Object>>> view = new TreeMap<>();
        view.put(ReferenceEntities.INSTRUMENTS, rows(ReferenceEntities.INSTRUMENTS,
                rest.get("/admin/instruments").path("instruments")));
        view.put(ReferenceEntities.INSTRUMENT_GROUPS, rows(ReferenceEntities.INSTRUMENT_GROUPS,
                rest.get("/admin/instrument-groups").path("groups")));
        view.put(ReferenceEntities.FIRMS, rows(ReferenceEntities.FIRMS, rest.get("/admin/firms").path("firms")));
        view.put(ReferenceEntities.ACCOUNTS,
                rows(ReferenceEntities.ACCOUNTS, rest.get("/admin/accounts").path("accounts")));
        view.put(ReferenceEntities.SESSIONS,
                rows(ReferenceEntities.SESSIONS, rest.get("/admin/sessions").path("sessions")));
        Map<String, Map<String, Object>> configRows = new TreeMap<>();
        for (final JsonNode key : rest.get("/admin/config").path("keys")) {
            configRows.put(key.path("name").asString(),
                    content(ReferenceDataProjection.configRowFromRest(key, 0L, 0L)));
        }
        view.put(ReferenceEntities.CONFIG, configRows);
        return view;
    }

    private static Map<String, Map<String, Object>> rows(final String entity, final JsonNode array) {
        Map<String, Map<String, Object>> rows = new TreeMap<>();
        for (final JsonNode node : array) {
            rows.put(ReferenceDataProjection.keyOf(entity, node),
                    content(ReferenceDataProjection.entityRow(entity, node, 0L, 0L)));
        }
        return rows;
    }

    private static Map<String, Map<String, Map<String, Object>>> feedView(final InMemoryFeedSink sink) {
        Map<String, Map<String, Map<String, Object>>> view = new TreeMap<>();
        for (final String entity : ReferenceEntities.ALL) {
            Map<String, Map<String, Object>> rows = new TreeMap<>();
            sink.rows(entity).forEach((key, row) -> rows.put(key, content(row)));
            view.put(entity, rows);
        }
        return view;
    }

    private static Map<String, Object> content(final FeedRow row) {
        Map<String, Object> content = new LinkedHashMap<>();
        row.fields().forEach((name, value) -> {
            if (!ENVELOPE.contains(name)) {
                content.put(name, value);
            }
        });
        return content;
    }

    @SuppressWarnings("unchecked")
    private static ConfigKey<Long> liveLongKey(final SystemConfigService config) {
        return (ConfigKey<Long>) config.catalog().all().stream()
                .filter(k -> k.mutability() == Mutability.LIVE && k.type() == Long.class)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no LIVE Long config key in the catalog"));
    }

    private static ConfigurableApplicationContext startVenue(final Path root, final Path adminBroadcast)
            throws Exception {
        Files.createDirectories(root);
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-b")
                .web(WebApplicationType.SERVLET)
                .run(
                        "--server.port=0",
                        "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + root.resolve("dc-store"),
                        "--market.persistence.enabled=true",
                        "--market.persistence.command-log-path=" + root.resolve("commands"),
                        "--market.persistence.event-log-path=" + root.resolve("events"),
                        "--market.persistence.snapshot-path=" + root.resolve("snapshots"),
                        "--market.admin.broadcast.log-path=" + adminBroadcast,
                        "--market.transport.type=SOCKET",
                        "--market.metrics.enabled=false");
    }
}
