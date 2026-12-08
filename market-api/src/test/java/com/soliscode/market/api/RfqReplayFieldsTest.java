/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 065 (T-0310): the fields that make the RFQ engine replayable default to none on a command and an
/// event that does not give them, and an RFQ's instrument terms keep their own copy of the dealer list.
@Tag("unit")
class RfqReplayFieldsTest {

    @Test
    @DisplayName("a command that gives none of the replay fields reads them as none")
    void aCommandThatGivesNoneOfTheReplayFieldsReadsThemAsNone() {
        RfqCommand command = new PlainCommand();

        assertThat(command.clientId()).hasToString("");
        assertThat(command.quoteClientId()).hasToString("");
        assertThat(command.compId()).hasToString("");
        assertThat(command.firmDeals()).isFalse();
        assertThat(command.instrumentTerms()).isNull();
        assertThat(command.dealerFirmCount()).isZero();
        assertThat(command.relationshipsRestricted()).isFalse();
        assertThat(command.allowedDealerFirmCount()).isZero();
        assertThat(command.checkId()).isZero();
        assertThat(command.riskVerdict()).isEqualTo(RfqCommand.RISK_PASS);
        assertThat(command.riskText()).isEmpty();
        assertThat(command.blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_NONE);
        assertThat(command.blockedScopeId()).isZero();
        assertThat(command.runSettings()).isNull();
        assertThatThrownBy(() -> command.lineInstrumentTerms(0)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> command.dealerFirmId(0)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> command.dealerFirmDeals(0)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> command.dealerFirmMayBeAsked(0)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> command.allowedDealerFirm(0)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    @DisplayName("an event that gives none of the replay fields reads them as none")
    void anEventThatGivesNoneOfTheReplayFieldsReadsThemAsNone() {
        RfqEvent event = new PlainEvent();

        assertThat(event.checkId()).isZero();
        assertThat(event.commandSeqNo()).isZero();
        assertThat(event.venueId()).isZero();
        assertThat(event.clientIdKind()).isZero();
        assertThat(event.firmId()).isZero();
        assertThat(event.counterpartySide()).isZero();
        assertThat(event.counterpartyPrice()).isZero();
        assertThat(event.counterpartyQuantity()).isZero();
        assertThat(event.counterpartyFirmId()).isZero();
        assertThat(event.counterpartyAccountId()).isZero();
    }

    @Test
    @DisplayName("the risk answer is command type 14 and the records have their own event types")
    void theRiskAnswerIsCommandType14AndTheRecordsHaveTheirOwnEventTypes() {
        assertThat(RfqCommandType.RISK_ANSWER.wireValue()).isEqualTo(14);
        assertThat(List.of(RfqEvent.PARTICIPANT, RfqEvent.RFQ_CONTEXT, RfqEvent.RISK_CHECK, RfqEvent.RISK_RESOLVED))
                .containsExactly(16, 17, 18, 19);
    }

    @Test
    @DisplayName("instrument terms keep their own copy of the dealer list ")
    void instrumentTermsKeepTheirOwnCopyOfTheDealerList() {
        List<String> compIds = new ArrayList<>(List.of("D1", "D2"));
        RfqInstrumentTerms terms = new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.TRADED_AWAY,
                true, 0L, RfqQuoteLife.PAST_CLOSE, 5, 1, 0, false, false, RfqWindowType.TIMER, 1_000L, 0,
                RfqInstrumentTerms.LISTED, compIds);
        compIds.add("D3");

        assertThat(terms.dealerCompIds()).containsExactly("D1", "D2");
    }

    /// A command implementing only what every command must.
    private static final class PlainCommand implements RfqCommand {
        @Override public int commandType() { return 1; }
        @Override public int sessionId() { return 0; }
        @Override public int side() { return 0; }
        @Override public int timerType() { return 0; }
        @Override public int quoteType() { return 0xFF; }
        @Override public long rfqId() { return 0L; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 0; }
        @Override public long bidPrice() { return 0L; }
        @Override public long askPrice() { return 0L; }
        @Override public long bidQuantity() { return 0L; }
        @Override public long askQuantity() { return 0L; }
        @Override public long quantity() { return 0L; }
    }

    /// An event implementing only what every event must.
    private static final class PlainEvent implements RfqEvent {
        @Override public int eventType() { return RfqEvent.RFQ_ENDED; }
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long rfqId() { return 0L; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 0; }
        @Override public int side() { return 0; }
        @Override public long price() { return 0L; }
        @Override public long quantity() { return 0L; }
    }
}
