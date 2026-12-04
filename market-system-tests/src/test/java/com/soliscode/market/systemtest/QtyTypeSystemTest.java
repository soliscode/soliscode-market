/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;

import static com.soliscode.market.systemtest.RawFixClient.FIX44;
import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.now;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0483 (Feature 040 §6.5, Rule QT-1): `QtyType (854)` and `ContractMultiplier (231)` over the wire.
/// At AAPL's default multiplier of 1 an SP2 client buys in units and a FIX 4.4 client sells in contracts,
/// and they trade with the quantities as sent, which every report shows with no 854. With AAPL's
/// multiplier set to 50, contracts and a matching 231 trade, and units, a 231 of another size, 2 and the
/// unreadable values are refused with their texts.
@Tag("system")
class QtyTypeSystemTest {

    private static final String VENUE = "RCMARKET";
    private static final String SP2 = "SP2CLIENT";
    private static final String OLD = "FIX44CLIENT";
    private static final int AAPL = 1;
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:qty-type");

    @TempDir
    Path dir;

    @Test
    @DisplayName("units at multiplier 1 and contracts trade as sent, and the rest are refused")
    void unitsAndContractsTradeAsSent() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1);
                RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            sp2.logon("");
            old.logon("");

            // Multiplier 1: 10 units bought on SP2 trade with 10 contracts sold on FIX 4.4.
            sp2.send("D", order("B1", '1', 10) + "854=0|");
            assertThat(sp2.report("B1", '0')).contains("|38=10|").doesNotContain("|854=");
            old.send("D", order("S1", '2', 10) + "854=1|231=1|");
            assertThat(old.report("S1", 'F')).contains("|32=10|").contains("|38=10|").doesNotContain("|854=");
            assertThat(sp2.report("B1", 'F')).contains("|32=10|").contains("|39=2|");
            refused(sp2, "R1", order("R1", '1', 10) + "854=2|", "11", "Unsupported QtyType (854) value 2");
            refused(old, "R2", order("R2", '1', 10) + "854=2|", "11", "Unsupported QtyType (854) value 2");

            // Multiplier 50: contracts, with or without a matching 231, trade; units and other sizes do not.
            multiplier(venue, FieldOverride.set(50L));
            sp2.send("D", order("B3", '1', 4) + "854=1|231=50|");
            assertThat(sp2.report("B3", '0')).contains("|38=4|");
            old.send("D", order("S3", '2', 4) + "231=50.0|");
            assertThat(old.report("S3", 'F')).contains("|32=4|");
            refused(sp2, "R3", order("R3", '1', 200) + "854=0|", "11", "QtyType (854) 0 does not apply to AAPL, "
                    + "whose contract multiplier is 50; send 1 and the quantity in contracts");
            refused(old, "R4", order("R4", '1', 200) + "854=0|", "11", "QtyType (854) 0 does not apply to AAPL, "
                    + "whose contract multiplier is 50; send 1 and the quantity in contracts");
            refused(sp2, "R5", order("R5", '1', 4) + "854=1|231=100|", "11",
                    "ContractMultiplier (231) 100 does not match AAPL's contract multiplier 50");
            refused(old, "R6", order("R6", '1', 4) + "231=1|", "11",
                    "ContractMultiplier (231) 1 does not match AAPL's contract multiplier 50");
            refused(old, "R7", order("R7", '1', 4) + "854=x|", "11", "Invalid QtyType (854)");
            refused(sp2, "R8", order("R8", '1', 4) + "854=|", "99", "Invalid QtyType (854)");

            // A replace in units at multiplier 50 is refused, and the order stays as it was.
            sp2.send("D", order("B9", '1', 4) + "854=1|");
            assertThat(sp2.report("B9", '0')).contains("|38=4|");
            sp2.send("G", "11=B9R|41=B9|55=AAPL|54=1|60=" + now() + "|40=2|38=200|44=150|59=0|854=0|");
            assertThat(sp2.await(m -> m.contains("|35=9|") && m.contains("|11=B9R|"), "the cancel reject"))
                    .contains("|102=99|")
                    .contains("|58=QtyType (854) 0 does not apply to AAPL");

            // SP2 replaces with a 231: another size is refused and leaves the order live at 4; the same size,
            // with and without 854, replaces it.
            sp2.send("G", "11=B9S|41=B9|55=AAPL|54=1|60=" + now() + "|40=2|38=3|44=150|59=0|231=100|");
            assertThat(sp2.await(m -> m.contains("|35=9|") && m.contains("|11=B9S|"), "the cancel reject"))
                    .contains("|102=99|")
                    .contains("|58=ContractMultiplier (231) 100 does not match AAPL's contract multiplier 50|");
            sp2.send("G", "11=B9T|41=B9|55=AAPL|54=1|60=" + now() + "|40=2|38=3|44=150|59=0|854=1|231=50|");
            assertThat(sp2.report("B9T", '5')).contains("|38=3|").contains("|41=B9|");
            sp2.send("G", "11=B9U|41=B9T|55=AAPL|54=1|60=" + now() + "|40=2|38=2|44=150|59=0|231=50.0|");
            assertThat(sp2.report("B9U", '5')).contains("|38=2|");

            assertThat(sp2.sp2Problems()).isEmpty();
            assertThat(old.received()).allMatch(m -> m.startsWith("8=FIX.4.4|") && !m.contains("|1128="));
        }
    }

    private static void refused(final RawFixClient client, final String clOrdId, final String order,
            final String reason, final String text) throws Exception {
        client.send("D", order);
        assertThat(client.report(clOrdId, '8')).contains("|39=8|").contains("|103=" + reason + "|")
                .contains("|58=" + text + "|");
    }

    private static void multiplier(final ConfigurableApplicationContext venue, final FieldOverride<Long> multiplier)
            throws Exception {
        venue.getBean(InstrumentService.class).updateInstrument(AAPL, new InstrumentUpdate(
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), multiplier), ADMIN, "qty type test").get(5, TimeUnit.SECONDS);
    }

    private static String order(final String clOrdId, final char side, final int quantity) {
        return "11=" + clOrdId + "|55=AAPL|54=" + side + "|21=1|60=" + now() + "|38=" + quantity + "|40=2|44=150|59=0|";
    }

    private ConfigurableApplicationContext start(final int port) {
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.enabled=true",
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.oe-fix.dialects." + SP2 + "=fix.5.0sp2.oe.standard"));
        String[] clients = {SP2, OLD};
        for (int i = 0; i < clients.length; i++) {
            String firm = "--market.firms[" + i + "].";
            args.addAll(List.of(firm + "name=Firm " + i, firm + "id=" + (i + 1), firm + "smp-enabled=false",
                    firm + "sessions[0].target-comp-id=" + clients[i],
                    firm + "sessions[0].heartbeat-interval=30",
                    firm + "sessions[0].cancel-on-disconnect=false",
                    firm + "sessions[0].allowed-instruments=*"));
        }
        return new SpringApplicationBuilder(MarketApplication.class).bannerMode(Banner.Mode.OFF)
                .profiles("restart-test").web(WebApplicationType.NONE).run(args.toArray(new String[0]));
    }
}
