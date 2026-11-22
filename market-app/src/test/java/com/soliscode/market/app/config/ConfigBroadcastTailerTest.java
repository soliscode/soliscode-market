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
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.Validator;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit coverage for `ConfigBroadcastTailer` — verifies the tailer
/// applies broadcast records to the local overlay and fires listeners
/// with `ChangeSource.REPLAY`. Feature 031 Phase 2.
@Tag("unit")
class ConfigBroadcastTailerTest {

    private static final ConfigKey<Long> KEY = new ConfigKey<>(
            "test.key",
            Long.class,
            100L,
            Mutability.LIVE,
            TakesEffect.IMMEDIATE,
            ConfigRole.RISK_ADMIN,
            Validator.alwaysValid());

    @Test
    @DisplayName("the tailer thread applies the records published while it runs and runs every handler")
    void theTailerThreadAppliesTheRecordsPublishedWhileItRunsAndRunsEveryHandler(final @TempDir Path dir) {
        ConfigKeyCatalog catalog = singletonCatalog(KEY);
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {
            InMemorySystemConfigService local = new InMemorySystemConfigService(null, catalog);
            List<Byte> handled = new java.util.concurrent.CopyOnWriteArrayList<>();
            ConfigBroadcastTailer tailer = new ConfigBroadcastTailer(reader, local, catalog, "test-tailer", 1_000_000L,
                    List.of(record -> {
                        throw new IllegalStateException("a failing handler");
                    }, record -> handled.add(record.commandType())));
            tailer.start();
            tailer.start();
            try {
                new CommandLogSystemConfigService(new InMemorySystemConfigService(null, catalog), writer)
                        .set(KEY, 9L, new Principal("p", Set.of("VENUE_OPERATOR"), "t"), "test").join();
                long deadline = System.nanoTime() + 10_000_000_000L;
                while (handled.isEmpty() && System.nanoTime() < deadline) {
                    java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
                }
                assertThat(handled).as("after the failing one").hasSize(1);
                assertThat(local.get(KEY)).isEqualTo(9L);
            } finally {
                tailer.stop();
                tailer.stop();
            }
        }
    }

    @Test
    @DisplayName("drain applies record to local overlay")
    void drainAppliesRecordToLocalOverlay(final @TempDir Path dir) {
        ConfigKeyCatalog catalog = singletonCatalog(KEY);
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, catalog);
            CommandLogSystemConfigService primary = new CommandLogSystemConfigService(
                    new InMemorySystemConfigService(null, catalog),
                    writer);
            primary.set(KEY, 7_000_000L,
                    new Principal("p", Set.of("VENUE_OPERATOR"), "t"),
                    "test").join();

            AtomicLong seenOld = new AtomicLong();
            AtomicLong seenNew = new AtomicLong();
            List<ChangeSource> sources = new ArrayList<>();
            local.onChange(KEY, (k, oldV, newV, src) -> {
                seenOld.set(oldV);
                seenNew.set(newV);
                sources.add(src);
            });

            ConfigBroadcastTailer tailer = new ConfigBroadcastTailer(
                    reader, local, catalog, "test-tailer", 10_000L);
            int drained = tailer.drainNow();

            assertThat(drained).isEqualTo(1);
            assertThat(local.get(KEY)).isEqualTo(7_000_000L);
            assertThat(seenOld.get()).isEqualTo(100L);
            assertThat(seenNew.get()).isEqualTo(7_000_000L);
            assertThat(sources).containsExactly(ChangeSource.REPLAY);
        }
    }

    @Test
    @DisplayName("drain skips unknown key")
    void drainSkipsUnknownKey(final @TempDir Path dir) {
        ConfigKeyCatalog empty = new ConfigKeyCatalog() {
            @Override
            public Optional<ConfigKey<?>> find(final String name) {
                return Optional.empty();
            }

            @Override
            public java.util.Collection<ConfigKey<?>> all() {
                return java.util.List.of();
            }
        };
        try (AdminBroadcastChannel writer =
                     new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader =
                     new AdminBroadcastChannel(dir.toString(), true)) {

            ConfigKeyCatalog senderCatalog = singletonCatalog(KEY);
            CommandLogSystemConfigService primary = new CommandLogSystemConfigService(
                    new InMemorySystemConfigService(null, senderCatalog),
                    writer);
            primary.set(KEY, 1L,
                    new Principal("p", Set.of("VENUE_OPERATOR"), "t"),
                    "t").join();

            InMemorySystemConfigService local = new InMemorySystemConfigService(
                    null, empty);
            ConfigBroadcastTailer tailer = new ConfigBroadcastTailer(
                    reader, local, empty, "t", 1_000L);

            int drained = tailer.drainNow();
            assertThat(drained).isEqualTo(1); // drained 1 record; apply skipped
            // Local overlay not changed (catalog doesn't know KEY).
            assertThat(local.get(KEY)).isEqualTo(100L);
        }
    }

    private static ConfigKeyCatalog singletonCatalog(final ConfigKey<?> k) {
        return new ConfigKeyCatalog() {
            @Override
            public Optional<ConfigKey<?>> find(final String name) {
                return name.equals(k.name()) ? Optional.of(k) : Optional.empty();
            }

            @Override
            public java.util.Collection<ConfigKey<?>> all() {
                return java.util.List.of(k);
            }
        };
    }
}
