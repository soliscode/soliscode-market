/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqWindowType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class MutableRfqCommandTest {

    @Test
    @DisplayName("default values are correct")
    void defaultValuesAreCorrect() {
        MutableRfqCommand cmd = new MutableRfqCommand();
        assertThat(cmd.commandType()).isEqualTo(0);
        assertThat(cmd.sessionId()).isEqualTo(0);
        assertThat(cmd.side()).isEqualTo(0);
        assertThat(cmd.timerType()).isEqualTo(0);
        assertThat(cmd.quoteType()).isEqualTo(0xFF);
        assertThat(cmd.rfqId()).isEqualTo(0L);
        assertThat(cmd.quoteId()).isEqualTo(0L);
        assertThat(cmd.instrumentId()).isEqualTo(0);
        assertThat(cmd.bidPrice()).isEqualTo(0L);
        assertThat(cmd.askPrice()).isEqualTo(0L);
        assertThat(cmd.bidQuantity()).isEqualTo(0L);
        assertThat(cmd.askQuantity()).isEqualTo(0L);
        assertThat(cmd.quantity()).isEqualTo(0L);
    }

    @Test
    @DisplayName("fluent setters set all fields")
    void fluentSettersSetAllFields() {
        MutableRfqCommand cmd = new MutableRfqCommand()
                .commandType(1)
                .sessionId(2)
                .side(1)
                .timerType(3)
                .quoteType(4)
                .rfqId(100L)
                .quoteId(200L)
                .instrumentId(5)
                .bidPrice(99_0000L)
                .askPrice(101_0000L)
                .bidQuantity(500L)
                .askQuantity(300L)
                .quantity(800L);

        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.sessionId()).isEqualTo(2);
        assertThat(cmd.side()).isEqualTo(1);
        assertThat(cmd.timerType()).isEqualTo(3);
        assertThat(cmd.quoteType()).isEqualTo(4);
        assertThat(cmd.rfqId()).isEqualTo(100L);
        assertThat(cmd.quoteId()).isEqualTo(200L);
        assertThat(cmd.instrumentId()).isEqualTo(5);
        assertThat(cmd.bidPrice()).isEqualTo(99_0000L);
        assertThat(cmd.askPrice()).isEqualTo(101_0000L);
        assertThat(cmd.bidQuantity()).isEqualTo(500L);
        assertThat(cmd.askQuantity()).isEqualTo(300L);
        assertThat(cmd.quantity()).isEqualTo(800L);
    }

    @Test
    @DisplayName("fluent setters return same instance for chaining")
    void fluentSettersReturnSameInstanceForChaining() {
        MutableRfqCommand cmd = new MutableRfqCommand();
        assertThat(cmd.commandType(1)).isSameAs(cmd);
        assertThat(cmd.sessionId(1)).isSameAs(cmd);
        assertThat(cmd.side(1)).isSameAs(cmd);
        assertThat(cmd.timerType(1)).isSameAs(cmd);
        assertThat(cmd.quoteType(1)).isSameAs(cmd);
        assertThat(cmd.rfqId(1L)).isSameAs(cmd);
        assertThat(cmd.quoteId(1L)).isSameAs(cmd);
        assertThat(cmd.instrumentId(1)).isSameAs(cmd);
        assertThat(cmd.bidPrice(1L)).isSameAs(cmd);
        assertThat(cmd.askPrice(1L)).isSameAs(cmd);
        assertThat(cmd.bidQuantity(1L)).isSameAs(cmd);
        assertThat(cmd.askQuantity(1L)).isSameAs(cmd);
        assertThat(cmd.quantity(1L)).isSameAs(cmd);
    }

    @Test
    @DisplayName("reset clears all fields and restores quote type default")
    void resetClearsAllFieldsAndRestoresQuoteTypeDefault() {
        MutableRfqCommand cmd = new MutableRfqCommand()
                .commandType(5)
                .sessionId(7)
                .quoteType(8)
                .rfqId(999L)
                .bidPrice(50_0000L);

        cmd.reset();

        assertThat(cmd.commandType()).isEqualTo(0);
        assertThat(cmd.sessionId()).isEqualTo(0);
        assertThat(cmd.quoteType()).isEqualTo(0xFF);
        assertThat(cmd.rfqId()).isEqualTo(0L);
        assertThat(cmd.bidPrice()).isEqualTo(0L);
    }

    /// ADR 065 (T-0310): the replay fields are set, kept by reference, and cleared by a reset.
    @Test
    @DisplayName("the replay fields are set and a reset clears them")
    void theReplayFieldsAreSetAndAResetClearsThem() {
        RfqInstrumentTerms terms = new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.COVER, true,
                0L, RfqQuoteLife.PAST_CLOSE, 5, 1, 0, false, false, RfqWindowType.TIMER, 1_000L, 0,
                RfqInstrumentTerms.LISTED, List.of("D1"));
        RfqRunSettings settings = new RfqRunSettings(0, 1, 1, 0, 1, 1L, 0L, 1L, 0, 0, 1L, false, false, 0, 0, false,
                0, 1, 0, 0.0, 0.0, false, false, 0, -1, 1L, true, 0);
        StringBuilder clientId = new StringBuilder("Q1");
        MutableRfqCommand cmd = new MutableRfqCommand()
                .clientId(clientId).quoteClientId("DQ1").compId("DEALER1").firmDeals(true).instrumentTerms(terms)
                .dealerFirms(new int[] {2, 5}, new boolean[] {true, false}, new boolean[] {false, true})
                .relationships(true, new int[] {2})
                .riskAnswer(99L, RfqCommand.RISK_DEALER_BLOCKED, "blocked")
                .blockedScope(RfqCommand.BLOCKED_SCOPE_FIRM, 5)
                .runSettings(settings)
                .addLine(11L).lineInstrumentTerms(0, terms);

        assertThat(cmd.clientId()).isSameAs(clientId);
        assertThat(cmd.quoteClientId()).hasToString("DQ1");
        assertThat(cmd.compId()).hasToString("DEALER1");
        assertThat(cmd.firmDeals()).isTrue();
        assertThat(cmd.instrumentTerms()).isSameAs(terms);
        assertThat(cmd.lineInstrumentTerms(0)).isSameAs(terms);
        assertThat(cmd.dealerFirmCount()).isEqualTo(2);
        assertThat(cmd.dealerFirmId(1)).isEqualTo(5);
        assertThat(cmd.dealerFirmDeals(1)).isFalse();
        assertThat(cmd.dealerFirmMayBeAsked(1)).isTrue();
        assertThat(cmd.relationshipsRestricted()).isTrue();
        assertThat(cmd.allowedDealerFirmCount()).isEqualTo(1);
        assertThat(cmd.allowedDealerFirm(0)).isEqualTo(2);
        assertThat(cmd.checkId()).isEqualTo(99L);
        assertThat(cmd.riskVerdict()).isEqualTo(RfqCommand.RISK_DEALER_BLOCKED);
        assertThat(cmd.riskText()).isEqualTo("blocked");
        assertThat(cmd.blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_FIRM);
        assertThat(cmd.blockedScopeId()).isEqualTo(5);
        assertThat(cmd.runSettings()).isSameAs(settings);

        cmd.reset();
        assertThat(cmd.clientId()).isEmpty();
        assertThat(cmd.quoteClientId()).isEmpty();
        assertThat(cmd.compId()).isEmpty();
        assertThat(cmd.firmDeals()).isFalse();
        assertThat(cmd.instrumentTerms()).isNull();
        assertThat(cmd.dealerFirmCount()).isZero();
        assertThat(cmd.relationshipsRestricted()).isFalse();
        assertThat(cmd.allowedDealerFirmCount()).isZero();
        assertThat(cmd.checkId()).isZero();
        assertThat(cmd.riskVerdict()).isEqualTo(RfqCommand.RISK_PASS);
        assertThat(cmd.riskText()).isEmpty();
        assertThat(cmd.blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_NONE);
        assertThat(cmd.blockedScopeId()).isZero();
        assertThat(cmd.runSettings()).isNull();
        assertThat(cmd.addLine(12L).lineInstrumentTerms(0)).as("a reused line starts without terms").isNull();
    }

    @Test
    @DisplayName("dealer firms facts of different lengths are refused")
    void dealerFirmsFactsOfDifferentLengthsAreRefused() {
        MutableRfqCommand cmd = new MutableRfqCommand();
        assertThatThrownBy(() -> cmd.dealerFirms(new int[] {1}, new boolean[0], new boolean[] {true}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cmd.dealerFirms(new int[] {1}, new boolean[] {true}, new boolean[0]))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
