/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Principal;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.refdata.InMemoryConfigProvider;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 031 Phase 2 migration test — verifies that
/// `RiskConfigReloader.reload(...)` writes each `LimitType`'s value
/// through `SystemConfigService.set(...)` and that the update surfaces
/// to legacy `ConfigProvider` consumers via the bridge.
@Tag("unit")
class RiskConfigReloaderTest {

    @Test
    @DisplayName("reload writes every limit type through system config service")
    void reloadWritesEveryLimitTypeThroughSystemConfigService() {
        var legacy = new InMemoryConfigProvider();
        var svc = new InMemorySystemConfigService(legacy);
        var reloader = new RiskConfigReloader(svc);

        RiskConfig newConfig = new RiskConfig(
                /*maxNetLongPosition*/ 123L,
                /*maxNetShortPosition*/ 456L,
                /*maxGrossPosition*/ 789L,
                /*maxDailyQty*/ 1_000L,
                /*maxDailyNotional*/ 2_000L,
                /*maxOpenExposure*/ 3_000L,
                /*maxFirmOpenExposure*/ 4_000L,
                /*maxOrderNotional*/ 5_000L);

        reloader.reload(newConfig);

        assertThat(svc.get(RiskKeys.MAX_NET_LONG_POSITION)).isEqualTo(123L);
        assertThat(svc.get(RiskKeys.MAX_NET_SHORT_POSITION)).isEqualTo(456L);
        assertThat(svc.get(RiskKeys.MAX_GROSS_POSITION)).isEqualTo(789L);
        assertThat(svc.get(RiskKeys.MAX_DAILY_QTY)).isEqualTo(1_000L);
        assertThat(svc.get(RiskKeys.MAX_DAILY_NOTIONAL)).isEqualTo(2_000L);
        assertThat(svc.get(RiskKeys.MAX_OPEN_EXPOSURE)).isEqualTo(3_000L);
        assertThat(svc.get(RiskKeys.MAX_FIRM_OPEN_EXPOSURE)).isEqualTo(4_000L);
        assertThat(svc.get(RiskKeys.MAX_ORDER_NOTIONAL)).isEqualTo(5_000L);

        // Legacy bridge surfaces values for unmigrated LimitResolver reads.
        assertThat(legacy.getLong(LimitType.MAX_ORDER_NOTIONAL.configKey(), -1L))
                .isEqualTo(5_000L);
        assertThat(legacy.getLong(LimitType.MAX_DAILY_QTY.configKey(), -1L))
                .isEqualTo(1_000L);
    }

    @Test
    @DisplayName("reload with null config uses risk config none")
    void reloadWithNullConfigUsesRiskConfigNone() {
        var legacy = new InMemoryConfigProvider();
        var svc = new InMemorySystemConfigService(legacy);
        var reloader = new RiskConfigReloader(svc);

        reloader.reload(null);

        // RiskConfig.NONE has -1 for every limit; T-0280: each is written as 0, no limit, which is
        // also every key's default.
        assertThat(svc.get(RiskKeys.MAX_ORDER_NOTIONAL)).isEqualTo(RiskKeys.NO_LIMIT);
        assertThat(RiskKeys.MAX_ORDER_NOTIONAL.defaultValue()).isEqualTo(RiskKeys.NO_LIMIT);
    }

    /// T-0280: every limit defaults to 0, no limit, the same as `market.risk.*` left out.
    @Test
    @DisplayName("every limit defaults to no limit")
    void everyLimitDefaultsToNoLimit() {
        for (final var key : RiskKeys.BY_LIMIT_TYPE.values()) {
            assertThat(key.defaultValue()).as(key.name()).isEqualTo(RiskKeys.NO_LIMIT);
        }
    }

    /// T-0280: a limit can be turned off (0) and on again; a reset turns it off, even where the
    /// process was started with the limit set.
    @Test
    @DisplayName("a limit can be turned off and on again and a reset turns it off")
    void aLimitCanBeTurnedOffAndOnAgainAndAResetTurnsItOff() throws Exception {
        var legacy = new InMemoryConfigProvider();
        legacy.set(LimitType.MAX_ORDER_NOTIONAL.configKey(), 5_000L);
        var svc = new InMemorySystemConfigService(legacy);
        var key = RiskKeys.MAX_ORDER_NOTIONAL;
        assertThat(svc.get(key)).isEqualTo(5_000L);

        svc.set(key, RiskKeys.NO_LIMIT, Principal.SYSTEM, "off").get();
        assertThat(svc.get(key)).as("off").isEqualTo(RiskKeys.NO_LIMIT);
        svc.set(key, 7_000L, Principal.SYSTEM, "on").get();
        assertThat(svc.get(key)).as("on again").isEqualTo(7_000L);
        svc.reset(key, Principal.SYSTEM, "reset").get();
        assertThat(svc.get(key)).as("reset").isEqualTo(RiskKeys.NO_LIMIT);

        assertThat(key.validator().validate(RiskKeys.NO_LIMIT, null)).as("0 is accepted")
                .isEqualTo(ValidationResult.OK);
        assertThat(key.validator().validate(-1L, null)).as("-1 is refused").isNotEqualTo(ValidationResult.OK);
    }
}
