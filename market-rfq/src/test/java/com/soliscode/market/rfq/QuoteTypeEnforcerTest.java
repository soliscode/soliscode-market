/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuoteTypeEnforcerTest {

    private RfqCommand commandWithQuoteType(final int quoteType) {
        return new RfqCommand() {
            @Override public int commandType() { return 2; }
            @Override public int sessionId() { return 1; }
            @Override public int side() { return 0; }
            @Override public int timerType() { return 0; }
            @Override public int quoteType() { return quoteType; }
            @Override public long rfqId() { return 1L; }
            @Override public long quoteId() { return 1L; }
            @Override public int instrumentId() { return 1; }
            @Override public long bidPrice() { return 10000L; }
            @Override public long askPrice() { return 10100L; }
            @Override public long bidQuantity() { return 100L; }
            @Override public long askQuantity() { return 100L; }
            @Override public long quantity() { return 100L; }
        };
    }

    @Test
    @DisplayName("should return specified quote type when present")
    void shouldReturnSpecifiedQuoteTypeWhenPresent() {
        QuoteTypeEnforcer enforcer = new QuoteTypeEnforcer(false, 1);
        assertThat(enforcer.enforceQuoteType(commandWithQuoteType(0))).isEqualTo(0);
        assertThat(enforcer.enforceQuoteType(commandWithQuoteType(1))).isEqualTo(1);
    }

    @Test
    @DisplayName("should return default when absent and not required")
    void shouldReturnDefaultWhenAbsentAndNotRequired() {
        QuoteTypeEnforcer enforcer = new QuoteTypeEnforcer(false, 1);
        assertThat(enforcer.enforceQuoteType(commandWithQuoteType(0xFF))).isEqualTo(1);
    }

    @Test
    @DisplayName("should reject when absent and required")
    void shouldRejectWhenAbsentAndRequired() {
        QuoteTypeEnforcer enforcer = new QuoteTypeEnforcer(true, 1);
        assertThat(enforcer.enforceQuoteType(commandWithQuoteType(0xFF))).isEqualTo(-1);
    }

    @Test
    @DisplayName("should accept tradeable quote type when required")
    void shouldAcceptTradeableQuoteTypeWhenRequired() {
        QuoteTypeEnforcer enforcer = new QuoteTypeEnforcer(true, 0);
        assertThat(enforcer.enforceQuoteType(commandWithQuoteType(1))).isEqualTo(1);
    }

    @Test
    @DisplayName("should use default zero when configured")
    void shouldUseDefaultZeroWhenConfigured() {
        QuoteTypeEnforcer enforcer = new QuoteTypeEnforcer(false, 0);
        assertThat(enforcer.enforceQuoteType(commandWithQuoteType(0xFF))).isEqualTo(0);
    }

    @Test
    @DisplayName("a request asks for what it names else for the request default")
    void aRequestAsksForWhatItNamesElseForTheRequestDefault() {
        QuoteTypeEnforcer tradeableByDefault = new QuoteTypeEnforcer(false, 0);
        assertThat(tradeableByDefault.requestedQuoteType(commandWithQuoteType(0xFF))).isEqualTo(1);
        assertThat(tradeableByDefault.requestedQuoteType(commandWithQuoteType(0))).isEqualTo(0);
        assertThat(tradeableByDefault.requestedQuoteType(commandWithQuoteType(1))).isEqualTo(1);

        QuoteTypeEnforcer indicativeByDefault = new QuoteTypeEnforcer(false, 1, 0);
        assertThat(indicativeByDefault.requestedQuoteType(commandWithQuoteType(0xFF))).isEqualTo(0);
        assertThat(indicativeByDefault.requestedQuoteType(commandWithQuoteType(1))).isEqualTo(1);
    }
}
