package com.soliscode.market.session;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigChangeListener;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigSnapshot;
import com.soliscode.market.api.ConfigUpdate;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [RateLimitConfigReloader] (T-0164): wires a real
/// `InMemorySystemConfigService` to a [RateLimitSettings] holder via the
/// [RateLimitKeys] and verifies UPDATE / RESET propagation plus the
/// null-newValue fallback in `watchInt`.
@Tag("unit")
class RateLimitConfigReloaderTest {

    private static RateLimitKeys keys() {
        return new RateLimitKeys(100, 50, 200, 80, 4.0,
                RateLimitChecker.OtrAction.MONITOR, 90.0);
    }

    private static RateLimitSettings settings() {
        return new RateLimitSettings(100, 50, 200, 80, 4.0,
                RateLimitChecker.OtrAction.MONITOR, 90.0);
    }

    @Test
    @DisplayName("update session capacity reflects in holder and bumps generation")
    void updateSessionCapacityReflectsInHolderAndBumpsGeneration() {
        var svc = new InMemorySystemConfigService();
        var keys = keys();
        var settings = settings();
        new RateLimitConfigReloader(svc, keys, settings).register();

        long genBefore = settings.generation();
        svc.set(keys.sessionCapacity(), 250, Principal.SYSTEM, "operator bump");

        assertThat(settings.sessionCapacity()).isEqualTo(250.0);
        assertThat(settings.generation()).isGreaterThan(genBefore);
    }

    @Test
    @DisplayName("update then reset restores booted default")
    void updateThenResetRestoresBootedDefault() {
        var svc = new InMemorySystemConfigService();
        var keys = keys();
        var settings = settings();
        new RateLimitConfigReloader(svc, keys, settings).register();

        svc.set(keys.sessionCapacity(), 250, Principal.SYSTEM, "operator bump");
        assertThat(settings.sessionCapacity()).isEqualTo(250.0);

        svc.reset(keys.sessionCapacity(), Principal.SYSTEM, "revert");

        // RESET fires with ConfigKey.defaultValue() == the booted 100.
        assertThat(settings.sessionCapacity()).isEqualTo(100.0);
    }

    @Test
    @DisplayName("update otr and warning propagate to holder")
    void updateOtrAndWarningPropagateToHolder() {
        var svc = new InMemorySystemConfigService();
        var keys = keys();
        var settings = settings();
        new RateLimitConfigReloader(svc, keys, settings).register();

        svc.set(keys.otrMaxRatio(), 9.0, Principal.SYSTEM, "raise otr");
        svc.set(keys.otrAction(), RateLimitChecker.OtrAction.REJECT, Principal.SYSTEM, "enforce");
        svc.set(keys.warningThresholdPct(), 70.0, Principal.SYSTEM, "warn earlier");

        assertThat(settings.otrMaxRatio()).isEqualTo(9.0);
        assertThat(settings.otrAction()).isEqualTo(RateLimitChecker.OtrAction.REJECT);
        assertThat(settings.warningThresholdPct()).isEqualTo(70.0);
    }

    @Test
    @DisplayName("watch int null new value falls back to key default")
    void watchIntNullNewValueFallsBackToKeyDefault() {
        var keys = keys();
        var settings = settings();
        var capturing = new CapturingConfigService();
        new RateLimitConfigReloader(capturing, keys, settings).register();

        // Mutate the holder away from the default so the fallback is observable.
        settings.setSessionCapacity(999.0);
        long genBefore = settings.generation();

        // Fire the registered listener with a null newValue (REPLAY of a removed
        // overlay can deliver null) — reloader must fall back to key default 100.
        capturing.fire(keys.sessionCapacity(), null);

        assertThat(settings.sessionCapacity())
                .isEqualTo((double) keys.sessionCapacity().defaultValue());
        assertThat(settings.generation()).isEqualTo(genBefore + 1);
    }

    /// Minimal `SystemConfigService` that records the per-key listener so a
    /// test can fire it directly — including with a null `newValue`, which the
    /// real in-memory service never delivers (RESET fires with the default).
    private static final class CapturingConfigService implements SystemConfigService {
        private final Map<ConfigKey<?>, ConfigChangeListener<?>> listeners = new HashMap<>();

        @Override
        public <T> T get(final ConfigKey<T> key) {
            return key.defaultValue();
        }

        @Override
        public <T> CompletableFuture<Void> set(final ConfigKey<T> key, final T value,
                                               final Principal principal, final String reason) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public <T> CompletableFuture<Void> reset(final ConfigKey<T> key,
                                                 final Principal principal, final String reason) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> applyAll(final List<ConfigUpdate<?>> updates,
                                                final Principal principal, final String reason) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public <T> void onChange(final ConfigKey<T> key, final ConfigChangeListener<T> listener) {
            listeners.put(key, listener);
        }

        @Override
        public ConfigSnapshot snapshot() {
            return new ConfigSnapshot() {
                @Override
                public <T> T get(final ConfigKey<T> key) {
                    return key.defaultValue();
                }
            };
        }

        @Override
        public ConfigKeyCatalog catalog() {
            throw new UnsupportedOperationException("not needed for this test");
        }

        @SuppressWarnings("unchecked")
        <T> void fire(final ConfigKey<T> key, final T newValue) {
            ConfigChangeListener<T> listener = (ConfigChangeListener<T>) listeners.get(key);
            listener.onChange(key, key.defaultValue(), newValue, ChangeSource.REPLAY);
        }
    }
}
