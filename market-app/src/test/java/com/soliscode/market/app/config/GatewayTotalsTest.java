/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.aggregation.TotalsClient;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.cluster.ShardFreshness;
import com.soliscode.market.session.PreTradeValidator;
import com.soliscode.market.session.PublishedTotalsGuard;
import com.soliscode.market.session.SessionRegistry;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// T-0584 (ADR 058) — a gateway's settings for its copy of the published totals, and which firms
/// have a session on another gateway.
@Tag("unit")
class GatewayTotalsTest {

    @Test
    @DisplayName("the age bound defaults to 1 s and must be from 10 ms to 1 s; when-stale is reject or continue")
    void settings() {
        StandardEnvironment none = env(Map.of());
        assertThat(FirmTotalsSettings.maxAge(none)).isEqualTo(FirmTotalsSettings.DEFAULT_MAX_AGE);
        assertThat(FirmTotalsSettings.whenStale(none)).isEqualTo(PublishedTotalsGuard.WhenStale.REJECT);
        assertThat(errors(none)).isEmpty();

        StandardEnvironment set = env(Map.of(FirmTotalsSettings.MAX_AGE, "250ms", FirmTotalsSettings.WHEN_STALE,
                " Continue "));
        assertThat(FirmTotalsSettings.maxAge(set).toMillis()).isEqualTo(250L);
        assertThat(FirmTotalsSettings.whenStale(set)).isEqualTo(PublishedTotalsGuard.WhenStale.CONTINUE);
        assertThat(errors(set)).isEmpty();

        assertThat(errors(env(Map.of(FirmTotalsSettings.MAX_AGE, "5ms"))))
                .singleElement().asString().contains("from 10 ms to 1 s");
        assertThat(errors(env(Map.of(FirmTotalsSettings.MAX_AGE, "2s"))))
                .singleElement().asString().contains("from 10 ms to 1 s");
        assertThat(errors(env(Map.of(FirmTotalsSettings.WHEN_STALE, "halt"))))
                .singleElement().asString().contains("reject or continue");
    }

    @Test
    @DisplayName("a firm is shared when a session of it is assigned to another gateway, as the registry is now")
    void firmsElsewhere() {
        SessionRegistry sessions = new SessionRegistry();
        sessions.register(session("A1", 10, 1));
        sessions.register(session("A2", 10, 2));
        sessions.register(session("B1", 20, 1));
        GatewayTotals.FirmsElsewhere elsewhere = new GatewayTotals.FirmsElsewhere(sessions, 1);

        assertThat(elsewhere.test(10)).as("firm 10 has a session on gateway 2").isTrue();
        assertThat(elsewhere.test(20)).as("firm 20 is wholly on gateway 1").isFalse();

        sessions.register(session("B2", 20, 3));
        assertThat(elsewhere.test(20)).as("not before the totals thread refreshes it").isFalse();
        elsewhere.refresh();
        assertThat(elsewhere.test(20)).as("a session added on gateway 3").isTrue();
    }

    @Test
    @DisplayName("start: nothing with one gateway; with several, a copy whose guard the checks get, and a shard "
            + "without evidence refuses")
    void start() {
        PreTradeValidator validator = mock(PreTradeValidator.class);
        SessionRegistry sessions = new SessionRegistry();
        assertThat(GatewayTotals.start(env(Map.of()), mock(Aeron.class), List.of(new ShardFreshness()),
                List.of("127.0.0.1:1"), "127.0.0.1", 1, sessions, validator, null, BreachDecision.none()))
                .as("one gateway").isNull();
        verify(validator, never()).setPublishedTotals(any());

        StandardEnvironment two = env(Map.of(GatewayCountCheck.GATEWAYS, "2"));
        List<@Nullable ShardFreshness> missing = new ArrayList<>();
        missing.add(null);
        assertThatThrownBy(() -> GatewayTotals.start(two, mock(Aeron.class), missing, List.of("127.0.0.1:1"),
                "127.0.0.1", 1, sessions, validator, null, BreachDecision.none()))
                .isInstanceOf(IllegalStateException.class);

        try (MediaDriver driver = MediaDriver.launchEmbedded(new MediaDriver.Context().dirDeleteOnStart(true)
                .threadingMode(ThreadingMode.SHARED));
                Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            TotalsClient client = GatewayTotals.start(two, aeron, List.of(new ShardFreshness()),
                    List.of("127.0.0.1:1"), "127.0.0.1", 1, sessions, validator, meters, BreachDecision.none());
            assertThat(client).isNotNull();
            verify(validator).setPublishedTotals(any());
            assertThat(meters.get("session.firm-totals.age").gauge().value()).as("no copy yet").isEqualTo(-1.0);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (meters.get("session.firm-totals.stale").gauge().value() != 1.0 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(meters.get("session.firm-totals.stale").gauge().value())
                    .as("the totals thread finds the copy stale with no order").isEqualTo(1.0);
            assertThat(meters.get("session.firm-totals.stale-rejections").functionCounter().count()).isZero();
            Objects.requireNonNull(client).close();
            TotalsClient without = GatewayTotals.start(two, aeron, List.of(new ShardFreshness()),
                    List.of("127.0.0.1:1"), "127.0.0.1", 1, sessions, null, null, BreachDecision.none());
            assertThat(without).as("no checks in this process: the copy is still kept").isNotNull();
            Objects.requireNonNull(without).close();
        }
    }

    private static SessionRegistry.SessionInfo session(final String client, final int firm, final int gateway) {
        return new SessionRegistry.SessionInfo("VENUE", client, firm, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false, RfqRole.REQUESTER, false, null, gateway);
    }

    private static StandardEnvironment env(final Map<String, Object> keys) {
        StandardEnvironment env = new StandardEnvironment();
        env.setConversionService(new ApplicationConversionService()); // a Duration, as the application reads it
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        return env;
    }

    private static List<String> errors(final StandardEnvironment environment) {
        List<String> errors = new ArrayList<>();
        FirmTotalsSettings.validate(environment, errors);
        return errors;
    }
}
