/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;

import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.type;
import static com.soliscode.market.systemtest.RawFixClient.value;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0182 (Feature 040 §6.2): RFQ over FIX 5.0 SP2, in both directions. The requests have fields only
/// SP2 has, and every application message either client gets is checked against the SP2 dictionary.
@Tag("system")
class Fix50Sp2RfqSystemTest {

    private static final String VENUE = "RCMARKET";
    private static final String DIALECT = "fix.5.0sp2.oe.standard";

    @TempDir
    Path dir;

    @Test
    @DisplayName("RFQ's messages are SP2's: a trade, a pass each way, a refusal, a status, and a list with a pass")
    void rfqOverSp2() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient requester = new RawFixClient(port, FIXT, "ASKER", VENUE, 1);
                RawFixClient dealer = new RawFixClient(port, FIXT, "DEALER", VENUE, 1)) {
            assertThat(venue.isActive()).isTrue();
            dealer.logon("");
            requester.logon("");
            LockSupport.parkNanos(1_000_000_000L); // the RFQ engine hears of the dealer's logon

            // A trade, with a dealer named by a Parties entry that has an SP2-only field.
            String named = "453=1|448=2|447=D|452=35|2376=24|";
            requester.hit("HIT1", requester.requestQuote(dealer, "Q1", "11", named));
            assertThat(requester.report("HIT1", 'F')).contains("|31=11|").contains("|32=100|");
            dealer.report("D-Q1", 'F');

            // The requester passes: its dealer is told with an AJ.
            String quote = requester.requestQuote(dealer, "Q2", "12", "");
            requester.send("AJ", "693=PASS2|117=" + quote + "|694=6|55=AAPL|");
            assertThat(dealer.await(m -> type(m).equals("AJ"), "the pass")).contains("|117=D-Q2|").contains("|694=6|");

            // The dealer passes, and the requester is told. A status, and a refusal.
            requester.send("R", "131=Q3|146=1|55=AAPL|54=1|38=100|");
            String third = value(requester.await(m -> type(m).equals("AI") && value(m, 131).equals("Q3"), "Q3"), 117);
            dealer.await(m -> type(m).equals("R") && value(m, 131).equals(third), "Q3's invitation");
            requester.send("a", "649=ST1|117=" + third + "|55=AAPL|");
            requester.await(m -> type(m).equals("AI") && value(m, 649).equals("ST1"), "the status");
            dealer.send("AG", "131=" + third + "|658=10|146=1|55=AAPL|1227=X|");
            requester.await(m -> value(m, 131).equals("Q3") && !value(m, 649).equals("ST1")
                    && !value(m, 297).equals("0"), "the end of Q3");
            requester.send("R", "131=Q4|146=1|55=NOSUCH|54=1|38=100|");
            assertThat(requester.await(m -> type(m).equals("AG"), "the refusal")).contains("|131=Q4|")
                    .contains("|658=1|");

            // A list whose entries have SP2-only fields: both lines are invited, and the pass is for one.
            requester.send("R", "131=L1|146=2|55=AAPL|1227=X|54=1|38=100|55=MSFT|2891=U|54=2|38=200|");
            String list = dealer.await(m -> type(m).equals("R") && value(m, 146).equals("2"), "the list");
            assertThat(list).containsSubsequence("|55=AAPL|", "|38=100|", "|55=MSFT|", "|38=200|");
            dealer.send("AG", "131=" + value(list, 131) + "|658=10|146=1|55=MSFT|2891=U|");
            requester.await(m -> ended(m, "MSFT"), "the end of the line passed on");
            assertThat(requester.application()).as("the other line is still open").noneMatch(m -> ended(m, "AAPL"));

            requester.settle();
            dealer.settle();
            assertThat(requester.sp2Problems()).isEmpty();
            assertThat(dealer.sp2Problems()).isEmpty();
            assertThat(dealer.application()).as("nothing the dealer sent was refused").noneMatch(
                    m -> type(m).equals("j"));
            assertThat(requester.application()).noneMatch(m -> type(m).equals("j"));
            Set<String> seen = new TreeSet<>();
            requester.application().forEach(m -> seen.add(type(m)));
            dealer.application().forEach(m -> seen.add(type(m)));
            assertThat(seen).contains("R", "S", "AI", "AJ", "AG", "8");
        }
    }

    /// Whether a message says that a line of the list has ended.
    private static boolean ended(final String message, final String symbol) {
        return type(message).equals("AI") && value(message, 131).equals("L1") && value(message, 55).equals(symbol)
                && !value(message, 297).equals("0");
    }

    private ConfigurableApplicationContext start(final int port) {
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.enabled=true",
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.eod.output-dir=" + dir.resolve("eod"),
                "--market.rfq.list.invitation=WHOLE_LIST",
                "--market.rfq.list.max-lines=10",
                "--market.oe-fix.default-dialect=" + DIALECT));
        String[] clients = {"ASKER", "DEALER"};
        for (int i = 0; i < clients.length; i++) {
            String firm = "--market.firms[" + i + "].";
            args.addAll(List.of(firm + "name=Firm " + i, firm + "id=" + (i + 1), firm + "smp-enabled=false",
                    firm + "sessions[0].target-comp-id=" + clients[i],
                    firm + "sessions[0].heartbeat-interval=30",
                    firm + "sessions[0].cancel-on-disconnect=false",
                    firm + "sessions[0].allowed-instruments=*"));
        }
        ConfigurableApplicationContext venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF).profiles("restart-test", "restart-test-rfq")
                .web(WebApplicationType.NONE).run(args.toArray(new String[0]));
        venue.getBean(MarketStateManager.class).open();
        return venue;
    }
}
