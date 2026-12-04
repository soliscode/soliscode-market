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

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.test.SharedPortAllocator;

import static com.soliscode.market.systemtest.RawFixClient.FIX44;
import static com.soliscode.market.systemtest.RawFixClient.FIXT;
import static com.soliscode.market.systemtest.RawFixClient.now;
import static com.soliscode.market.systemtest.RawFixClient.type;
import static com.soliscode.market.systemtest.RawFixClient.value;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0376 (Feature 027 Rules TX-1 to TX-7): the FIX throttle extension over the wire, for the "System"
/// rows AC-RL-68, AC-RL-69 and AC-RL-75. One participant is mapped to the FIX 5.0 SP2 dialect, whose
/// sessions use the extension; one is on FIX 4.4, where the same settings change nothing.
@Tag("system")
class Fix50Sp2ThrottleExtensionSystemTest {

    private static final String VENUE = "RCMARKET";
    private static final String SP2 = "SP2CLIENT";
    private static final String OLD = "FIX44CLIENT";
    private static final String DIALECT = "fix.5.0sp2.oe.standard";
    private static final Principal ADMIN = new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:throttle");

    @TempDir
    Path dir;

    @Test
    @DisplayName("AC-RL-68, AC-RL-75: the limits follow the Logon; throttled orders are 35=j 380=8, the one that "
            + "disconnects 380=9, then the Logout; FIX 4.4 is not affected")
    void theLimitsAtLogonAndTheRejects() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port, "--market.rate-limit.session.capacity=2",
                "--market.rate-limit.session.refill-per-second=1", "--market.rate-limit.session.action=REJECT",
                "--market.rate-limit.session.disconnect.enabled=true",
                "--market.rate-limit.session.disconnect.max-throttled=1",
                "--market.rate-limit.session.disconnect.window-seconds=10");
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1);
                RawFixClient old = new RawFixClient(port, FIX44, OLD, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            sp2.logon("");
            old.logon("");

            String limits = sp2.await(m -> type(m).equals("CB"), "the limits after the Logon");
            assertThat(limits).contains("|926=1|", "|1610=1|", "|1612=0|", "|1613=1|", "|1614=1|", "|1615=0|",
                    "|1611=2|", "|1619=D|", "|58=Burst capacity 2. Disconnect after 1 throttled messages in 10 s.|");

            sp2.send("D", order("T1"));
            sp2.send("D", order("T2"));
            sp2.report("T1", '0');
            sp2.report("T2", '0');
            int t3 = sp2.nextSeqNum();
            sp2.send("D", order("T3"));
            sp2.send("D", order("T4"));
            String overLimit = sp2.await(m -> type(m).equals("j") && value(m, 379).equals("T3"), "T3's reject");
            assertThat(overLimit).contains("|45=" + t3 + "|", "|372=D|", "|380=8|",
                    "|58=Rate limit exceeded: session message rate|");
            String last = sp2.await(m -> type(m).equals("j") && value(m, 379).equals("T4"), "T4's reject");
            assertThat(last).contains("|380=9|", "; session will be disconnected|");
            assertThat(value(last, 45)).as("RefSeqNum").isEqualTo(String.valueOf(t3 + 1));
            sp2.await(m -> type(m).equals("5"), "the Logout");
            assertThat(sp2.application()).noneMatch(m -> value(m, 11).equals("T3") || value(m, 11).equals("T4"));

            old.settle();
            assertThat(old.application()).as("FIX 4.4 has no extension").noneMatch(m -> type(m).equals("CB"));
            assertThat(sp2.sp2Problems()).isEmpty();
        }
    }

    @Test
    @DisplayName("AC-RL-69: without notify-on-logon nothing follows the Logon; a UserRequest gets the limits; a "
            + "runtime change is announced, and switching the throttle off announces that no throttle applies")
    void aUserRequestAndARuntimeChange() throws Exception {
        int port = SharedPortAllocator.allocate();
        try (ConfigurableApplicationContext venue = start(port, "--market.rate-limit.session.capacity=50",
                "--market.rate-limit.session.refill-per-second=10",
                "--market.rate-limit.session.extension.notify-on-logon=false");
                RawFixClient sp2 = new RawFixClient(port, FIXT, SP2, VENUE, 1)) {
            venue.getBean(MarketStateManager.class).open();
            sp2.logon("");
            sp2.settle();
            assertThat(sp2.application()).noneMatch(m -> type(m).equals("CB"));

            sp2.send("BE", "923=U1|924=5|553=" + SP2 + "|");
            sp2.send("BE", "923=U2|924=5|553=SOMEONE|");
            sp2.send("BE", "923=U3|924=9|553=" + SP2 + "|");
            assertThat(sp2.await(m -> value(m, 923).equals("U1"), "U1's answer")).contains("|35=BF|", "|926=1|",
                    "|1610=1|", "|1613=10|", "|927=Burst capacity 50.|");
            assertThat(sp2.await(m -> value(m, 923).equals("U2"), "U2's answer")).contains("|926=3|")
                    .doesNotContain("|1610=");
            assertThat(sp2.await(m -> value(m, 923).equals("U3"), "U3's answer")).contains("|926=6|",
                    "|927=Unsupported UserRequestType|");

            SystemConfigService config = venue.getBean(SystemConfigService.class);
            RateLimitKeys keys = venue.getBean(RateLimitKeys.class);
            set(config, keys.sessionRefillPerSecond(), 20);
            assertThat(sp2.await(m -> type(m).equals("CB") && value(m, 926).equals("9"), "the change"))
                    .contains("|1613=20|");
            set(config, keys.enabled(), false);
            assertThat(sp2.await(m -> type(m).equals("CB") && value(m, 926).equals("9")
                    && value(m, 1610).isEmpty(), "switched off")).contains("|58=No throttle applies.|");
            assertThat(sp2.sp2Problems()).isEmpty();
        }
    }

    private static <T> void set(final SystemConfigService config, final ConfigKey<T> key, final T value)
            throws Exception {
        config.set(key, value, ADMIN, "Fix50Sp2ThrottleExtensionSystemTest " + key.name()).get(5, TimeUnit.SECONDS);
    }

    private static String order(final String clOrdId) {
        return "11=" + clOrdId + "|55=AAPL|54=1|60=" + now() + "|40=2|38=10|44=100|59=0|";
    }

    private ConfigurableApplicationContext start(final int port, final String... settings) {
        List<String> args = new ArrayList<>(List.of("--market.order-entry.port=" + port,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.enabled=true",
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.oe-fix.dialects." + SP2 + "=" + DIALECT,
                "--market.rate-limit.enabled=true",
                "--market.rate-limit.session.extension.enabled=true"));
        String[] clients = {SP2, OLD};
        for (int i = 0; i < clients.length; i++) {
            String firm = "--market.firms[" + i + "].";
            args.addAll(List.of(firm + "name=Firm " + i, firm + "id=" + (i + 1), firm + "smp-enabled=false",
                    firm + "sessions[0].target-comp-id=" + clients[i],
                    firm + "sessions[0].heartbeat-interval=30",
                    firm + "sessions[0].cancel-on-disconnect=false",
                    firm + "sessions[0].allowed-instruments=*"));
        }
        args.addAll(List.of(settings));
        return new SpringApplicationBuilder(MarketApplication.class).bannerMode(Banner.Mode.OFF)
                .profiles("restart-test").web(WebApplicationType.NONE).run(args.toArray(new String[0]));
    }
}
