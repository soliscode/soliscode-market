package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
    void reload_writesEveryLimitType_throughSystemConfigService() {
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
    void reload_withNullConfig_usesRiskConfigNone() {
        var legacy = new InMemoryConfigProvider();
        var svc = new InMemorySystemConfigService(legacy);
        var reloader = new RiskConfigReloader(svc);

        reloader.reload(null);

        // RiskConfig.NONE has -1 for every limit; the reloader skips
        // non-positive values so the overlay stays at key defaults.
        assertThat(svc.get(RiskKeys.MAX_ORDER_NOTIONAL))
                .isEqualTo(RiskKeys.MAX_ORDER_NOTIONAL.defaultValue());
    }
}
