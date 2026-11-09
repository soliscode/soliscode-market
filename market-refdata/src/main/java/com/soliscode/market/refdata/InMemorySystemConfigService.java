package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigChangeListener;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.ConfigSnapshot;
import com.soliscode.market.api.ConfigUpdate;
import com.soliscode.market.api.ConfigValidationException;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.ValidationResult;

/// In-memory `SystemConfigService` implementation.
///
/// Primary implementation for Topology A (in-process; mutations lost on
/// restart). Also used on Topology B/C relay processes where the
/// `ConfigBroadcastTailer` drives overlay updates from the broadcast log
/// by calling internal `applyReplayed(...)` hooks.
///
/// Back-compat bridge: when a legacy `ConfigProvider` is supplied, every
/// `set()` against a `Long`-typed key is mirrored to
/// `ConfigProvider.set(name, value)` so existing consumers that read
/// through `ConfigProvider.getLong` (e.g. `LimitResolver`) observe the
/// change. Reads also fall through to the legacy provider when the
/// typed overlay hasn't captured a value yet — allowing incremental
/// migration without breaking anything.
///
/// Thread safety: `ConcurrentHashMap` + `CopyOnWriteArrayList` —
/// safe for concurrent get/set/listener-registration from any thread.
/// Listener dispatch is synchronous on the caller thread.
public class InMemorySystemConfigService implements SystemConfigService {

    private final @Nullable ConfigProvider legacyProvider;
    private final ConfigKeyCatalog catalog;

    /// Typed overlay — key to current runtime-set value (or absent when
    /// reverted to default).
    private final ConcurrentHashMap<ConfigKey<?>, Object> overlay =
            new ConcurrentHashMap<>();

    /// Per-key listeners. Kept as `CopyOnWriteArrayList` so live
    /// registration during a fire is safe.
    private final ConcurrentHashMap<ConfigKey<?>, List<ConfigChangeListener<?>>> listeners =
            new ConcurrentHashMap<>();

    /// Creates an implementation with no legacy bridge and an empty
    /// catalog. Useful in unit tests that don't need the catalog lookup.
    public InMemorySystemConfigService() {
        this(null, emptyCatalog());
    }

    /// Creates an implementation that bridges to an existing
    /// `ConfigProvider`, with an empty catalog. Unit-test friendly.
    ///
    /// @param legacyProviderArg the provider to bridge to, or null to disable
    public InMemorySystemConfigService(final @Nullable ConfigProvider legacyProviderArg) {
        this(legacyProviderArg, emptyCatalog());
    }

    /// Creates an implementation that bridges to an existing
    /// `ConfigProvider` with a populated catalog. `Long`-typed key
    /// changes propagate both ways (this service ↔ `ConfigProvider`) so
    /// legacy consumers observe updates transparently. Production
    /// wiring in `market-app` uses this constructor.
    ///
    /// @param legacyProviderArg the provider to bridge to, or null to disable
    /// @param catalogArg        the typed-key catalog (must not be null)
    public InMemorySystemConfigService(final @Nullable ConfigProvider legacyProviderArg,
                                       final ConfigKeyCatalog catalogArg) {
        if (catalogArg == null) {
            throw new IllegalArgumentException("catalog must not be null");
        }
        this.legacyProvider = legacyProviderArg;
        this.catalog = catalogArg;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(final ConfigKey<T> key) {
        Object v = overlay.get(key);
        if (v != null) {
            return (T) v;
        }
        // Back-compat: if this is a Long key and the legacy provider has
        // a value (set via legacy UPDATE_CONFIG), surface it here.
        if (legacyProvider != null && key.type() == Long.class) {
            long sentinel = Long.MIN_VALUE;
            long legacy = legacyProvider.getLong(key.name(), sentinel);
            if (legacy != sentinel) {
                return (T) Long.valueOf(legacy);
            }
        }
        return key.defaultValue();
    }

    @Override
    public <T> CompletableFuture<Void> set(final ConfigKey<T> key, final T value,
                                           final Principal principal, final String reason) {
        Throwable ingress = validateIngress(key, value, principal, reason);
        if (ingress != null) {
            return CompletableFuture.failedFuture(ingress);
        }
        applyOne(key, value, ChangeSource.REST);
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
        T oldValue = get(key);
        overlay.remove(key);
        T newValue = key.defaultValue();
        mirrorToLegacy(key, newValue); // T-0195: else get() falls back to the overridden legacy mirror
        fireListeners(key, oldValue, newValue, ChangeSource.REST);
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
        // Build a proposed post-state snapshot (current overlay + proposed
        // updates) so cross-key validators see the whole batch together.
        Map<String, Object> proposed = new HashMap<>();
        for (final ConfigUpdate<?> u : updates) {
            proposed.put(u.key().name(), u.value());
        }
        ConfigSnapshot post = new ConfigSnapshot() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T get(final ConfigKey<T> key) {
                Object v = proposed.get(key.name());
                if (v != null) {
                    return (T) v;
                }
                return InMemorySystemConfigService.this.get(key);
            }
        };
        // Validate every update against the proposed post-state.
        for (final ConfigUpdate<?> u : updates) {
            Throwable ingress = validateBatchEntry(u, principal, post);
            if (ingress != null) {
                return CompletableFuture.failedFuture(ingress);
            }
        }
        // Apply every update atomically (no listener fires inside the
        // loop — we collect and fire at the end to preserve the
        // "all-or-nothing" externally visible semantics).
        List<Runnable> deferredListenerFires = new ArrayList<>(updates.size());
        for (final ConfigUpdate<?> u : updates) {
            deferredListenerFires.add(prepareApply(u, ChangeSource.REST));
        }
        for (final Runnable r : deferredListenerFires) {
            r.run();
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public <T> void onChange(final ConfigKey<T> key, final ConfigChangeListener<T> listener) {
        listeners
                .computeIfAbsent(key, k -> new CopyOnWriteArrayList<>())
                .add(listener);
    }

    @Override
    public ConfigSnapshot snapshot() {
        return new ConfigSnapshot() {
            @Override
            public <T> T get(final ConfigKey<T> key) {
                return InMemorySystemConfigService.this.get(key);
            }
        };
    }

    @Override
    public ConfigKeyCatalog catalog() {
        return catalog;
    }

    // ------------------------------------------------------------------
    // Hooks for command-log-backed variants (Topology B/C replay)
    // ------------------------------------------------------------------

    /// Applies a replayed mutation without ingress validation or
    /// legacy-provider mirroring. Called by `ConfigBroadcastTailer` when
    /// a broadcast record is drained; fires listeners with
    /// `ChangeSource.REPLAY`.
    ///
    /// @param key   the typed key
    /// @param value the new value (must match `key.type()`)
    /// @param <T>   the value type
    public <T> void applyReplayed(final ConfigKey<T> key, final @Nullable T value) {
        if (value == null) {
            T oldValue = get(key);
            overlay.remove(key);
            // T-0195: a set mirrors its value into the legacy provider, which get() falls back to for
            // long-representable keys; a reset must put the default there too, or the key keeps
            // reporting the overridden value.
            mirrorToLegacy(key, key.defaultValue());
            fireListeners(key, oldValue, key.defaultValue(), ChangeSource.REPLAY);
            return;
        }
        T oldValue = get(key);
        overlay.put(key, value);
        mirrorToLegacy(key, value);
        fireListeners(key, oldValue, value, ChangeSource.REPLAY);
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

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
        ValidationResult vr = key.validator().validate(value, snapshot());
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

    private <T> void applyOne(final ConfigKey<T> key, final T value, final ChangeSource source) {
        T oldValue = get(key);
        overlay.put(key, value);
        mirrorToLegacy(key, value);
        fireListeners(key, oldValue, value, source);
    }

    private <T> Runnable prepareApply(final ConfigUpdate<T> update, final ChangeSource source) {
        ConfigKey<T> key = update.key();
        T value = update.value();
        T oldValue = get(key);
        overlay.put(key, value);
        mirrorToLegacy(key, value);
        return () -> fireListeners(key, oldValue, value, source);
    }

    private <T> void mirrorToLegacy(final ConfigKey<T> key, final T value) {
        if (legacyProvider == null) {
            return;
        }
        if (key.type() == Long.class) {
            legacyProvider.set(key.name(), (Long) value);
        } else if (key.type() == Integer.class) {
            legacyProvider.set(key.name(), ((Integer) value).longValue());
        } else if (key.type() == Boolean.class) {
            legacyProvider.set(key.name(), ((Boolean) value) ? 1L : 0L);
        }
        // Other types (Double, String, enum) are not representable in the
        // long-only legacy ConfigProvider — the bridge silently skips
        // them. Phase 2 broadcast payloads cover typed-value transport
        // across processes (DOUBLE tag added T-0161).
    }

    @SuppressWarnings("unchecked")
    private <T> void fireListeners(final ConfigKey<T> key, final T oldValue, final T newValue,
                                   final ChangeSource source) {
        List<ConfigChangeListener<?>> registered = listeners.get(key);
        if (registered == null || registered.isEmpty()) {
            return;
        }
        List<ConfigChangeListener<?>> local = new ArrayList<>(registered);
        for (final ConfigChangeListener<?> raw : local) {
            try {
                ((ConfigChangeListener<T>) raw).onChange(key, oldValue, newValue, source);
            } catch (final Exception ex) {
                // Contract: listener exceptions are caught + logged; the
                // mutation is considered applied and other listeners still
                // fire. Logging is delegated to the caller; this class
                // has no slf4j dependency to keep market-api dep-free.
            }
        }
    }

    private static ConfigKeyCatalog emptyCatalog() {
        return new ConfigKeyCatalog() {
            @Override
            public Optional<ConfigKey<?>> find(final String name) {
                return Optional.empty();
            }

            @Override
            public Collection<ConfigKey<?>> all() {
                return Collections.emptyList();
            }
        };
    }
}
