/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.artiogen.builder.SecurityListRequestEncoder;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0343 over the FIX wire: on a venue of more than 1,000 instruments, each with reference data,
/// a SecurityList request for every instrument is answered on the order-entry and the market-data
/// ports, in fragments that each fit Artio's session buffer (TotNoRelatedSym 393 and LastFragment
/// 893), and together hold every instrument once. Before T-0343 the answer was one message of
/// about 90 KB: Artio's encode threw, and on the market-data port it stopped the library poller.
/// Afterwards the venue still serves market data.
///
/// Boots its own Topology A venue with the instruments in a generated settings file.
@Tag("system")
class LargeSecurityListSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String VENUE = "MARKET";
    /// AAPL and MSFT, as topology-a defines them, then the generated ones.
    private static final int GENERATED = 1_200;
    private static final int TOTAL = GENERATED + 2;
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final Pattern SYMBOL = Pattern.compile("\\|55=([^|]+)\\|");

    private static ConfigurableApplicationContext venue;
    private static ArtioFixTestClient orderEntry;
    private static ArtioMarketDataTestClient marketData;

    @BeforeAll
    static void startVenueWithManyInstruments() throws Exception {
        Path settings = instrumentsFile();
        int oePort = SharedPortAllocator.allocate();
        int mdPort = SharedPortAllocator.allocate();
        int dcPort = SharedPortAllocator.allocate();
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a")
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.config.additional-location=file:" + settings,
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.drop-copy.port=" + dcPort,
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("large-list-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false");
        venue.getBean(MarketStateManager.class).open();
        String aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
        orderEntry = new ArtioFixTestClient("localhost", oePort, "ARTIOCLIENT1", VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        orderEntry.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        orderEntry.start();
        ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT1", TIMEOUT);
        marketData = PooledArtioClientSupport.startMdClient("localhost", mdPort, "LARGELISTMD", VENUE,
                aeronDirectory, venue);
    }

    @AfterAll
    static void stopVenue() {
        if (marketData != null) {
            marketData.stop();
        }
        if (orderEntry != null) {
            orderEntry.stop();
        }
        if (venue != null) {
            venue.close();
            venue = null;
        }
    }

    @Test
    @DisplayName("the order entry port answers with every instrument in fragments")
    void theOrderEntryPortAnswersWithEveryInstrumentInFragments() {
        String reqId = "OELIST-" + uniqueId();
        orderEntry.send(listAll(reqId));

        assertEveryInstrument(collect(reqId, orderEntry::capturedMessages));
    }

    @Test
    @DisplayName("the market data port answers with every instrument in fragments and still serves market data")
    void theMarketDataPortAnswersWithEveryInstrumentInFragmentsAndStillServesMarketData() {
        String reqId = "MDLIST-" + uniqueId();
        marketData.send(listAll(reqId));

        assertEveryInstrument(collect(reqId, marketData::capturedMessages));

        marketData.subscribe("SYM1000");
        FixView snapshot = marketData.awaitSnapshot("SYM1000", TIMEOUT);
        assertThat(raw(snapshot)).as("market data is still served").contains("|55=SYM1000|");
    }

    private static void assertEveryInstrument(final List<String> fragments) {
        assertThat(fragments).as("more than one fragment").hasSizeGreaterThan(1);
        List<String> symbols = new ArrayList<>();
        Set<String> responseIds = new HashSet<>();
        for (int i = 0; i < fragments.size(); i++) {
            String y = fragments.get(i);
            assertThat(y.length()).as("fragment %d fits Artio's session buffer", i).isLessThan(16 * 1024);
            assertThat(y).contains("|560=0|").contains("|393=" + TOTAL + "|")
                    .contains(i + 1 < fragments.size() ? "|893=N|" : "|893=Y|");
            responseIds.add(field(y, "322"));
            Matcher m = SYMBOL.matcher(y);
            int count = 0;
            while (m.find()) {
                symbols.add(m.group(1));
                count++;
            }
            assertThat(field(y, "146")).isEqualTo(Integer.toString(count));
        }
        assertThat(responseIds).as("one response").hasSize(1);
        assertThat(symbols).hasSize(TOTAL).doesNotHaveDuplicates().contains("AAPL", "MSFT", "SYM1", "SYM1200");
        assertThat(fragments.get(fragments.size() - 1)).contains("|55=SYM1200|48=SYM1200.X|22=5|");
    }

    /// The request's SecurityList fragments, in arrival order, through the one with LastFragment=Y.
    private static List<String> collect(final String reqId, final Supplier<List<FixView>> captured) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        List<String> fragments = new ArrayList<>();
        while (System.nanoTime() < deadline) {
            fragments.clear();
            for (final FixView m : captured.get()) {
                if ("y".equals(m.msgType())) {
                    String y = raw(m);
                    if (y.contains("|320=" + reqId + "|")) {
                        fragments.add(y);
                    }
                }
            }
            if (!fragments.isEmpty() && fragments.get(fragments.size() - 1).contains("|893=Y|")) {
                return fragments;
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        throw new AssertionError("no complete SecurityList for " + reqId + ": " + fragments.size() + " fragments");
    }

    private static SecurityListRequestEncoder listAll(final String reqId) {
        SecurityListRequestEncoder request = new SecurityListRequestEncoder();
        request.securityReqID(reqId);
        request.securityListRequestType(4);
        return request;
    }

    /// A settings file of AAPL and MSFT (as topology-a defines them: a later list replaces an
    /// earlier one) and [#GENERATED] more, each with a RIC and reference data.
    private static Path instrumentsFile() throws IOException {
        StringBuilder yaml = new StringBuilder(256 * GENERATED).append("market:\n  instruments:\n");
        instrument(yaml, 1, "AAPL", false);
        instrument(yaml, 2, "MSFT", false);
        for (int i = 1; i <= GENERATED; i++) {
            instrument(yaml, i + 2, "SYM" + i, true);
        }
        Path file = Files.createTempFile("large-security-list-", ".yml");
        Files.writeString(file, yaml, StandardCharsets.UTF_8);
        file.toFile().deleteOnExit();
        return file;
    }

    private static void instrument(final StringBuilder yaml, final int id, final String symbol,
            final boolean reference) {
        yaml.append("    - id: ").append(id).append('\n')
                .append("      symbol: ").append(symbol).append('\n')
                .append("      tick: \"0.01\"\n")
                .append("      lowest-price: \"0.0001\"\n")
                .append("      highest-price: \"1000\"\n")
                .append("      min-qty: 1\n")
                .append("      max-qty: 10000000\n")
                .append("      lot-size: 1\n")
                .append("      shard: 0\n");
        if (reference) {
            yaml.append("      reference:\n")
                    .append("        security-type: CS\n")
                    .append("        security-id: \"").append(symbol).append(".X\"\n")
                    .append("        security-id-source: RIC\n")
                    .append("        currency: USD\n");
        }
    }

    private static String field(final String fix, final String tag) {
        Matcher m = Pattern.compile("\\|" + tag + "=([^|]*)\\|").matcher(fix);
        assertThat(m.find()).as("tag %s in %s", tag, fix.substring(0, Math.min(200, fix.length()))).isTrue();
        return m.group(1);
    }

    private static String raw(final FixView view) {
        return view instanceof ArtioFixView artio
                ? new String(artio.bytes(), StandardCharsets.US_ASCII).replace('\u0001', '|') : view.toString();
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
