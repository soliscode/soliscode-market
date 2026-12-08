/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRunSettings;

import static com.soliscode.market.rfq.RiskFixture.DEALER_A;
import static com.soliscode.market.rfq.RiskFixture.DEALER_B;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 065 (T-0310), box 1: the replay check itself ([RfqReplayCheck]) passes a run its log replays to, and
/// fails one whose journal or state the log does not explain.
@Tag("unit")
class RfqReplayCheckTest {

    @AfterEach
    void endCheck() {
        RfqReplayCheck.end();
    }

    /// A run with a trade on it, under an active check.
    private static RiskFixture tradedRun() {
        RfqReplayCheck.begin();
        RiskFixture f = new RiskFixture(RfqRunSettings.EXECUTION_EXPLICIT);
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, 100_000L);
        f.quote(DEALER_B, 1L, 101_000L);
        f.hit(1L, 1L);
        f.pass(f.lastCheckId());
        return f;
    }

    private static RfqReplayCheck check() {
        RfqReplayCheck check = RfqReplayCheck.end();
        assertThat(check).isNotNull();
        return check;
    }

    @Test
    @DisplayName("a run its command log replays to passes")
    void aRunItsCommandLogReplaysToPasses() {
        RiskFixture f = tradedRun();
        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).hasSize(2);

        assertThatCode(check()::verify).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("an event the replay does not make fails naming the command")
    void anEventTheReplayDoesNotMakeFailsNamingTheCommand() {
        RiskFixture f = tradedRun();
        int at = 0;
        while (f.journal.raw().get(at).eventType() != RfqEvent.QUOTE_PRESENTED) {
            at++;
        }
        RfqEvent shown = f.journal.raw().get(at);
        f.journal.raw().set(at, new RfqEventPublisher.Event(shown.eventType(), shown.targetSessionId(),
                shown.status(), shown.rfqId(), shown.quoteId(), shown.instrumentId(), shown.side(),
                shown.price() + 1, shown.quantity(), 0L, 0L, 0L, 0L, -1, shown.text(), 0L,
                shown.participantId(), 0L, 0, 0L));

        assertThatThrownBy(check()::verify).isInstanceOf(AssertionError.class)
                .hasMessageContaining("differs from the run").hasMessageContaining("RFQ command");
    }

    @Test
    @DisplayName("events the run did not journal fail")
    void eventsTheRunDidNotJournalFail() {
        RiskFixture f = tradedRun();
        f.journal.raw().remove(f.journal.raw().size() - 1);

        assertThatThrownBy(check()::verify).isInstanceOf(AssertionError.class)
                .hasMessageContaining("past the end of the run's journal");
    }

    @Test
    @DisplayName("a state the log does not explain fails with both digests")
    void aStateTheLogDoesNotExplainFailsWithBothDigests() {
        RiskFixture f = tradedRun();
        f.send(RiskFixture.logoff(DEALER_B, false));
        f.send(RiskFixture.logon(DEALER_B, "DLR-B", true, RiskFixture.FIRM_B));
        f.log.entries.remove(f.log.entries.size() - 1); // the second logon: a session, and no event

        assertThatThrownBy(check()::verify).isInstanceOf(AssertionError.class)
                .hasMessageContaining("state differs from the run's").hasMessageContaining("sessions=");
    }

    @Test
    @DisplayName("no check is made outside the extension")
    void noCheckIsMadeOutsideTheExtension() {
        RiskFixture f = new RiskFixture(RfqRunSettings.EXECUTION_EXPLICIT);
        f.logons();

        assertThat(RfqReplayCheck.end()).isNull();
    }
}
