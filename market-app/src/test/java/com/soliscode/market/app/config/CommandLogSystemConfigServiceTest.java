/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.ConfigUpdate;
import com.soliscode.market.api.ConfigValidationException;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.Validator;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit coverage for `CommandLogSystemConfigService` — Feature 031
/// Phase 2 primary-side service.
///
/// Exercises apply-local + broadcast-publish dual path, batch atomic
/// applyAll, validator rejection, role enforcement, and IMMUTABLE gating.
@Tag("unit")
class CommandLogSystemConfigServiceTest {

    private static final ConfigKey<Long> RISK_KEY = new ConfigKey<>(
            "test.risk.max-order-notional",
            Long.class,
            1_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            (v, s) -> v > 0
                    ? ValidationResult.OK
                    : ValidationResult.reject("OUT_OF_RANGE", "positive only"));

    private static final ConfigKey<Integer> VENUE_KEY = new ConfigKey<>(
            "test.venue.thread-count",
            Integer.class,
            4,
            Mutability.LIVE,
            TakesEffect.IMMEDIATE,
            ConfigRole.VENUE_OPERATOR,
            Validator.alwaysValid());

    private static final ConfigKey<Double> RATIO_KEY = new ConfigKey<>(
            "test.rate-limit.otr.max-ratio",
            Double.class,
            10000.0,
            Mutability.LIVE,
            TakesEffect.IMMEDIATE,
            ConfigRole.VENUE_OPERATOR,
            (v, s) -> v != null && v > 0
                    ? ValidationResult.OK
                    : ValidationResult.reject("OUT_OF_RANGE", "positive only"));

    private static final ConfigKey<Integer> IMMUTABLE_KEY = new ConfigKey<>(
            "test.immutable.pool-size",
            Integer.class,
            8,
            Mutability.IMMUTABLE,
            TakesEffect.IMMEDIATE,
            Validator.alwaysValid());

    private static final ConfigKey<Boolean> DEPENDENT_A = new ConfigKey<>(
            "test.dep.a",
            Boolean.class,
            Boolean.FALSE,
            Mutability.LIVE,
            TakesEffect.IMMEDIATE,
            Validator.alwaysValid());

    private static final ConfigKey<Boolean> DEPENDENT_B = new ConfigKey<>(
            "test.dep.b",
            Boolean.class,
            Boolean.FALSE,
            Mutability.LIVE,
            TakesEffect.IMMEDIATE,
            // Cross-key: B may only be true if A is also true in the
            // proposed post-state.
            (v, snap) -> !v || snap.get(DEPENDENT_A)
                    ? ValidationResult.OK
                    : ValidationResult.reject("INVARIANT",
                            "DEPENDENT_B requires DEPENDENT_A=true"));

    /// T-0195: a reset publishes its frame before applying it, so a reader acting on the frame — the
    /// market event feed re-reading the reset key from the admin API — must not see the value from
    /// before it. `readCommitted` waits for the in-flight write; `get` stays lock-free.
    @Test
    @DisplayName("read committed waits for an in flight reset so it is never ahead of the broadcast")
    void readCommittedWaitsForAnInFlightResetSoItIsNeverAheadOfTheBroadcast(final @TempDir Path dir)
            throws Exception {
        try (AdminBroadcastChannel channel = new AdminBroadcastChannel(dir.toString(), true)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(null, catalog(RISK_KEY));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(local, channel);
            svc.set(RISK_KEY, 5_000_000L, riskAdmin(), "override").get();
            CountDownLatch applying = new CountDownLatch(1);
            AtomicLong appliedAt = new AtomicLong();
            // Listeners fire inside the write; hold the writer there for a while.
            svc.onChange(RISK_KEY, (key, oldValue, newValue, source) -> {
                applying.countDown();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
                appliedAt.set(System.nanoTime());
            });
            Thread writer = new Thread(() -> svc.reset(RISK_KEY, riskAdmin(), "back to baseline"));
            writer.start();
            assertThat(applying.await(5, TimeUnit.SECONDS)).isTrue();

            long value = svc.readCommitted(RISK_KEY);
            long readAt = System.nanoTime();
            writer.join();

            assertThat(value).isEqualTo(RISK_KEY.defaultValue());
            assertThat(readAt).as("the read waited for the reset to finish").isGreaterThanOrEqualTo(appliedAt.get());
        }
    }

    @Test
    @DisplayName("set applies locally and broadcasts")
    void setAppliesLocallyAndBroadcasts(final @TempDir Path dir) throws Exception {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog(RISK_KEY));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    local, channel);

            Principal admin = riskAdmin();
            svc.set(RISK_KEY, 5_000_000L, admin, "raise for EOD").get();

            // Local overlay updated.
            assertThat(svc.get(RISK_KEY)).isEqualTo(5_000_000L);

            // One record on the broadcast channel.
            List<AdminBroadcastFrame.Decoded> seen = drainAll(channel);
            assertThat(seen).hasSize(1);
            assertThat(seen.get(0).entries()).hasSize(1);
            assertThat(seen.get(0).entries().get(0).keyName())
                    .isEqualTo(RISK_KEY.name());
            assertThat(seen.get(0).entries().get(0).asLong()).isEqualTo(5_000_000L);
            assertThat(seen.get(0).reason()).isEqualTo("raise for EOD");
        }
    }

    /// T-0161: a `Double` key serialises on the wire (TypeTag.DOUBLE) and
    /// decodes back through the catalog path that the relay's
    /// `ConfigBroadcastTailer` uses — i.e. the cross-process propagation
    /// contract for a fractional config value.
    @Test
    @DisplayName("set double key broadcasts and decodes via catalog")
    void setDoubleKeyBroadcastsAndDecodesViaCatalog(final @TempDir Path dir) throws Exception {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            ConfigKeyCatalog catalog = catalog(RATIO_KEY);
            InMemorySystemConfigService local = new InMemorySystemConfigService(null, catalog);
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(local, channel);

            svc.set(RATIO_KEY, 1.5, venueOperator(), "tighten OTR").get();
            assertThat(svc.get(RATIO_KEY)).isEqualTo(1.5);

            // Wire round-trip: drain the broadcast record and decode the entry
            // through the same catalog path the relay tailer uses, then apply
            // it to a fresh overlay (simulating a peer process).
            List<AdminBroadcastFrame.Decoded> seen = drainAll(channel);
            assertThat(seen).hasSize(1);
            AdminBroadcastFrame.Entry entry = seen.get(0).entries().get(0);
            assertThat(entry.typeTag()).isEqualTo(AdminBroadcastFrame.TypeTag.DOUBLE);
            assertThat(entry.asDouble()).isEqualTo(1.5);

            InMemorySystemConfigService peer = new InMemorySystemConfigService(null, catalog);
            Optional<CommandLogSystemConfigService.TypedEntry<?>> typed =
                    CommandLogSystemConfigService.decodeEntry(catalog, entry);
            assertThat(typed).isPresent();
            typed.get().applyTo(peer);
            assertThat(peer.get(RATIO_KEY)).isEqualTo(1.5);
        }
    }

    @Test
    @DisplayName("set rejects when validator fails")
    void setRejectsWhenValidatorFails(final @TempDir Path dir) {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), false)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog(RISK_KEY));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    local, channel);

            var future = svc.set(RISK_KEY, -1L, riskAdmin(), "bad");
            assertThatThrownBy(future::get)
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(ConfigValidationException.class);

            // Overlay unchanged, nothing broadcast.
            assertThat(svc.get(RISK_KEY)).isEqualTo(1_000_000L);
        }
    }

    @Test
    @DisplayName("set rejects when principal lacks role")
    void setRejectsWhenPrincipalLacksRole(final @TempDir Path dir) {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), false)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog(RISK_KEY));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    local, channel);

            Principal noRoles = new Principal("bob", Set.of(), "test");
            var future = svc.set(RISK_KEY, 2_000_000L, noRoles, "try");
            assertThatThrownBy(future::get)
                    .hasCauseInstanceOf(ConfigValidationException.class);
            try {
                future.get();
            } catch (final Exception ex) {
                ConfigValidationException cve =
                        (ConfigValidationException) java.util.Objects.requireNonNull(ex.getCause());
                assertThat(cve.result().code()).isEqualTo("FORBIDDEN");
            }
        }
    }

    @Test
    @DisplayName("set rejects when key is immutable")
    void setRejectsWhenKeyIsImmutable(final @TempDir Path dir) {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), false)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog(IMMUTABLE_KEY));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    local, channel);

            Principal admin = venueOperator();
            var future = svc.set(IMMUTABLE_KEY, 16, admin, "tune");
            assertThatThrownBy(future::get)
                    .hasCauseInstanceOf(ConfigValidationException.class);
            try {
                future.get();
            } catch (final Exception ex) {
                ConfigValidationException cve =
                        (ConfigValidationException) java.util.Objects.requireNonNull(ex.getCause());
                assertThat(cve.result().code()).isEqualTo("IMMUTABLE");
            }
        }
    }

    @Test
    @DisplayName("apply all atomic rejects batch on any failure")
    void applyAllAtomicRejectsBatchOnAnyFailure(final @TempDir Path dir) {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), false)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog(RISK_KEY, VENUE_KEY));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    local, channel);
            Principal admin = venueOperator();

            // First update valid; second rejected by validator.
            List<ConfigUpdate<?>> batch = List.of(
                    new ConfigUpdate<>(RISK_KEY, 2_000_000L),
                    new ConfigUpdate<>(RISK_KEY, -1L));
            var f = svc.applyAll(batch, admin, "bad batch");
            assertThatThrownBy(f::get).hasCauseInstanceOf(ConfigValidationException.class);

            // Overlay unchanged — all-or-nothing.
            assertThat(svc.get(RISK_KEY)).isEqualTo(1_000_000L);
        }
    }

    @Test
    @DisplayName("apply all atomic succeeds across cross key invariant")
    void applyAllAtomicSucceedsAcrossCrossKeyInvariant(final @TempDir Path dir) throws Exception {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog(DEPENDENT_A, DEPENDENT_B));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    local, channel);
            Principal admin = venueOperator();

            // Individually, setting B=true would fail because A=false.
            assertThatThrownBy(() -> svc.set(DEPENDENT_B, true, admin, "just B")
                    .get())
                    .hasCauseInstanceOf(ConfigValidationException.class);

            // Bundled with A=true it passes.
            svc.applyAll(List.of(
                    new ConfigUpdate<>(DEPENDENT_A, true),
                    new ConfigUpdate<>(DEPENDENT_B, true)),
                    admin, "toggle together").get();

            assertThat(svc.get(DEPENDENT_A)).isTrue();
            assertThat(svc.get(DEPENDENT_B)).isTrue();
        }
    }

    @Test
    @DisplayName("reset applies locally and broadcasts")
    void resetAppliesLocallyAndBroadcasts(final @TempDir Path dir) throws Exception {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog(RISK_KEY));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    local, channel);
            Principal admin = riskAdmin();
            svc.set(RISK_KEY, 5_000_000L, admin, "raise").get();
            // Drain the set record so the reset is the only one remaining.
            drainAll(channel);

            svc.reset(RISK_KEY, admin, "revert").get();

            assertThat(svc.get(RISK_KEY)).isEqualTo(1_000_000L);
            List<AdminBroadcastFrame.Decoded> seen = drainAll(channel);
            assertThat(seen).hasSize(1);
            assertThat(seen.get(0).entries().get(0).isAbsent()).isTrue();
        }
    }

    @Test
    @DisplayName("set rejects when reason missing")
    void setRejectsWhenReasonMissing(final @TempDir Path dir) {
        try (AdminBroadcastChannel channel =
                     new AdminBroadcastChannel(dir.toString(), false)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog(RISK_KEY));
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    local, channel);

            var f = svc.set(RISK_KEY, 2L, riskAdmin(), "");
            assertThatThrownBy(f::get)
                    .hasCauseInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason is mandatory");
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Principal riskAdmin() {
        return new Principal("alice", Set.of("RISK_ADMIN"), "test");
    }

    private static Principal venueOperator() {
        return new Principal("root", Set.of("VENUE_OPERATOR"), "test");
    }

    private static ConfigKeyCatalog catalog(final ConfigKey<?>... keys) {
        java.util.Map<String, ConfigKey<?>> map = new java.util.LinkedHashMap<>();
        for (final ConfigKey<?> k : keys) {
            map.put(k.name(), k);
        }
        return new ConfigKeyCatalog() {
            @Override
            public Optional<ConfigKey<?>> find(final String name) {
                return Optional.ofNullable(map.get(name));
            }

            @Override
            public java.util.Collection<ConfigKey<?>> all() {
                return map.values();
            }
        };
    }

    private static List<AdminBroadcastFrame.Decoded> drainAll(
            final AdminBroadcastChannel channel) {
        List<AdminBroadcastFrame.Decoded> out = new ArrayList<>();
        long deadlineNanos = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < deadlineNanos) {
            if (!channel.poll(out::add)) {
                if (!out.isEmpty()) {
                    return out;
                }
                java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L);
            }
        }
        return out;
    }
}
