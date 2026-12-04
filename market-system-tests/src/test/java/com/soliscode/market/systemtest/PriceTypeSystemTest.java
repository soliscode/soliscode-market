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
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;

import static com.soliscode.market.systemtest.RawFixClient.FIX44;
import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.now;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0482 (Feature 040 §6.4, Rule PT-1): `PriceType (423)` over the wire. AAPL is switched to a price
/// basis of percent of par; an SP2 client buys at a discount, a FIX 4.4 client sells at a percentage,
/// and they trade at the venue's price, which every report shows with no 423. The values the venue
/// does not take, and a type that does not fit the instrument, are refused with their texts.
@Tag("system")
class PriceTypeSystemTest {

    private static final String VENUE = "RCMARKET";
    private static final String SP2 = "SP2CLIENT";
    private static final String OLD = "FIX44CLIENT";
    private static final int AAPL = 1;
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:price-type");

    @TempDir
    Path dir;

    @Test
    @DisplayName("a discount and a percentage trade at the venue's price, and the rest are refused")
    void aDiscountAndAPercentageTradeAtTheVenuesPrice() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port);
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1);
                RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            basis(venue, FieldOverride.set(PriceBasis.PERCENT_OF_PAR));
            sp2.logon("");
            old.logon("");

            // A discount of 1 is 99; a percentage of 99 is 99: they trade at 99.
            sp2.send("D", order("B1", '1', 10, "1") + "423=4|");
            assertThat(sp2.report("B1", '0')).contains("|44=99|").doesNotContain("|423=");
            old.send("D", order("S1", '2', 10, "99") + "423=1|");
            assertThat(old.report("S1", 'F')).contains("|31=99|").contains("|44=99|").doesNotContain("|423=");
            assertThat(sp2.report("B1", 'F')).contains("|31=99|").contains("|39=2|");

            // A premium of 2 is 102, and a replace's own discount applies to its price alone.
            old.send("D", order("B2", '1', 5, "2") + "423=5|");
            assertThat(old.report("B2", '0')).contains("|44=102|");
            old.send("G", "11=B3|41=B2|55=AAPL|54=1|21=1|60=" + now() + "|40=2|38=5|44=3|423=4|");
            assertThat(old.report("B3", '5')).contains("|44=97|");

            // The same on SP2: a replace's own discount applies to its price.
            sp2.send("D", order("B4", '1', 5, "2") + "423=4|");
            assertThat(sp2.report("B4", '0')).contains("|44=98|");
            sp2.send("G", "11=B5|41=B4|55=AAPL|54=1|60=" + now() + "|40=2|38=5|44=3|59=0|423=4|");
            assertThat(sp2.report("B5", '5')).contains("|44=97|").doesNotContain("|423=");

            // Refused, on both versions, with the order book unchanged.
            refused(sp2, "R1", order("R1", '1', 10, "1") + "423=9|", "11", "Unsupported PriceType (423) value 9");
            refused(sp2, "R2", order("R2", '1', 10, "1") + "423=17|", "11",
                    "Unsupported PriceType (423) value 17");
            refused(old, "R3", order("R3", '1', 10, "99") + "423=2|", "11",
                    "PriceType (423) 2 does not apply to AAPL, priced as a percentage of par");
            refused(sp2, "R4", order("R4", '1', 10, "1") + "423=|", "99", "Invalid PriceType (423)");
            refused(old, "R5", order("R5", '1', 10, "1") + "423=x|", "11", "Invalid PriceType (423)");
            refused(sp2, "R6", order("R6", '1', 10, "120") + "423=4|", "0", "Discount 120 gives a price of -20");

            // Back to per unit: a percentage no longer fits AAPL.
            basis(venue, FieldOverride.clear());
            refused(sp2, "R7", order("R7", '1', 10, "99") + "423=1|", "11",
                    "PriceType (423) 1 does not apply to AAPL, priced per unit");
            sp2.send("D", order("B8", '1', 1, "99") + "423=2|");
            assertThat(sp2.report("B8", '0')).contains("|44=99|");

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

    private static void basis(final ConfigurableApplicationContext venue, final FieldOverride<PriceBasis> basis)
            throws Exception {
        venue.getBean(InstrumentService.class).updateInstrument(AAPL, new InstrumentUpdate(
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                basis, FieldOverride.keep()), ADMIN, "price type test").get(5, TimeUnit.SECONDS);
    }

    private static String order(final String clOrdId, final char side, final int quantity, final String price) {
        return "11=" + clOrdId + "|55=AAPL|54=" + side + "|21=1|60=" + now() + "|38=" + quantity + "|40=2|44="
                + price + "|59=0|";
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
