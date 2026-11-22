/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

/// T-0341: market data knows every instrument, whatever its id. A symbol was looked up by
/// scanning ids 0 to 999, so on the simulator's venue of 3,435 instruments every one from id
/// 1,000 was refused as unknown. Here the venue has 1,200 instruments (ids 1 to 1,200), given on
/// the command line, and a subscription to one above 1,000 gets its snapshot.
@Tag("system")
class MarketDataManyInstrumentsSystemTest {

    private static final int INSTRUMENTS = 1_200;
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String MD_COMP_ID = "MDMANY1";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    @DisplayName("an instrument with an id above 1000 is served")
    void anInstrumentWithAnIdAbove1000IsServed() throws Exception {
        Path dir = Files.createTempDirectory("md-many-");
        int mdPort = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(SharedPortAllocator.allocate(), mdPort, dir);
        MarketDataTestClient client = null;
        try {
            venue.getBean(MarketStateManager.class).open();
            client = new MarketDataTestClient("localhost", mdPort, MD_COMP_ID, ACCEPTOR_COMP_ID);
            client.start();

            // SYM1150 is instrument 1,151; SYM5, instrument 6, was always served.
            client.subscribe("SYM1150");
            client.subscribe("SYM5");

            client.awaitSnapshot("SYM1150", TIMEOUT);
            client.awaitSnapshot("SYM5", TIMEOUT);
        } finally {
            if (client != null) {
                client.stop();
            }
            venue.close();
        }
    }

    private static ConfigurableApplicationContext startVenue(final int oePort, final int mdPort, final Path dir) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + mdPort,
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.eod.output-dir=" + dir.resolve("eod"),
                "--market.persistence.enabled=true",
                "--market.artio.market-data.sole-library=true"));
        for (int i = 0; i < INSTRUMENTS; i++) {
            String p = "--market.instruments[" + i + "].";
            args.addAll(List.of(p + "id=" + (i + 1), p + "symbol=SYM" + i, p + "tick=0.01",
                    p + "lowest-price=0.0001", p + "highest-price=10000", p + "min-qty=1", p + "max-qty=1000000",
                    p + "lot-size=1", p + "shard=0"));
        }
        String s = "--market.sessions.list[0].";
        args.addAll(List.of(s + "target-comp-id=" + MD_COMP_ID, s + "heartbeat-interval=30",
                s + "cancel-on-disconnect=false", s + "session-type=MARKET_DATA"));
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
