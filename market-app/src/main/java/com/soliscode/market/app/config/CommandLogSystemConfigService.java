/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.ConfigChangeListener;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigSnapshot;
import com.soliscode.market.api.ConfigUpdate;
import com.soliscode.market.api.ConfigValidationException;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

/// Topology B/C primary-side `SystemConfigService`. Wraps an
/// `InMemorySystemConfigService` overlay for reads and applies every
/// successful mutation both locally (so the primary sees the change
/// immediately) and by publishing a record to the
/// `AdminBroadcastChannel` (so other processes pick it up via their
/// `ConfigBroadcastTailer`).
///
/// Listener threading: listeners registered via `onChange` fire
/// synchronously on whichever thread called `set` / `reset` /
/// `applyAll`. On the primary process this is typically the admin REST
/// handler thread; on the relay process (which uses plain
/// `InMemorySystemConfigService`, not this wrapper) listeners fire on
/// the tailer daemon thread. The contract in `ConfigChangeListener`
/// already documents the implementation-variable listener thread.
///
/// Thread safety: `set` / `reset` / `applyAll` serialize writes on a
/// synchronized `writeLock` so the broadcast ordering matches the
/// overlay-apply ordering. Reads pass through to the inner
/// `InMemorySystemConfigService` and are lock-free, except `readCommitted`, which waits for an
/// in-flight write (the admin API's reads).
public final class CommandLogSystemConfigService implements VenueClockAware, SystemConfigService {

    private static final Logger LOG = LoggerFactory.getLogger(
            CommandLogSystemConfigService.class);

    private final InMemorySystemConfigService local;
    private final AdminBroadcastChannel broadcast;
    private final AtomicLong correlationIdCounter = new AtomicLong();
    private final Object writeLock = new Object();

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates a primary-side service backed by the given local overlay
    /// and broadcast channel.
    ///
    /// @param localArg the local `InMemorySystemConfigService` used for reads
    ///              and applying the mutation post-broadcast
    /// @param broadcastArg the channel that propagates mutations to other
    ///                  processes
    public CommandLogSystemConfigService(final InMemorySystemConfigService localArg,
                                         final AdminBroadcastChannel broadcastArg) {
        if (localArg == null) {
            throw new IllegalArgumentException("local overlay is required");
        }
        if (broadcastArg == null) {
            throw new IllegalArgumentException("broadcast channel is required");
        }
        this.local = localArg;
        this.broadcast = broadcastArg;
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    @Override
    public <T> T get(final ConfigKey<T> key) {
        return local.get(key);
    }

    /// T-0195: waits for an in-flight `set` / `reset` / `applyAll`, each of which publishes its frame
    /// before applying it, so a reader acting on the frame (the market event feed re-reading a reset
    /// key) never sees the value from before it.
    @Override
    public <T> T readCommitted(final ConfigKey<T> key) {
        synchronized (writeLock) {
            return local.get(key);
        }
    }

    @Override
    public <T> CompletableFuture<Void> set(final ConfigKey<T> key, final T value,
                                           final Principal principal, final String reason) {
        Throwable ingress = validateIngress(key, value, principal, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        synchronized (writeLock) {
            AdminBroadcastFrame.Entry entry = encodeEntry(key, value);
            publish(AdminCommandType.UPDATE_CONFIG_TYPED, principal, reason,
                    List.of(entry));
            local.applyReplayed(key, value);
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public <T> CompletableFuture<Void> reset(final ConfigKey<T> key,
                                             final Principal principal, final String reason) {
        if (reason == null || reason.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "reason is mandatory for configuration changes"));
        }
        if (key.mutability() == Mutability.IMMUTABLE) {
            return CompletableFuture.failedFuture(new ConfigValidationException(
                    key.name(),
                    ValidationResult.reject("IMMUTABLE",
                            "key " + key.name() + " is IMMUTABLE — restart required")));
        }
        if (!key.requiredRole().isSatisfiedBy(principal)) {
            return CompletableFuture.failedFuture(new ConfigValidationException(
                    key.name(),
                    ValidationResult.reject("FORBIDDEN",
                            "principal lacks required role " + key.requiredRole()
                                    + " for key " + key.name())));
        }
        synchronized (writeLock) {
            AdminBroadcastFrame.Entry entry = new AdminBroadcastFrame.Entry(
                    key.name(), AdminBroadcastFrame.TypeTag.ABSENT, new byte[0]);
            publish(AdminCommandType.RESET_CONFIG_TYPED, principal, reason,
                    List.of(entry));
            local.applyReplayed(key, null);
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> applyAll(final List<ConfigUpdate<?>> updates,
                                            final Principal principal, final String reason) {
        if (reason == null || reason.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "reason is mandatory for configuration changes"));
        }
        if (updates == null || updates.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        Map<String, Object> proposed = new HashMap<>();
        for (final ConfigUpdate<?> u : updates) {
            proposed.put(u.key().name(), u.value());
        }
        ConfigSnapshot post = new ConfigSnapshot() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T get(final ConfigKey<T> k) {
                Object v = proposed.get(k.name());
                if (v != null) {
                    return (T) v;
                }
                return local.get(k);
            }
        };
        for (final ConfigUpdate<?> u : updates) {
            Throwable t = validateBatchEntry(u, principal, post);
            if (t != null) {
                return CompletableFuture.failedFuture(t);
            }
        }
        synchronized (writeLock) {
            List<AdminBroadcastFrame.Entry> entries = new ArrayList<>(updates.size());
            for (final ConfigUpdate<?> u : updates) {
                entries.add(encodeFromUpdate(u));
            }
            publish(AdminCommandType.UPDATE_CONFIG_TYPED, principal, reason, entries);
            for (final ConfigUpdate<?> u : updates) {
                applyTyped(u);
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public <T> void onChange(final ConfigKey<T> key, final ConfigChangeListener<T> listener) {
        local.onChange(key, listener);
    }

    @Override
    public ConfigSnapshot snapshot() {
        return local.snapshot();
    }

    @Override
    public ConfigKeyCatalog catalog() {
        return local.catalog();
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private <T> void applyTyped(final ConfigUpdate<T> update) {
        local.applyReplayed(update.key(), update.value());
    }

    private <T> @Nullable Throwable validateIngress(final ConfigKey<T> key, final T value,
                                          final Principal principal, final String reason) {
        if (reason == null || reason.isBlank()) {
            return new IllegalArgumentException(
                    "reason is mandatory for configuration changes");
        }
        if (key.mutability() == Mutability.IMMUTABLE) {
            return new ConfigValidationException(
                    key.name(),
                    ValidationResult.reject("IMMUTABLE",
                            "key " + key.name() + " is IMMUTABLE — restart required"));
        }
        if (!key.requiredRole().isSatisfiedBy(principal)) {
            return new ConfigValidationException(
                    key.name(),
                    ValidationResult.reject("FORBIDDEN",
                            "principal lacks required role " + key.requiredRole()
                                    + " for key " + key.name()));
        }
        ValidationResult vr = key.validator().validate(value, local.snapshot());
        if (!vr.valid()) {
            return new ConfigValidationException(key.name(), vr);
        }
        return null;
    }

    private <T> @Nullable Throwable validateBatchEntry(final ConfigUpdate<T> update,
                                             final Principal principal,
                                             final ConfigSnapshot post) {
        ConfigKey<T> key = update.key();
        T value = update.value();
        if (key.mutability() == Mutability.IMMUTABLE) {
            return new ConfigValidationException(
                    key.name(),
                    ValidationResult.reject("IMMUTABLE",
                            "key " + key.name() + " is IMMUTABLE — restart required"));
        }
        if (!key.requiredRole().isSatisfiedBy(principal)) {
            return new ConfigValidationException(
                    key.name(),
                    ValidationResult.reject("FORBIDDEN",
                            "principal lacks required role " + key.requiredRole()
                                    + " for key " + key.name()));
        }
        ValidationResult vr = key.validator().validate(value, post);
        if (!vr.valid()) {
            return new ConfigValidationException(key.name(), vr);
        }
        return null;
    }

    private void publish(final AdminCommandType commandType, final Principal principal,
                         final String reason, final List<AdminBroadcastFrame.Entry> entries) {
        long correlationId = correlationIdCounter.incrementAndGet();
        long wallClockNanos = venueClock.nanos();
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int len = AdminBroadcastFrame.encode(
                scratch,
                (byte) commandType.wireValue(),
                correlationId,
                wallClockNanos,
                principal == null ? "" : principal.name(),
                principal == null ? List.of() : new ArrayList<>(principal.roles()),
                reason,
                entries);
        broadcast.publish(scratch, 0, len);
        if (LOG.isDebugEnabled()) {
            LOG.debug("admin.broadcast.publish commandType={} corr={} entries={}",
                    commandType, correlationId, entries.size());
        }
    }

    /// Captures the wildcard on a `ConfigUpdate<?>` so the generic
    /// `encodeEntry` can pin its type parameter without an unchecked cast
    /// at every call site.
    private static <T> AdminBroadcastFrame.Entry encodeFromUpdate(final ConfigUpdate<T> update) {
        return encodeEntry(update.key(), update.value());
    }

    static <T> AdminBroadcastFrame.Entry encodeEntry(final ConfigKey<T> key, final T value) {
        String name = key.name();
        Class<T> type = key.type();
        if (type == Long.class) {
            return new AdminBroadcastFrame.Entry(name,
                    AdminBroadcastFrame.TypeTag.LONG,
                    AdminBroadcastFrame.encodeLong((Long) value));
        }
        if (type == Integer.class) {
            return new AdminBroadcastFrame.Entry(name,
                    AdminBroadcastFrame.TypeTag.INTEGER,
                    AdminBroadcastFrame.encodeInteger((Integer) value));
        }
        if (type == Boolean.class) {
            return new AdminBroadcastFrame.Entry(name,
                    AdminBroadcastFrame.TypeTag.BOOLEAN,
                    AdminBroadcastFrame.encodeBoolean((Boolean) value));
        }
        if (type == Double.class) {
            return new AdminBroadcastFrame.Entry(name,
                    AdminBroadcastFrame.TypeTag.DOUBLE,
                    AdminBroadcastFrame.encodeDouble((Double) value));
        }
        if (type == String.class) {
            return new AdminBroadcastFrame.Entry(name,
                    AdminBroadcastFrame.TypeTag.STRING,
                    AdminBroadcastFrame.encodeString((String) value));
        }
        if (Enum.class.isAssignableFrom(type)) {
            return new AdminBroadcastFrame.Entry(name,
                    AdminBroadcastFrame.TypeTag.ENUM,
                    AdminBroadcastFrame.encodeString(((Enum<?>) value).name()));
        }
        throw new IllegalArgumentException(
                "unsupported ConfigKey type for broadcast: " + type.getName());
    }

    /// Decodes an entry back into its typed value, resolving the key via
    /// the catalog. Returns null for `ABSENT` entries (reset).
    ///
    /// @param catalog the catalog to resolve the key
    /// @param entry   the decoded broadcast entry
    /// @return an `Optional` pairing of key + value; empty if the key is
    ///         unknown (forward-compat — newer primary may publish keys
    ///         the relay doesn't yet understand)
    public static Optional<TypedEntry<?>> decodeEntry(final ConfigKeyCatalog catalog,
                                                      final AdminBroadcastFrame.Entry entry) {
        Optional<ConfigKey<?>> maybeKey = catalog.find(entry.keyName());
        if (maybeKey.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(buildTyped(maybeKey.get(), entry));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> TypedEntry<T> buildTyped(final ConfigKey<?> rawKey,
                                                final AdminBroadcastFrame.Entry entry) {
        ConfigKey<T> key = (ConfigKey<T>) rawKey;
        if (entry.isAbsent()) {
            return new TypedEntry<>(key, null);
        }
        Class<T> type = key.type();
        T value;
        if (type == Long.class) {
            value = (T) Long.valueOf(entry.asLong());
        } else if (type == Integer.class) {
            value = (T) Integer.valueOf(entry.asInteger());
        } else if (type == Boolean.class) {
            value = (T) Boolean.valueOf(entry.asBoolean());
        } else if (type == Double.class) {
            value = (T) Double.valueOf(entry.asDouble());
        } else if (type == String.class) {
            value = (T) entry.asString();
        } else if (Enum.class.isAssignableFrom(type)) {
            value = (T) Enum.valueOf((Class<Enum>) type.asSubclass(Enum.class),
                    entry.asString());
        } else {
            throw new IllegalArgumentException(
                    "unsupported ConfigKey type in broadcast: " + type.getName());
        }
        return new TypedEntry<>(key, value);
    }

    /// Typed pairing of `ConfigKey<?>` and its decoded value. Value may
    /// be null for reset entries.
    ///
    /// @param <T>   the config value type
    /// @param key   the config key
    /// @param value the decoded value, or null for reset entries
    public record TypedEntry<T>(ConfigKey<T> key, @Nullable T value) {
        /// Applies this entry to the given local overlay via
        /// `applyReplayed`. Convenience wrapper used by tailers.
        ///
        /// @param target the overlay to apply to
        public void applyTo(final InMemorySystemConfigService target) {
            target.applyReplayed(key, value);
        }
    }
}
