/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.audit.AdminAuditProjection;
import com.soliscode.market.eventfeed.kafka.EmbeddedKafkaBroker;
import com.soliscode.market.eventfeed.kafka.EventFeedProperties;
import com.soliscode.market.eventfeed.kafka.EventFeedService;
import com.soliscode.market.eventfeed.kafka.FeedTopics;
import com.soliscode.market.eventfeed.market.TradeStatsProjection;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import tools.jackson.databind.JsonNode;

import static com.soliscode.market.systemtest.KafkaFeedTestSupport.TIMEOUT;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.await;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.dedupedEvents;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.readAll;
import static com.soliscode.market.systemtest.KafkaFeedTestSupport.referenceEvents;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0192: the event topics — `trades` and `admin-audit` — against a live Topology B venue and an
/// embedded broker, with the feed restarted from its checkpoint mid-stream.
///
/// Trades, a bust and a correction run on AAPL, and admin mutations are issued through the admin
/// router (halt, resume, kill switch and release, bust, correct — each with a principal and a
/// reason) and the typed config service. Deduplicated on `eventId` (T-0524) / `auditSeq`, each topic must
/// hold exactly the records of an uninterrupted in-memory run over the same logs: none lost across
/// the restart, none extra.
@Tag("system")
class TopologyBKafkaEventTopicsSystemTest {

    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int AAPL = 1;
    private static final int UNUSED_ACCOUNT = 9_901;
    private static final Principal ALICE = new Principal("alice", Set.of("VENUE_OPERATOR"), "test");

    @TempDir
    Path tempDir;

    private Path work;
    private EmbeddedKafkaBroker broker;
    private ConfigurableApplicationContext venue;
    private ArtioFixTestClient orders;
    private final List<EventFeedService> feeds = new ArrayList<>();
    private long correlation;

    @BeforeEach
    void freshState() throws Exception {
        work = Files.createTempDirectory(tempDir, "test");
        feeds.clear();
    }

    @AfterEach
    void stopAll() {
        for (final EventFeedService feed : feeds) {
            feed.close();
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
    @DisplayName("trades and admin audit are complete and exactly once per key across a feed restart")
    void tradesAndAdminAuditAreCompleteAndExactlyOncePerKeyAcrossAFeedRestart() throws Exception {
        broker = EmbeddedKafkaBroker.start(work.resolve("broker"));
        Path root = work.resolve("venue");
        Path adminBroadcast = root.resolve("admin-broadcast");
        venue = KafkaFeedTestSupport.startVenue(root, adminBroadcast);
        venue.getBean(MarketStateManager.class).open();
        String aeron = venue.getBean(MediaDriver.class).aeronDirectoryName();
        int oePort = venue.getEnvironment().getRequiredProperty("market.order-entry.port", Integer.class);
        orders = PooledArtioClientSupport.startOeClient("localhost", oePort, "ARTIOKFPOOLOE", "TBKAFKAE", aeron,
                OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, venue);
        VenuePaths paths = new VenuePaths(root.resolve("commands"), root.resolve("events"), adminBroadcast);
        AdminCommandRouter router = venue.getBean(AdminCommandRouter.class);
        FeedTopics topics = new FeedTopics("market", "EVENTS");
        Path checkpoint = work.resolve("events.checkpoint");

        EventFeedService first = startFeed(paths, checkpoint);
        long bustFill = trade(100);
        long correctFill = trade(101);
        admin(router, AdminCommandType.HALT_INSTRUMENT, "news pending", c -> c.withInstrumentId(AAPL));
        admin(router, AdminCommandType.RESUME_INSTRUMENT, "news out", c -> c.withInstrumentId(AAPL));
        await("the first feed to publish the trades", () -> dedupedEvents(broker.bootstrapServers(),
                topics.events(TradeStatsProjection.TRADES), "eventId").size() >= 4);

        first.close();
        feeds.remove(first);
        // While the feed is down: a bust, a correction, a kill switch and its release, a config change.
        admin(router, AdminCommandType.BUST_TRADE, "erroneous print", c -> c.withFillId(bustFill));
        admin(router, AdminCommandType.CORRECT_TRADE, "wrong price", c -> c.withFillId(correctFill)
                .withCorrectedPrice(99L * PriceScale.UNIT).withCorrectedQty(5));
        admin(router, AdminCommandType.KILL_SWITCH_ACCOUNT, "runaway algo", c -> c.withAccountId(UNUSED_ACCOUNT));
        admin(router, AdminCommandType.UNBLOCK_TARGET, "algo fixed", c -> c.withAccountId(UNUSED_ACCOUNT)
                .withParameter(KillSwitchScope.ACCOUNT.wireValue()));
        SystemConfigService config = venue.getBean(SystemConfigService.class);
        config.reset(config.catalog().all().iterator().next(), ALICE, "back to baseline for the open")
                .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);

        startFeed(paths, checkpoint);
        trade(102); // after the restart

        Map<String, JsonNode> trades = referenceEvents(paths, TradeStatsProjection.TRADES, "eventId");
        Map<String, JsonNode> audit = referenceEvents(paths, AdminAuditProjection.STREAM, "auditSeq");
        assertThat(trades.values()).extracting(r -> r.get("execType").asString())
                .contains("FILL", "BUST_CANCEL", "BUST_CORRECT");
        assertThat(trades).hasSize(10); // 3 trades × 2 sides, then a bust and a correction × 2 sides
        await("the trades topic to hold every trade report exactly once per eventId", () -> trades.equals(
                dedupedEvents(broker.bootstrapServers(), topics.events(TradeStatsProjection.TRADES), "eventId")));
        await("the admin-audit topic to hold every admin mutation exactly once per auditSeq", () -> audit.equals(
                dedupedEvents(broker.bootstrapServers(), topics.events(AdminAuditProjection.STREAM), "auditSeq")));

        assertAudited(audit, "HALT_INSTRUMENT", "instrument:" + AAPL, "news pending");
        assertAudited(audit, "RESUME_INSTRUMENT", "instrument:" + AAPL, "news out");
        assertAudited(audit, "BUST_TRADE", "fill:" + bustFill, "erroneous print");
        assertAudited(audit, "CORRECT_TRADE", "fill:" + correctFill, "wrong price");
        assertAudited(audit, "KILL_SWITCH_ACCOUNT", "account:" + UNUSED_ACCOUNT, "runaway algo");
        assertAudited(audit, "UNBLOCK_TARGET", "account:" + UNUSED_ACCOUNT, "algo fixed");
        assertThat(audit.values()).anySatisfy(r -> {
            assertThat(r.get("action").asString()).isEqualTo("RESET_CONFIG_TYPED");
            assertThat(r.get("principal").asString()).isEqualTo("alice");
            assertThat(r.get("reason").asString()).isEqualTo("back to baseline for the open");
            assertThat(r.get("target").asString()).startsWith("config:");
        });
        assertThat(readAll(broker.bootstrapServers(), topics.events(TradeStatsProjection.TRADES)))
                .as("records are keyed by instrumentId").allMatch(r -> r.key().equals(Integer.toString(AAPL)));
    }

    // ------------------------------------------------------------------

    private static void assertAudited(final Map<String, JsonNode> audit, final String command, final String target,
            final String reason) {
        assertThat(audit.values()).as("audit record of %s", command).anySatisfy(r -> {
            assertThat(r.get("action").asString()).isEqualTo("ADMIN_AUDIT");
            assertThat(r.get("command").asString()).isEqualTo(command);
            assertThat(r.get("target").asString()).isEqualTo(target);
            assertThat(r.get("principal").asString()).isEqualTo("alice");
            assertThat(r.get("roles").asString()).isEqualTo("VENUE_OPERATOR");
            assertThat(r.get("reason").asString()).isEqualTo(reason);
        });
    }

    private void admin(final AdminCommandRouter router, final AdminCommandType type, final String reason,
            final UnaryOperator<SimpleAdminCommand> target) {
        router.route(target.apply(new SimpleAdminCommand().withCommandType(type.wireValue())
                .withInstrumentId(-1).withCorrelationId(++correlation).withPrincipal(ALICE).withReason(reason)),
                "test");
    }

    private EventFeedService startFeed(final VenuePaths paths, final Path checkpoint) {
        EventFeedService feed = new EventFeedService(new EventFeedProperties("EVENTS", "market",
                broker.bootstrapServers(), paths.commandLogDir().toString(), paths.eventLogDir().toString(),
                paths.adminBroadcastDir().toString(), null, checkpoint.toString(), null, null, 2_000L, "SBE",
                0, (short) 0, 0L, 5L, 2_000L, 10_000L, 100L, 100L, Map.of()));
        feeds.add(feed);
        feed.start();
        return feed;
    }

    /// One trade of 5 at `price`; returns its fill id (TradeReportID).
    private long trade(final long price) {
        rest('1', price, 5);
        String sell = send('2', price, 5);
        FixView fill = orders.awaitExecReportWithType(sell, 'F', TIMEOUT);
        return Long.parseLong(fill.getString(FixTags.TRADE_REPORT_ID));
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
}
