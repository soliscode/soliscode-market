/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.reference.AdminRestSnapshotSource;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.state.InstrumentStatusProjection;
import com.soliscode.market.eventfeed.state.KillSwitchProjection;
import com.soliscode.market.eventfeed.venue.VenueFeed;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.SharedPortAllocator;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0190 / T-0206 comparison test: the market event feed's `instrument-status` and `kill-switch` tables
/// equal the venue's admin REST views — `GET /admin/instruments/{symbol}/state` and
/// `GET /admin/kill-switch/blocked` — after every step of an admin scenario.
///
/// A standalone single-JVM Topology B venue (persistence on, admin REST on a random port) is driven
/// through the legacy admin REST routes: halt, suspend, resume, unsuspend, intraday-auction trigger
/// and resume-via-auction on two instruments, then firm and account kill switches and unblocks. The
/// feed runs the production projection set over an in-memory sink; after each step its rows must
/// converge on the REST views. Instrument rows are compared on the REST columns (envelope and the
/// reference-price columns excluded) for every configured instrument — each has a row from venue
/// start, when matching announces its state (T-0206); kill-switch rows count as blocked once confirmed by the
/// matching layer's `KILL_SWITCH_ACK`.
@Tag("system")
class TopologyBVenueStateFeedSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Set<String> STATE_COLUMNS =
            Set.of("instrumentId", "tradingState", "subPhase", "halted", "suspended", "auction");
    private static final Map<String, Integer> INSTRUMENTS = Map.of("AAPL", 1, "MSFT", 2);
    private static final int FIRM = 2;
    private static final int ACCOUNT = 4242;

    @TempDir
    Path work;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private ConfigurableApplicationContext venue;
    private FeedRuntime feed;
    private Thread feedThread;
    private String baseUrl;
    private AdminRestSnapshotSource rest;
    private InMemoryFeedSink sink;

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
    @DisplayName("instrument status and kill switch tables follow the admin rest views")
    void instrumentStatusAndKillSwitchTablesFollowTheAdminRestViews() throws Exception {
        Path root = work.resolve("venue");
        venue = startVenue(root);
        useVenue();
        startFeed(root);

        // --- T-0206: every instrument has a row before any transition ---
        awaitEqual("venue start instrument-status", this::feedStatus, this::restStatus);
        assertThat(feedStatus()).containsOnlyKeys(INSTRUMENTS.keySet());

        // --- instrument transitions ---
        step("/admin/instruments/AAPL/halt");
        step("/admin/instruments/MSFT/suspend");
        step("/admin/instruments/AAPL/resume");
        step("/admin/instruments/MSFT/unsuspend");
        step("/admin/instruments/AAPL/trigger-auction");
        step("/admin/instruments/MSFT/halt");
        step("/admin/instruments/MSFT/resume-auction");
        step("/admin/instruments/AAPL/suspend");
        assertThat(feedStatus().get("AAPL")).containsEntry("tradingState", "SUSPENDED");
        assertThat(feedStatus().get("MSFT")).containsEntry("tradingState", "OPENING_AUCTION");

        // --- kill switches ---
        step("/admin/kill-switch/firm/" + FIRM);
        step("/admin/kill-switch/account/" + ACCOUNT);
        assertThat(feedBlocked()).containsEntry("firms", Set.of(FIRM)).containsEntry("accounts", Set.of(ACCOUNT));
        step("/admin/kill-switch/firm/" + FIRM + "/unblock");
        step("/admin/kill-switch/account/" + ACCOUNT + "/unblock");
        assertThat(sink.rows(KillSwitchProjection.ENTITY)).as("unblock deletes the rows").isEmpty();
    }

    /// T-0206: after a restart the matching layer announces the recovered state, so an instrument
    /// halted before the restart is reported — and gated by the session layer — as HALTED after it,
    /// and the feed's row agrees.
    @Test
    @DisplayName("halted instrument stays halted across a restart in the session cache and the feed")
    void haltedInstrumentStaysHaltedAcrossARestartInTheSessionCacheAndTheFeed() throws Exception {
        Path root = work.resolve("venue");
        venue = startVenue(root);
        useVenue();
        postCommand("/admin/instruments/AAPL/halt");
        assertThat(rest.get("/admin/instruments/AAPL/state").path("tradingState").asString()).isEqualTo("HALTED");
        venue.close();

        venue = startVenue(root);
        useVenue();
        startFeed(root);

        SessionTradingStateCache cache = venue.getBean(SessionTradingStateCache.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (cache.getState(1) != TradingState.HALTED && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        assertThat(cache.getState(1)).as("pre-trade gate after restart").isEqualTo(TradingState.HALTED);
        assertThat(cache.getState(2)).isEqualTo(TradingState.CONTINUOUS);
        awaitEqual("restart instrument-status", this::feedStatus, this::restStatus);
        assertThat(feedStatus().get("AAPL")).containsEntry("tradingState", "HALTED");
    }

    private void useVenue() {
        baseUrl = "http://127.0.0.1" + ":" + venue.getEnvironment().getRequiredProperty("local.server.port");
        rest = new AdminRestSnapshotSource(baseUrl, null, Duration.ofSeconds(5));
    }

    private void startFeed(final Path root) {
        sink = new InMemoryFeedSink();
        feed = VenueFeed.builder(
                        new VenuePaths(root.resolve("commands"), root.resolve("events"),
                                root.resolve("admin-broadcast")),
                        VenueProjections.standard(rest, System::currentTimeMillis))
                .sink(sink)
                .statusIntervalMillis(100L)
                .idleParkNanos(TimeUnit.MILLISECONDS.toNanos(1))
                .build();
        feedThread = new Thread(feed::run, "t0190-feed");
        feedThread.start();
    }

    /// Posts one admin command and checks it succeeded.
    private void postCommand(final String path) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("POST %s: %s", path, response.body()).isEqualTo(200);
    }

    /// Posts one admin command, then waits for both feed tables to match the REST views.
    private void step(final String path) throws Exception {
        postCommand(path);
        awaitEqual(path + " instrument-status", this::feedStatus, this::restStatus);
        awaitEqual(path + " kill-switch", this::feedBlocked, this::restBlocked);
    }

    private static <T> void awaitEqual(final String what, final Supplier<T> feedView, final Supplier<T> restView) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        T expected = restView.get();
        T actual = feedView.get();
        while (!actual.equals(expected) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            expected = restView.get();
            actual = feedView.get();
        }
        assertThat(actual).as("feed vs admin REST after %s", what).isEqualTo(expected);
    }

    private Map<String, Map<String, Object>> restStatus() {
        Map<String, Map<String, Object>> view = new TreeMap<>();
        INSTRUMENTS.keySet().forEach(symbol -> {
            JsonNode state = rest.get("/admin/instruments/" + symbol + "/state");
            Map<String, Object> row = new TreeMap<>();
            row.put("instrumentId", state.path("instrumentId").asLong());
            row.put("tradingState", state.path("tradingState").asString());
            row.put("subPhase", state.path("subPhase").asString());
            row.put("halted", state.path("halted").asBoolean());
            row.put("suspended", state.path("suspended").asBoolean());
            row.put("auction", state.path("auction").asBoolean());
            view.put(symbol, row);
        });
        return view;
    }

    private Map<String, Map<String, Object>> feedStatus() {
        Map<String, Map<String, Object>> view = new TreeMap<>();
        INSTRUMENTS.forEach((symbol, id) -> sink.row(InstrumentStatusProjection.ENTITY, Integer.toString(id))
                .ifPresent(row -> view.put(symbol, stateColumns(row))));
        return view;
    }

    private static Map<String, Object> stateColumns(final FeedRow row) {
        Map<String, Object> columns = new TreeMap<>();
        row.fields().forEach((name, value) -> {
            if (STATE_COLUMNS.contains(name)) {
                columns.put(name, value);
            }
        });
        return columns;
    }

    private Map<String, Set<Integer>> restBlocked() {
        JsonNode blocked = rest.get("/admin/kill-switch/blocked");
        Map<String, Set<Integer>> view = new LinkedHashMap<>();
        for (final String scope : new String[] {"sessions", "firms", "accounts"}) {
            Set<Integer> ids = new TreeSet<>();
            blocked.path(scope).forEach(id -> ids.add(id.asInt()));
            view.put(scope, ids);
        }
        return view;
    }

    /// The feed's blocked targets; an unconfirmed row (no `KILL_SWITCH_ACK` yet) is reported under
    /// `pending` so the views match only once every row is confirmed.
    private Map<String, Set<Integer>> feedBlocked() {
        Map<String, Set<Integer>> view = new LinkedHashMap<>();
        view.put("sessions", new TreeSet<>());
        view.put("firms", new TreeSet<>());
        view.put("accounts", new TreeSet<>());
        sink.rows(KillSwitchProjection.ENTITY).values().forEach(row -> {
            Map<String, Object> fields = row.fields();
            int id = ((Long) fields.get("targetId")).intValue();
            String scope = Boolean.TRUE.equals(fields.get("confirmed"))
                    ? ((String) fields.get("scope")).toLowerCase(Locale.ROOT) + "s" : "pending";
            view.computeIfAbsent(scope, k -> new TreeSet<>()).add(id);
        });
        return view;
    }

    private static ConfigurableApplicationContext startVenue(final Path root) throws Exception {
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
                        "--market.admin.broadcast.log-path=" + root.resolve("admin-broadcast"),
                        "--market.transport.type=SOCKET",
                        "--market.metrics.enabled=false");
    }
}
