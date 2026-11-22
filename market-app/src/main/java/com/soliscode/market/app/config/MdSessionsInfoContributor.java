/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;

import com.soliscode.market.api.Session;
import com.soliscode.market.marketdata.fixmd.MdFixSubscriptionRegistry;
import com.soliscode.market.marketdata.fixmd.SubscriberSnapshot;
import com.soliscode.market.session.dialect.SessionDialectResolver;

/// Actuator `InfoContributor` adding an `md.fix.sessions` array under
/// `GET /actuator/info`. Each entry reports the current dialect mapping for a
/// `SenderCompID` together with the number of active subscriptions per
/// `(targetCompId, formatId)` pair.
///
/// Satisfies Rule OBS-7 (per-session subscription visibility).
public final class MdSessionsInfoContributor implements InfoContributor {

    private final MdFixSubscriptionRegistry subscriptions;
    private final SessionDialectResolver resolver;

    /// Creates the contributor.
    ///
    /// @param subscriptionsArg the FIX subscription registry to expose
    /// @param resolverArg      resolver mapping sessions to their dialect
    public MdSessionsInfoContributor(
            final MdFixSubscriptionRegistry subscriptionsArg,
            final SessionDialectResolver resolverArg) {
        this.subscriptions = Objects.requireNonNull(subscriptionsArg, "subscriptions");
        this.resolver = Objects.requireNonNull(resolverArg, "resolver");
    }

    @Override
    public void contribute(final Info.Builder builder) {
        final Map<String, SessionSummary> bySession = new LinkedHashMap<>();
        for (final SubscriberSnapshot[] arr : subscriptions.snapshot().values()) {
            for (final SubscriberSnapshot subscriber : arr) {
                final Session session = subscriber.session();
                final String targetCompId = session.targetCompId();
                final @Nullable String formatId = resolver.mappingTable().get(targetCompId);
                bySession.computeIfAbsent(
                        targetCompId,
                        k -> new SessionSummary(targetCompId, formatId))
                        .increment();
            }
        }

        final List<Map<String, Object>> entries = new ArrayList<>();
        for (final SessionSummary summary : bySession.values()) {
            final Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("targetCompId", summary.targetCompId);
            if (summary.formatId != null) {
                entry.put("formatId", summary.formatId);
            }
            entry.put("activeSubscriptions", summary.activeSubscriptions);
            entries.add(entry);
        }

        final Map<String, Object> mdFix = new LinkedHashMap<>();
        mdFix.put("sessions", entries);
        builder.withDetail("md.fix.sessions", mdFix);
    }

    private static final class SessionSummary {
        private final String targetCompId;
        private final @Nullable String formatId;
        private int activeSubscriptions;

        private SessionSummary(final String targetCompIdArg, final @Nullable String formatIdArg) {
            this.targetCompId = targetCompIdArg;
            this.formatId = formatIdArg;
            this.activeSubscriptions = 0;
        }

        private void increment() {
            this.activeSubscriptions++;
        }
    }
}
