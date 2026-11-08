package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("constructor seeds all getters generation zero")
    void constructorSeedsAllGettersGenerationZero() {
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
    @DisplayName("set session capacity updates getter bumps generation by one")
    void setSessionCapacityUpdatesGetterBumpsGenerationByOne() {
        long before = settings.generation();
        settings.setSessionCapacity(111.0);
        assertThat(settings.sessionCapacity()).isEqualTo(111.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("set session refill per second updates getter bumps generation by one")
    void setSessionRefillPerSecondUpdatesGetterBumpsGenerationByOne() {
        long before = settings.generation();
        settings.setSessionRefillPerSecond(222.0);
        assertThat(settings.sessionRefillPerSecond()).isEqualTo(222.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("set firm capacity updates getter bumps generation by one")
    void setFirmCapacityUpdatesGetterBumpsGenerationByOne() {
        long before = settings.generation();
        settings.setFirmCapacity(333.0);
        assertThat(settings.firmCapacity()).isEqualTo(333.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("set firm refill per second updates getter bumps generation by one")
    void setFirmRefillPerSecondUpdatesGetterBumpsGenerationByOne() {
        long before = settings.generation();
        settings.setFirmRefillPerSecond(444.0);
        assertThat(settings.firmRefillPerSecond()).isEqualTo(444.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("set otr max ratio updates getter bumps generation by one")
    void setOtrMaxRatioUpdatesGetterBumpsGenerationByOne() {
        long before = settings.generation();
        settings.setOtrMaxRatio(7.5);
        assertThat(settings.otrMaxRatio()).isEqualTo(7.5);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("set otr action updates getter bumps generation by one")
    void setOtrActionUpdatesGetterBumpsGenerationByOne() {
        long before = settings.generation();
        settings.setOtrAction(RateLimitChecker.OtrAction.REJECT);
        assertThat(settings.otrAction()).isEqualTo(RateLimitChecker.OtrAction.REJECT);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("set warning threshold pct updates getter bumps generation by one")
    void setWarningThresholdPctUpdatesGetterBumpsGenerationByOne() {
        long before = settings.generation();
        settings.setWarningThresholdPct(55.0);
        assertThat(settings.warningThresholdPct()).isEqualTo(55.0);
        assertThat(settings.generation()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("bump generation advances generation without changing values")
    void bumpGenerationAdvancesGenerationWithoutChangingValues() {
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
    @DisplayName("successive setters accumulate generation bumps")
    void successiveSettersAccumulateGenerationBumps() {
        settings.setSessionCapacity(1.0);
        settings.setFirmCapacity(2.0);
        settings.setOtrMaxRatio(3.0);
        assertThat(settings.generation()).isEqualTo(3);
    }
}
