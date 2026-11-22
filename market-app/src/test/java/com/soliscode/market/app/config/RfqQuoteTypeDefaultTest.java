/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.rfq.QuoteTypeEnforcer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0280: `market.rfq.quote-type.default-value` gives a Quote without QuoteType (tag 537)
/// market-rfq's codes: 0 indicative, 1 tradeable. Left out, it is TRADEABLE.
@Tag("unit")
class RfqQuoteTypeDefaultTest {

    private static final int ABSENT = 0xFF;

    @Test
    @DisplayName("indicative gives code 0")
    void indicativeGivesCode0() {
        assertThat(defaultFor(new RfqProperties.QuoteType(RfqProperties.QuoteType.QuoteTypeDefault.INDICATIVE)))
                .isZero();
    }

    @Test
    @DisplayName("tradeable gives code 1")
    void tradeableGivesCode1() {
        assertThat(defaultFor(new RfqProperties.QuoteType(RfqProperties.QuoteType.QuoteTypeDefault.TRADEABLE)))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("left out is tradeable")
    void leftOutIsTradeable() {
        assertThat(defaultFor(null)).isEqualTo(1);
    }

    @Test
    @DisplayName("a quote that states its type keeps it")
    void aQuoteThatStatesItsTypeKeepsIt() {
        QuoteTypeEnforcer enforcer = new RfqConfiguration().quoteTypeEnforcer(rfq(null), false, "TRADEABLE");
        assertThat(enforcer.enforceQuoteType(quote(0))).isZero();
        assertThat(enforcer.enforceQuoteType(quote(1))).isEqualTo(1);
    }

    /// T-0304: `market.rfq.quote-type.require-dealer-specification=true` refuses a Quote without
    /// QuoteType (the enforcer answers -1, "QuoteType required"); one that states it is kept.
    @Test
    @DisplayName("requiring the type refuses a quote without")
    void requiringTheTypeRefusesAQuoteWithout() {
        QuoteTypeEnforcer enforcer = new RfqConfiguration().quoteTypeEnforcer(rfq(null), true, "TRADEABLE");
        assertThat(enforcer.enforceQuoteType(quote(ABSENT))).isNegative();
        assertThat(enforcer.enforceQuoteType(quote(1))).isEqualTo(1);
    }

    /// T-0342: `market.rfq.quote-type.request-default` gives what a QuoteRequest without QuoteType
    /// asks for; a value that is neither type stops the bean.
    @Test
    @DisplayName("the request default gives what a request without quote type asks for")
    void theRequestDefaultGivesWhatARequestWithoutQuoteTypeAsksFor() {
        assertThat(new RfqConfiguration().quoteTypeEnforcer(rfq(null), false, "TRADEABLE")
                .requestedQuoteType(quote(ABSENT))).isEqualTo(1);
        assertThat(new RfqConfiguration().quoteTypeEnforcer(rfq(null), false, "INDICATIVE")
                .requestedQuoteType(quote(ABSENT))).isZero();
        assertThat(new RfqConfiguration().quoteTypeEnforcer(rfq(null), false, "indicative")
                .requestedQuoteType(quote(ABSENT))).as("as leniently as default-value").isZero();
        assertThatThrownBy(() -> new RfqConfiguration().quoteTypeEnforcer(rfq(null), false, "FIRM"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.rfq.quote-type.request-default");
    }

    private static int defaultFor(final RfqProperties.QuoteType quoteType) {
        return new RfqConfiguration().quoteTypeEnforcer(rfq(quoteType), false, "TRADEABLE")
                .enforceQuoteType(quote(ABSENT));
    }

    private static RfqProperties rfq(final RfqProperties.QuoteType quoteType) {
        return new RfqProperties(true, 0, 0, null, quoteType, null, null, null, 0, null);
    }

    private static RfqCommand quote(final int quoteType) {
        RfqCommand command = mock(RfqCommand.class);
        when(command.quoteType()).thenReturn(quoteType);
        return command;
    }
}
