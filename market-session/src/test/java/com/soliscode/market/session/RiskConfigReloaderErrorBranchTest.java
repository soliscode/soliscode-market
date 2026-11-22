/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigChangeListener;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigSnapshot;
import com.soliscode.market.api.ConfigUpdate;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/// Unit tests for [RiskConfigReloader] error-handling branches (T-0164):
/// a failed `set()` future and a timed-out `set()` future are both logged
/// and swallowed so `reload()` proceeds to completion without throwing.
@Tag("unit")
class RiskConfigReloaderErrorBranchTest {

    private static RiskConfig fullConfig() {
        return new RiskConfig(10L, 20L, 30L, 40L, 50L, 60L, 70L, 80L);
    }

    @Test
    @DisplayName("reload swallows execution exception from failed future")
    void reloadSwallowsExecutionExceptionFromFailedFuture() {
        var svc = new StubConfigService(StubMode.FAIL);
        var reloader = new RiskConfigReloader(svc, 1_000L);

        assertThatCode(() -> reloader.reload(fullConfig())).doesNotThrowAnyException();
        // Every positive LimitType was attempted despite each failing.
        assertThat(svc.setCount).isEqualTo(LimitType.values().length);
    }

    @Test
    @DisplayName("reload swallows timeout from never completing future")
    void reloadSwallowsTimeoutFromNeverCompletingFuture() {
        var svc = new StubConfigService(StubMode.HANG);
        var reloader = new RiskConfigReloader(svc, 1L);

        assertThatCode(() -> reloader.reload(fullConfig())).doesNotThrowAnyException();
        assertThat(svc.setCount).isEqualTo(LimitType.values().length);
    }

    @Test
    @DisplayName("reload of no limits sets every key")
    void reloadOfNoLimitsSetsEveryKey() {
        var svc = new StubConfigService(StubMode.OK);
        var reloader = new RiskConfigReloader(svc, 1_000L);

        // T-0280: RiskConfig.NONE has -1 for every limit; each is written as 0, which turns it off.
        reloader.reload(null);

        assertThat(svc.setCount).isEqualTo(LimitType.values().length);
    }

    private enum StubMode { OK, FAIL, HANG }

    /// Minimal `SystemConfigService` whose `set()` returns a controllable
    /// future to drive the reloader's catch branches.
    private static final class StubConfigService implements SystemConfigService {
        private final StubMode mode;
        private int setCount;

        StubConfigService(final StubMode modeArg) {
            this.mode = modeArg;
        }

        @Override
        public <T> T get(final ConfigKey<T> key) {
            return key.defaultValue();
        }

        @Override
        public <T> CompletableFuture<Void> set(final ConfigKey<T> key, final T value,
                                               final Principal principal, final String reason) {
            setCount++;
            return switch (mode) {
                case OK -> CompletableFuture.completedFuture(null);
                case FAIL -> CompletableFuture.failedFuture(
                        new IllegalStateException("rejected by validator"));
                case HANG -> new CompletableFuture<>(); // never completes
            };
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
    }
}
