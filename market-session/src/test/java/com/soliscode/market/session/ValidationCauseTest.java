/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.RfqRiskCheck;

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

    /// T-0425: each refusal text the validator sends, with the cause its reject code is told from.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Kill switch active: order entry blocked|KILL_SWITCH_ACTIVE",
        "Firm suspended|KILL_SWITCH_ACTIVE",
        "Breach level: firm 7 halted|BREACH_LEVEL",
        "Breach level: firm 7: new orders refused|BREACH_LEVEL",
        "Breach level: firm 7 throttled|BREACH_LEVEL",
        "Instrument does not allow order entry in current trading mode|WRONG_TRADING_PHASE",
        "Instrument not available for trading: HALTED|WRONG_TRADING_PHASE",
        "Instrument halted|WRONG_TRADING_PHASE",
        "Instrument suspended|WRONG_TRADING_PHASE",
        "Market not open for trading|WRONG_TRADING_PHASE",
        "Order type not permitted in current market phase: PRE_OPEN|WRONG_TRADING_PHASE",
        "Auction TIF not valid in current trading phase|WRONG_TRADING_PHASE",
        "Peg orders not permitted in current market phase|WRONG_TRADING_PHASE",
        "Auction freeze in effect|AUCTION_FREEZE",
        "Unsupported TimeInForce|UNSUPPORTED_TIME_IN_FORCE",
        "GTD expiry exceeds max-gtd-days limit|UNSUPPORTED_TIME_IN_FORCE",
        "Unknown instrument|UNKNOWN_SYMBOL",
        "Peg orders not enabled|UNSUPPORTED_PEG_TYPE",
        "Peg type not supported on this instrument|UNSUPPORTED_PEG_TYPE",
        "Peg orders do not support IOC or FOK|INCOHERENT_TIF_ORDTYPE",
        "Peg not supported for this order type|INCOHERENT_TIF_ORDTYPE",
        "MOO requires no Price|INCOHERENT_TIF_ORDTYPE",
        "MOC requires no Price|INCOHERENT_TIF_ORDTYPE",
        "LOO requires Price|INCOHERENT_TIF_ORDTYPE",
        "LOC requires Price|INCOHERENT_TIF_ORDTYPE",
        "MinQty not permitted for market orders|INCOHERENT_TIF_ORDTYPE",
        "MaxFloor not permitted for IOC orders|INCOHERENT_TIF_ORDTYPE",
        "Price required for this order type|MISSING_REQUIRED_PRICE",
        "PDI ExecInst incompatible with order type|UNSUPPORTED_EXEC_INST",
        "GTD expiry is in the past|VALIDATION_FAILED"})
    @DisplayName("each refusal is told its cause")
    void eachRefusalIsToldItsCause(final String text, final RejectCause cause) {
        assertThat(ValidationCauses.infer(text)).isEqualTo(cause);
    }

    @Test
    @DisplayName("a dealer limit refusal exceeds limit")
    void aDealerLimitRefusalExceedsLimit() {
        assertThat(ValidationCauses.infer(RfqRiskCheck.DEALER_LIMIT_TEXT)).isEqualTo(RejectCause.EXCEEDS_LIMIT);
    }
}
