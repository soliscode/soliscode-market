/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.info.Info;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.marketdata.fixmd.MdFixSubscriptionRegistry;
import com.soliscode.market.marketdata.fixmd.SessionState;
import com.soliscode.market.marketdata.fixmd.SessionStateHolder;
import com.soliscode.market.marketdata.fixmd.SubscriberSnapshot;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;

import static org.assertj.core.api.Assertions.assertThat;

final class MdSessionsInfoContributorTest {

    @Test
    void emitsOnePerSessionWithSubscriberCounts() {
        final MdFixSubscriptionRegistry subscriptions = new MdFixSubscriptionRegistry();
        subscribe(subscriptions, 1, "CLIENT-A");
        subscribe(subscriptions, 2, "CLIENT-A");
        subscribe(subscriptions, 1, "CLIENT-B");

        final SessionDialectResolver resolver = newResolver(Map.of(
                "CLIENT-A", "fix.4.4.standard",
                "CLIENT-B", "fix.4.2.standard"));

        final Info.Builder builder = new Info.Builder();
        new MdSessionsInfoContributor(subscriptions, resolver).contribute(builder);

        @SuppressWarnings("unchecked")
        final Map<String, Object> mdFix =
                (Map<String, Object>) builder.build().getDetails().get("md.fix.sessions");
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> sessions =
                (List<Map<String, Object>>) mdFix.get("sessions");

        assertThat(sessions).hasSize(2);
        final Map<String, Object> clientA = sessions.stream()
                .filter(e -> "CLIENT-A".equals(e.get("targetCompId")))
                .findFirst().orElseThrow();
        assertThat(clientA).containsEntry("formatId", "fix.4.4.standard");
        assertThat(clientA).containsEntry("activeSubscriptions", 2);

        final Map<String, Object> clientB = sessions.stream()
                .filter(e -> "CLIENT-B".equals(e.get("targetCompId")))
                .findFirst().orElseThrow();
        assertThat(clientB).containsEntry("formatId", "fix.4.2.standard");
        assertThat(clientB).containsEntry("activeSubscriptions", 1);
    }

    @Test
    void omitsFormatIdWhenSessionHasNoMapping() {
        final MdFixSubscriptionRegistry subscriptions = new MdFixSubscriptionRegistry();
        subscribe(subscriptions, 1, "UNMAPPED-CLIENT");
        final SessionDialectResolver resolver = newResolver(Map.of());

        final Info.Builder builder = new Info.Builder();
        new MdSessionsInfoContributor(subscriptions, resolver).contribute(builder);

        @SuppressWarnings("unchecked")
        final Map<String, Object> mdFix =
                (Map<String, Object>) builder.build().getDetails().get("md.fix.sessions");
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> sessions =
                (List<Map<String, Object>>) mdFix.get("sessions");

        assertThat(sessions).hasSize(1);
        assertThat(sessions.get(0)).doesNotContainKey("formatId");
        assertThat(sessions.get(0)).containsEntry("activeSubscriptions", 1);
    }

    private static void subscribe(final MdFixSubscriptionRegistry registry,
                                  final int instrumentId, final String targetCompId) {
        final Session session = new Session(targetCompId, "MARKET", 1,
                SessionType.MARKET_DATA, Set.of(), false, false, 0L, 0L);
        registry.subscribe(instrumentId, new SubscriberSnapshot(
                session, 0,
                new SessionStateHolder(SessionState.ACTIVE), null,
                new byte[] { 'm' }, registry.nextEpoch()));
    }

    private static SessionDialectResolver newResolver(final Map<String, String> mappings) {
        final Function<String, Optional<DialectIdentity>> lookup = id -> Optional.empty();
        return new SessionDialectResolver(mappings, lookup, null);
    }
}
