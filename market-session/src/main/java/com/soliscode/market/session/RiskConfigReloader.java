package com.soliscode.market.session;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;

/// Runtime reload entry point for global risk limits.
///
/// Phase 2 (Feature 031) migration: writes each `LimitType` through
/// `SystemConfigService.set(...)` with a typed `ConfigKey<Long>` from
/// `RiskKeys.BY_LIMIT_TYPE`. In Topology A the service applies the
/// update purely in memory; in Topology B/C the `CommandLogSystemConfigService`
/// wrapper broadcasts the update to every peer process.
///
/// Back-compat: the legacy `ConfigProvider` reads consumed by
/// `LimitResolver` are mirrored by
/// `InMemorySystemConfigService` (both Topology A and the relay-side
/// overlay in Topology B/C), so pre-migration consumers observe the
/// same values as the typed API.
///
/// Thread safety: each `set()` call returns a `CompletableFuture<Void>`
/// and `reload()` waits up to a bounded timeout for the whole batch.
public final class RiskConfigReloader {

    private static final Logger log = LoggerFactory.getLogger(RiskConfigReloader.class);
    private static final long DEFAULT_TIMEOUT_MS = 5_000L;

    private final SystemConfigService systemConfigService;
    private final long timeoutMs;

    /// Creates a reloader backed by the given typed-key service with a
    /// 5-second default timeout on each `set()` completion.
    ///
    /// @param systemConfigServiceArg the typed-key service
    public RiskConfigReloader(final SystemConfigService systemConfigServiceArg) {
        this(systemConfigServiceArg, DEFAULT_TIMEOUT_MS);
    }

    /// Creates a reloader with an overridden timeout (tests).
    ///
    /// @param systemConfigServiceArg the typed-key service
    /// @param timeoutMsArg           per-set wait bound
    public RiskConfigReloader(final SystemConfigService systemConfigServiceArg, final long timeoutMsArg) {
        this.systemConfigService = systemConfigServiceArg;
        this.timeoutMs = timeoutMsArg;
    }

    /// Applies the given config by writing each `LimitType`'s value
    /// through `SystemConfigService.set(...)`. Logs + swallows exceptions
    /// from any single key (the reloader is best-effort; the caller's
    /// tests verify the visible post-condition).
    ///
    /// @param newConfig the replacement risk configuration
    public void reload(final @Nullable RiskConfig newConfig) {
        RiskConfig effective = newConfig != null ? newConfig : RiskConfig.NONE;
        for (LimitType type : LimitType.values()) {
            ConfigKey<Long> key = RiskKeys.BY_LIMIT_TYPE.get(type);
            if (key == null) {
                log.warn("RiskConfigReloader: no ConfigKey for LimitType {}", type);
                continue;
            }
            long value = effective.limitFor(type);
            if (value <= 0) {
                // Skip non-positive values — the validator would reject
                // them at ingress. Operators communicate "no limit" via
                // absence rather than zero/-1 in the typed API.
                continue;
            }
            String reason = "RiskConfigReloader.reload(" + type + ")";
            CompletableFuture<Void> fut = systemConfigService.set(
                    key, value, Principal.SYSTEM, reason);
            try {
                fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (ExecutionException ex) {
                log.warn("RiskConfigReloader: set {} failed: {}",
                        key.name(), ex.getCause() != null
                                ? ex.getCause().getMessage()
                                : ex.getMessage());
            } catch (TimeoutException ex) {
                log.warn("RiskConfigReloader: set {} timed out", key.name());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                log.warn("RiskConfigReloader: interrupted while setting {}",
                        key.name());
                return;
            }
        }
        log.info("Risk config reloaded via SystemConfigService: {}", effective);
    }
}
