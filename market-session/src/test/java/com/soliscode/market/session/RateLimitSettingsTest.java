package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [RateLimitSettings] (T-0164): each setter updates its
/// getter and bumps the generation by exactly 1; bumpGeneration advances
/// without mutating any value.
@Tag("unit")
class RateLimitSettingsTest {

    private RateLimitSettings settings;

    @BeforeEach
    void setUp() {
        settings = new RateLimitSettings(
                10.0, 20.0, 30.0, 40.0, 5.0, RateLimitChecker.OtrAction.MONITOR, 90.0);
    }

    @Test
    void constructor_seedsAllGetters_generationZero() {
        assertThat(settings.sessionCapacity()).isEqualTo(10.0);
        assertThat(settings.sessionRefillPerSecond()).isEqualTo(20.0);
        assertThat(settings.firmCapacity()).isEqualTo(30.0);
        assertThat(settings.firmRefillPerSecond()).isEqualTo(40.0);
        assertThat(settings.otrMaxRatio()).isEqualTo(5.0);
        assertThat(settings.otrAction()).isEqualTo(RateLimitChecker.OtrAction.MONITOR);
        assertThat(settings.warningThresholdPct()).isEqualTo(90.0);
        assertThat(settings.generation()).isZero();
    }

    @Test
    void setSessionCapacity_updatesGetter_bumpsGenerationByOne() {
        long before = settings.generation();
        settings.setSessionCapacity(111.0);
        assertThat(settings.sessionCapacity()).isEqualTo(111.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    void setSessionRefillPerSecond_updatesGetter_bumpsGenerationByOne() {
        long before = settings.generation();
        settings.setSessionRefillPerSecond(222.0);
        assertThat(settings.sessionRefillPerSecond()).isEqualTo(222.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    void setFirmCapacity_updatesGetter_bumpsGenerationByOne() {
        long before = settings.generation();
        settings.setFirmCapacity(333.0);
        assertThat(settings.firmCapacity()).isEqualTo(333.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    void setFirmRefillPerSecond_updatesGetter_bumpsGenerationByOne() {
        long before = settings.generation();
        settings.setFirmRefillPerSecond(444.0);
        assertThat(settings.firmRefillPerSecond()).isEqualTo(444.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    void setOtrMaxRatio_updatesGetter_bumpsGenerationByOne() {
        long before = settings.generation();
        settings.setOtrMaxRatio(7.5);
        assertThat(settings.otrMaxRatio()).isEqualTo(7.5);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    void setOtrAction_updatesGetter_bumpsGenerationByOne() {
        long before = settings.generation();
        settings.setOtrAction(RateLimitChecker.OtrAction.REJECT);
        assertThat(settings.otrAction()).isEqualTo(RateLimitChecker.OtrAction.REJECT);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    void setWarningThresholdPct_updatesGetter_bumpsGenerationByOne() {
        long before = settings.generation();
        settings.setWarningThresholdPct(55.0);
        assertThat(settings.warningThresholdPct()).isEqualTo(55.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    void bumpGeneration_advancesGeneration_withoutChangingValues() {
        long before = settings.generation();
        settings.bumpGeneration();
        assertThat(settings.generation()).isEqualTo(before + 1);
        // No value changed.
        assertThat(settings.sessionCapacity()).isEqualTo(10.0);
        assertThat(settings.sessionRefillPerSecond()).isEqualTo(20.0);
        assertThat(settings.firmCapacity()).isEqualTo(30.0);
        assertThat(settings.firmRefillPerSecond()).isEqualTo(40.0);
        assertThat(settings.otrMaxRatio()).isEqualTo(5.0);
        assertThat(settings.otrAction()).isEqualTo(RateLimitChecker.OtrAction.MONITOR);
        assertThat(settings.warningThresholdPct()).isEqualTo(90.0);
    }

    @Test
    void successiveSetters_accumulateGenerationBumps() {
        settings.setSessionCapacity(1.0);
        settings.setFirmCapacity(2.0);
        settings.setOtrMaxRatio(3.0);
        assertThat(settings.generation()).isEqualTo(3);
    }
}
