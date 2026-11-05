package com.soliscode.market.app.config;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0308 (Feature 011 Rule RK-4): `market.rfq.risk.dealer-limit-refusal` keeps the quote (the default)
/// or withdraws it; any other value is refused at start-up, naming the key.
@Tag("unit")
class RfqRiskSettingsTest {

    @Test
    void keepQuote_keeps_andWithdrawQuote_withdraws() {
        assertThat(RfqConfiguration.withdrawOnDealerLimit("KEEP_QUOTE")).isFalse();
        assertThat(RfqConfiguration.withdrawOnDealerLimit("WITHDRAW_QUOTE")).isTrue();
    }

    @Test
    void anyOtherValue_isRefused_namingTheKey() {
        assertThatThrownBy(() -> RfqConfiguration.withdrawOnDealerLimit("PULL"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.rfq.risk.dealer-limit-refusal");
    }
}
