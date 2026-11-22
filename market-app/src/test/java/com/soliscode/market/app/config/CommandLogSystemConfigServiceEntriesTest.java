/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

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
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Validator;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 031: each key type's broadcast entry decodes to the value it encodes; a reset or a batch the
/// service refuses publishes nothing and changes nothing.
@Tag("unit")
class CommandLogSystemConfigServiceEntriesTest {

    private static final ConfigKey<Long> LONG_KEY = key("test.long", Long.class, 1L);
    private static final ConfigKey<Integer> INT_KEY = key("test.int", Integer.class, 2);
    private static final ConfigKey<Boolean> BOOLEAN_KEY = key("test.boolean", Boolean.class, Boolean.FALSE);
    private static final ConfigKey<Double> DOUBLE_KEY = key("test.double", Double.class, 0.5);
    private static final ConfigKey<String> STRING_KEY = key("test.string", String.class, "a");
    private static final ConfigKey<TradingState> ENUM_KEY = key("test.enum", TradingState.class,
            TradingState.CLOSED);
    private static final ConfigKey<Duration> DURATION_KEY = key("test.duration", Duration.class, Duration.ZERO);
    private static final ConfigKey<Integer> IMMUTABLE_KEY = new ConfigKey<>("test.immutable", Integer.class, 8,
            Mutability.IMMUTABLE, TakesEffect.IMMEDIATE, Validator.alwaysValid());
    private static final ConfigKey<Long> RISK_KEY = new ConfigKey<>("test.risk", Long.class, 5L, Mutability.LIVE,
            TakesEffect.PER_ORDER, ConfigRole.RISK_ADMIN, Validator.alwaysValid());

    private static final Principal OPERATOR = new Principal("root", Set.of("VENUE_OPERATOR"), "test");
    private static final Principal VIEWER = new Principal("viewer", Set.of(), "test");

    private static final ConfigKeyCatalog CATALOG = catalog(LONG_KEY, INT_KEY, BOOLEAN_KEY, DOUBLE_KEY, STRING_KEY,
            ENUM_KEY, DURATION_KEY, IMMUTABLE_KEY, RISK_KEY);

    private static <T> ConfigKey<T> key(final String name, final Class<T> type, final T defaultValue) {
        return new ConfigKey<>(name, type, defaultValue, Mutability.LIVE, TakesEffect.IMMEDIATE,
                Validator.alwaysValid());
    }

    private static ConfigKeyCatalog catalog(final ConfigKey<?>... keys) {
        Map<String, ConfigKey<?>> map = new LinkedHashMap<>();
        for (final ConfigKey<?> k : keys) {
            map.put(k.name(), k);
        }
        return new ConfigKeyCatalog() {
            @Override
            public Optional<ConfigKey<?>> find(final String name) {
                return Optional.ofNullable(map.get(name));
            }

            @Override
            public Collection<ConfigKey<?>> all() {
                return map.values();
            }
        };
    }

    private static <T> Object roundTrip(final ConfigKey<T> key, final T value) {
        AdminBroadcastFrame.Entry entry = CommandLogSystemConfigService.encodeEntry(key, value);
        CommandLogSystemConfigService.TypedEntry<?> decoded =
                CommandLogSystemConfigService.decodeEntry(CATALOG, entry).orElseThrow();
        assertThat(decoded.key()).isEqualTo(key);
        return decoded.value();
    }

    @Test
    void eachTypeRoundTrips() {
        assertThat(roundTrip(LONG_KEY, 42L)).isEqualTo(42L);
        assertThat(roundTrip(INT_KEY, 7)).isEqualTo(7);
        assertThat(roundTrip(BOOLEAN_KEY, Boolean.TRUE)).isEqualTo(Boolean.TRUE);
        assertThat(roundTrip(DOUBLE_KEY, 0.25)).isEqualTo(0.25);
        assertThat(roundTrip(STRING_KEY, "text")).isEqualTo("text");
        assertThat(roundTrip(ENUM_KEY, TradingState.HALTED)).isEqualTo(TradingState.HALTED);
    }

    @Test
    void anUnsupportedTypeIsNeitherEncodedNorDecoded() {
        assertThatThrownBy(() -> CommandLogSystemConfigService.encodeEntry(DURATION_KEY, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unsupported ConfigKey type for broadcast: java.time.Duration");
        AdminBroadcastFrame.Entry entry = new AdminBroadcastFrame.Entry(DURATION_KEY.name(),
                AdminBroadcastFrame.TypeTag.STRING, AdminBroadcastFrame.encodeString("PT1S"));
        assertThatThrownBy(() -> CommandLogSystemConfigService.decodeEntry(CATALOG, entry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unsupported ConfigKey type in broadcast: java.time.Duration");
    }

    @Test
    void aResetEntryDecodesToNoValueAndAnUnknownKeyToNothing() {
        AdminBroadcastFrame.Entry reset = new AdminBroadcastFrame.Entry(LONG_KEY.name(),
                AdminBroadcastFrame.TypeTag.ABSENT, new byte[0]);
        AdminBroadcastFrame.Entry unknown = new AdminBroadcastFrame.Entry("test.unknown",
                AdminBroadcastFrame.TypeTag.ABSENT, new byte[0]);

        assertThat(CommandLogSystemConfigService.decodeEntry(CATALOG, reset).orElseThrow().value()).isNull();
        assertThat(CommandLogSystemConfigService.decodeEntry(CATALOG, unknown)).isEmpty();
    }

    @Test
    void aRefusedResetPublishesNothing(@TempDir final Path dir) {
        try (AdminBroadcastChannel channel = new AdminBroadcastChannel(dir.toString(), true)) {
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    new InMemorySystemConfigService(null, CATALOG), channel);

            assertRefused(svc.reset(LONG_KEY, OPERATOR, " "), IllegalArgumentException.class);
            assertRefused(svc.reset(IMMUTABLE_KEY, OPERATOR, "restart"), ConfigValidationException.class);
            assertRefused(svc.reset(RISK_KEY, VIEWER, "not mine"), ConfigValidationException.class);

            assertThat(channel.poll(record -> { })).as("nothing published").isFalse();
        }
    }

    @Test
    void aRefusedOrEmptyBatchPublishesNothing(@TempDir final Path dir) throws Exception {
        try (AdminBroadcastChannel channel = new AdminBroadcastChannel(dir.toString(), true)) {
            CommandLogSystemConfigService svc = new CommandLogSystemConfigService(
                    new InMemorySystemConfigService(null, CATALOG), channel);

            assertRefused(svc.applyAll(List.of(new ConfigUpdate<>(LONG_KEY, 3L)), OPERATOR, ""),
                    IllegalArgumentException.class);
            assertRefused(svc.applyAll(List.of(new ConfigUpdate<>(LONG_KEY, 3L),
                    new ConfigUpdate<>(IMMUTABLE_KEY, 9)), OPERATOR, "batch"), ConfigValidationException.class);
            assertRefused(svc.applyAll(List.of(new ConfigUpdate<>(RISK_KEY, 9L)), VIEWER, "batch"),
                    ConfigValidationException.class);
            svc.applyAll(List.of(), OPERATOR, "nothing").get();

            assertThat(channel.poll(record -> { })).as("nothing published").isFalse();
            assertThat(svc.get(LONG_KEY)).isEqualTo(1L);
        }
    }

    private static void assertRefused(final CompletableFuture<Void> result, final Class<? extends Throwable> cause) {
        assertThat(result).isCompletedExceptionally();
        assertThatThrownBy(result::get).hasCauseInstanceOf(cause);
    }
}
