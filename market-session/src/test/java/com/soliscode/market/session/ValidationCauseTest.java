package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.RejectCause;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0264 (Feature 004, Rule-to-OrdRejReason Mapping) — a refusal of an order that exceeds a
/// limit is sent with `RejectCause.EXCEEDS_LIMIT` (`OrdRejReason=3`); the rate limits and the
/// other validation refusals keep theirs.
@Tag("unit")
class ValidationCauseTest {

    @ParameterizedTest
    @ValueSource(strings = {
        PreTradeValidator.PRICE_BELOW_MINIMUM,
        PreTradeValidator.PRICE_ABOVE_MAXIMUM,
        PreTradeValidator.PEG_LIMIT_PRICE_BELOW_MINIMUM,
        PreTradeValidator.PEG_LIMIT_PRICE_ABOVE_MAXIMUM,
        PreTradeValidator.PRICE_OUTSIDE_BAND,
        PreTradeValidator.QUANTITY_BELOW_MINIMUM,
        PreTradeValidator.QUANTITY_ABOVE_MAXIMUM,
        PreTradeValidator.ORDER_NOTIONAL_EXCEEDED,
        PreTradeValidator.OPEN_EXPOSURE_EXCEEDED,
        PreTradeValidator.FIRM_OPEN_EXPOSURE_EXCEEDED,
        PreTradeValidator.POSITION_LIMIT_EXCEEDED,
        PreTradeValidator.DAILY_VOLUME_EXCEEDED,
        "Maximum resting order count exceeded: session",
        "Maximum resting order count exceeded: firm",
        "Maximum resting order count exceeded: venue"})
    @DisplayName("a limit refusal exceeds limit")
    void aLimitRefusalExceedsLimit(final String text) {
        assertThat(ValidationCauses.infer(text)).isEqualTo(RejectCause.EXCEEDS_LIMIT);
        assertThat(new FixSpecRejectCodeMapper().ordRejReason(ValidationCauses.infer(text)))
                .isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Rate limit exceeded: session message rate",
        "Rate limit exceeded: firm message rate",
        "Rate limit exceeded: order-to-trade ratio 12.5",
        "Price not a multiple of tick size",
        "Quantity not a multiple of lot size",
        "MinQty exceeds order quantity",
        "Price must not be negative",
        "Participant not authorized for instrument"})
    @DisplayName("other refusals are not limit refusals")
    void otherRefusalsAreNotLimitRefusals(final String text) {
        assertThat(ValidationCauses.infer(text)).isEqualTo(RejectCause.VALIDATION_FAILED);
    }
}
