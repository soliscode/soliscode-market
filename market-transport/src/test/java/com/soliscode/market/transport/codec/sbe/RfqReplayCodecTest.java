/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.util.List;

import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.transport.codec.sbe.generated.RfqCommandDecoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 065 (T-0310): every field schema version 19 adds survives the RFQ command log and event journal:
/// the clients' ids, a logon's participant facts, an RFQ's instrument terms and dealer facts, the risk
/// answer, the start command's run settings, and the journal-only records.
@Tag("unit")
class RfqReplayCodecTest {

    private static final String MAX_CLIENT_ID = "Q".repeat(RfqCommand.MAX_CLIENT_ID_LENGTH);
    private static final String MAX_COMP_ID = "C".repeat(RfqCommand.MAX_COMP_ID_LENGTH);

    private final RfqCommandCodec commands = new RfqCommandCodec();
    private final RfqEventCodec events = new RfqEventCodec();
    private final ExpandableArrayBuffer buffer = new ExpandableArrayBuffer(64);

    private static RfqInstrumentTerms listed(final List<String> compIds) {
        return new RfqInstrumentTerms(RfqDisclosure.POST_TRADE, RfqDealerFeedback.BEST, false, 250L,
                RfqQuoteLife.END_AT_CLOSE, 7, 2, 3, true, true, RfqWindowType.FIRST_RESPONSE, 15_500L, 4,
                RfqInstrumentTerms.LISTED, compIds);
    }

    private static RfqInstrumentTerms every() {
        return new RfqInstrumentTerms(RfqDisclosure.FULL_DISCLOSURE, RfqDealerFeedback.NONE, true, 0L,
                RfqQuoteLife.PAST_CLOSE, 5, 1, 0, false, false, RfqWindowType.TIMER, 30_000L, 0,
                RfqInstrumentTerms.EVERY_DEALER, List.of());
    }

    private static RfqCommandCodec.Facts facts(final String clientId, final String quoteClientId, final String compId,
            final boolean firmDeals, final RfqInstrumentTerms terms, final List<RfqCommandCodec.DealerFirm> firms,
            final boolean restricted, final List<Integer> allowed) {
        return new RfqCommandCodec.Facts(clientId, quoteClientId, compId, firmDeals, terms, firms, restricted, allowed,
                0L, RfqCommand.RISK_PASS, "", RfqCommand.BLOCKED_SCOPE_NONE, 0, null);
    }

    private static RfqCommandCodec.Logged command(final int type, final List<Integer> named,
            final List<RfqCommandCodec.Line> lines, final RfqCommandCodec.Facts facts) {
        return new RfqCommandCodec.Logged(type, 3, 0, 0, 1, 42L, 0L, 9, 0L, 0L, 0L, 0L, 1_000L, 0L, 0, 0L, 12, 7L,
                1_700_000_000_000L, 4, named, 31, lines, RfqCommand.RESPONSE_SIDE_NONE, facts);
    }

    private RfqCommandCodec.Logged roundTrip(final RfqCommandCodec.Logged in) {
        int length = commands.encode(in, in.seqNo(), in.timestampMs(), buffer, 5);
        assertThat(length).as("the length computed beforehand").isEqualTo(RfqCommandCodec.length(in));
        RfqCommandCodec.Logged out = commands.decode(buffer, 5, length);
        assertThat(out).isEqualTo(in);
        return out;
    }

    @Test
    @DisplayName("a quote request round trips with its ids terms dealer list firms and relationships")
    void aQuoteRequestRoundTripsWithItsIdsTermsDealerListFirmsAndRelationships() {
        RfqCommandCodec.Logged in = command(RfqCommandType.QUOTE_REQUEST.wireValue(), List.of(2, 5), List.of(),
                facts(MAX_CLIENT_ID, "", "", false, listed(List.of("DEALER1", MAX_COMP_ID, "")),
                        List.of(new RfqCommandCodec.DealerFirm(2, true, true),
                                new RfqCommandCodec.DealerFirm(5, true, false),
                                new RfqCommandCodec.DealerFirm(8, false, true)),
                        true, List.of(2, 8)));

        RfqCommandCodec.Logged out = roundTrip(in);

        assertThat(out.clientId()).isEqualTo(MAX_CLIENT_ID);
        RfqInstrumentTerms terms = out.instrumentTerms();
        assertThat(terms).isNotNull();
        assertThat(terms.dealerListKind()).isEqualTo(RfqInstrumentTerms.LISTED);
        assertThat(terms.dealerCompIds()).containsExactly("DEALER1", MAX_COMP_ID, "");
        assertThat(terms.windowDurationMs()).isEqualTo(15_500L);
        assertThat(out.dealerFirmCount()).isEqualTo(3);
        assertThat(out.dealerFirmId(1)).isEqualTo(5);
        assertThat(out.dealerFirmDeals(2)).isFalse();
        assertThat(out.dealerFirmMayBeAsked(1)).isFalse();
        assertThat(out.relationshipsRestricted()).isTrue();
        assertThat(out.allowedDealerFirmCount()).isEqualTo(2);
        assertThat(out.allowedDealerFirm(1)).isEqualTo(8);
        assertThat(out.runSettings()).isNull();
    }

    @Test
    @DisplayName("a restricted requester with no allowed firm keeps the empty set")
    void aRestrictedRequesterWithNoAllowedFirmKeepsTheEmptySet() {
        RfqCommandCodec.Logged out = roundTrip(command(RfqCommandType.QUOTE_REQUEST.wireValue(), List.of(),
                List.of(), facts("", "", "", false, every(), List.of(), true, List.of())));

        assertThat(out.relationshipsRestricted()).isTrue();
        assertThat(out.allowedDealerFirmCount()).isZero();
        assertThat(out.clientId()).isEmpty();
        assertThat(out.instrumentTerms()).isEqualTo(every());
    }

    @Test
    @DisplayName("a list keeps each lines terms and a line without terms reads none")
    void aListKeepsEachLinesTermsAndALineWithoutTermsReadsNone() {
        List<RfqCommandCodec.Line> lines = List.of(
                new RfqCommandCodec.Line(11L, 9, 0, 1_000L, 0L, 1, 31, List.of(2), 1, listed(List.of("D1", "D2"))),
                new RfqCommandCodec.Line(12L, 10, 1, 2_000L, 0L, 0xFF, 0, List.of(), 2, null),
                new RfqCommandCodec.Line(13L, 12, 2, 3_000L, 0L, 0, 0, List.of(), 3, every()));
        RfqCommandCodec.Logged in = command(RfqCommandType.QUOTE_REQUEST.wireValue(), List.of(), lines,
                facts("LIST-1", "", "", false, null, List.of(new RfqCommandCodec.DealerFirm(2, true, true)),
                        false, List.of()));

        RfqCommandCodec.Logged out = roundTrip(in);

        assertThat(out.instrumentTerms()).isNull();
        assertThat(out.lineInstrumentTerms(0)).isEqualTo(listed(List.of("D1", "D2")));
        assertThat(out.lineInstrumentTerms(1)).isNull();
        assertThat(out.lineInstrumentTerms(2)).isEqualTo(every());
        assertThat(out.lineNamedDealer(0, 0)).isEqualTo(2);
    }

    @Test
    @DisplayName("a session up round trips with the participants CompID firm dealing and account")
    void aSessionUpRoundTripsWithTheParticipantsCompIdFirmDealingAndAccount() {
        RfqCommandCodec.Logged out = roundTrip(command(RfqCommandType.SESSION_UP.wireValue(), List.of(), List.of(),
                facts("", "", MAX_COMP_ID, true, null, List.of(), false, List.of())));

        assertThat(out.compId()).isEqualTo(MAX_COMP_ID);
        assertThat(out.firmDeals()).isTrue();
        assertThat(out.firmId()).isEqualTo(4);
        assertThat(out.accountId()).isEqualTo(31);
    }

    @Test
    @DisplayName("a cancel and a status request keep the dealers own quote id")
    void aCancelAndAStatusRequestKeepTheDealersOwnQuoteId() {
        RfqCommandCodec.Logged cancel = roundTrip(command(RfqCommandType.QUOTE_CANCEL.wireValue(), List.of(),
                List.of(), facts("", "DQ-77", "", false, null, List.of(), false, List.of())));
        RfqCommandCodec.Logged status = roundTrip(command(RfqCommandType.STATUS_REQUEST.wireValue(), List.of(),
                List.of(), facts("STATUS-9", MAX_CLIENT_ID, "", false, null, List.of(), false, List.of())));

        assertThat(cancel.quoteClientId()).isEqualTo("DQ-77");
        assertThat(cancel.clientId()).isEmpty();
        assertThat(status.clientId()).isEqualTo("STATUS-9");
        assertThat(status.quoteClientId()).isEqualTo(MAX_CLIENT_ID);
    }

    @Test
    @DisplayName("a risk answer round trips with its check verdict text and blocked scope")
    void aRiskAnswerRoundTripsWithItsCheckVerdictTextAndBlockedScope() {
        RfqCommandCodec.Facts answer = new RfqCommandCodec.Facts("", "", "", false, null, List.of(), false,
                List.of(), (123L << 16) | 2, RfqCommand.RISK_DEALER_BLOCKED, "Quote no longer active — blocked",
                RfqCommand.BLOCKED_SCOPE_ACCOUNT, 77, null);

        RfqCommandCodec.Logged out = roundTrip(command(RfqCommandType.RISK_ANSWER.wireValue(), List.of(), List.of(),
                answer));

        assertThat(out.commandType()).isEqualTo(14);
        assertThat(out.checkId()).isEqualTo((123L << 16) | 2);
        assertThat(out.riskVerdict()).isEqualTo(RfqCommand.RISK_DEALER_BLOCKED);
        assertThat(out.riskText()).isEqualTo("Quote no longer active — blocked");
        assertThat(out.blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_ACCOUNT);
        assertThat(out.blockedScopeId()).isEqualTo(77);
    }

    @Test
    @DisplayName("the start command round trips with every run setting")
    void theStartCommandRoundTripsWithEveryRunSetting() {
        roundTripsAsStartCommand(new RfqRunSettings(RfqRunSettings.RESTART_REBUILD, 512, 64, 3, 128, 120L, 2L,
                120_000L, 10, 5, 2_000L, true, false, RfqRunSettings.QUANTITY_MINIMUM,
                RfqRunSettings.EXECUTION_AUTO_BEST, true, 0, 1, RfqRunSettings.SELECTION_WEIGHTED, 0.7, 0.3, true,
                true, 20, -1, 1_000L, true, RfqRunSettings.DEALER_LIMIT_WITHDRAW_QUOTE));
        // Every flag the other way.
        roundTripsAsStartCommand(new RfqRunSettings(RfqRunSettings.RESTART_END, 16, 8, 0, 16, 60L, 0L,
                60_000L, 0, 0, 1_000L, false, true, RfqRunSettings.QUANTITY_MINIMUM,
                RfqRunSettings.EXECUTION_EXPLICIT, false, 1, 0, RfqRunSettings.SELECTION_BEST_PRICE, 0d, 0d, false,
                false, 0, 0, Long.MAX_VALUE, false, RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE));
    }

    private void roundTripsAsStartCommand(final RfqRunSettings settings) {
        RfqCommandCodec.Facts start = new RfqCommandCodec.Facts("", "", "", false, null, List.of(), false,
                List.of(), 0L, RfqCommand.RISK_PASS, "", RfqCommand.BLOCKED_SCOPE_NONE, 0, settings);

        RfqCommandCodec.Logged out = roundTrip(command(RfqCommandType.VENUE_RESTARTED.wireValue(), List.of(),
                List.of(), start));

        assertThat(out.runSettings()).isEqualTo(settings);
    }

    @Test
    @DisplayName("a command with none of the new fields reads them all as none")
    void aCommandWithNoneOfTheNewFieldsReadsThemAllAsNone() {
        RfqCommand plain = new PlainCommand();

        int length = commands.encode(plain, 1L, 2L, buffer, 0);
        RfqCommandCodec.Logged out = commands.decode(buffer, 0, length);

        assertThat(length).isEqualTo(RfqCommandCodec.EMPTY_LENGTH);
        assertThat(out.facts()).isEqualTo(RfqCommandCodec.Facts.NONE);
        assertThat(out.lineCount()).isZero();
    }

    @Test
    @DisplayName("every enum valued term round trips and its wire code is fixed")
    void everyEnumValuedTermRoundTripsAndItsWireCodeIsFixed() {
        for (int i = 0; i < 4; i++) {
            RfqInstrumentTerms terms = new RfqInstrumentTerms(RfqDisclosure.values()[i % 3],
                    RfqDealerFeedback.values()[i], false, 0L, RfqQuoteLife.values()[i % 2], 1, 1, 0, false, false,
                    RfqWindowType.values()[i], 1_000L, 0, RfqInstrumentTerms.NO_LIST, List.of());
            roundTrip(command(1, List.of(), List.of(), facts("", "", "", false, terms, List.of(), false, List.of())));
        }
        RfqInstrumentTerms terms = new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.COVER, false,
                0L, RfqQuoteLife.END_AT_CLOSE, 1, 1, 0, false, false, RfqWindowType.REQUESTER_CLOSE, 1_000L, 0,
                RfqInstrumentTerms.NO_LIST, List.of());
        int length = commands.encode(command(1, List.of(), List.of(), facts("", "", "", false, terms, List.of(),
                false, List.of())), 1L, 2L, buffer, 0);

        RfqCommandDecoder.TermsDecoder raw = rawTerms(length);
        assertThat(raw.termsDisclosure()).isEqualTo((short) 1);
        assertThat(raw.termsDealerFeedback()).isEqualTo((short) 2);
        assertThat(raw.termsQuoteLife()).isEqualTo((short) 1);
        assertThat(raw.termsWindowType()).isEqualTo((short) 2);
    }

    /// The terms group of the entry at 0, read past the block and the first two groups.
    private RfqCommandDecoder.TermsDecoder rawTerms(final int length) {
        assertThat(length).isPositive();
        RfqCommandDecoder decoder = new RfqCommandDecoder();
        decoder.wrap(buffer, RfqCommandCodec.PREFIX_LENGTH, RfqCommandDecoder.BLOCK_LENGTH,
                RfqCommandDecoder.SCHEMA_VERSION);
        decoder.namedDealers();
        decoder.lines();
        return decoder.terms().next();
    }

    @Test
    @DisplayName("an unknown enum code is refused on read")
    void anUnknownEnumCodeIsRefusedOnRead() {
        int length = commands.encode(command(1, List.of(), List.of(), facts("", "", "", false, every(), List.of(),
                false, List.of())), 1L, 2L, buffer, 0);
        int disclosureAt = RfqCommandCodec.PREFIX_LENGTH + RfqCommandDecoder.BLOCK_LENGTH
                + 2 * RfqCommandDecoder.NamedDealersDecoder.HEADER_SIZE + RfqCommandDecoder.TermsDecoder.HEADER_SIZE
                + 32;
        buffer.putByte(disclosureAt, (byte) 9);

        assertThatThrownBy(() -> commands.decode(buffer, 0, length)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disclosure code 9");
    }

    @Test
    @DisplayName("ids the log could not keep as they are are refused on write")
    void idsTheLogCouldNotKeepAsTheyAreAreRefusedOnWrite() {
        UnsafeBuffer target = new UnsafeBuffer(new byte[4_096]);
        assertThatThrownBy(() -> commands.encode(command(1, List.of(), List.of(), facts(MAX_CLIENT_ID + "x", "", "",
                false, null, List.of(), false, List.of())), 1L, 2L, target, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("client id");
        assertThatThrownBy(() -> commands.encode(command(3, List.of(), List.of(), facts("", "Qé", "",
                false, null, List.of(), false, List.of())), 1L, 2L, target, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not ASCII");
        assertThatThrownBy(() -> commands.encode(command(8, List.of(), List.of(), facts("", "", MAX_COMP_ID + "x",
                false, null, List.of(), false, List.of())), 1L, 2L, target, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("CompID");
        assertThatThrownBy(() -> commands.encode(command(1, List.of(), List.of(), facts("", "", "", false,
                listed(List.of(MAX_COMP_ID + "x")), List.of(), false, List.of())), 1L, 2L, target, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("dealer CompID");
        List<RfqCommandCodec.Line> lines = List.of(new RfqCommandCodec.Line(11L, 9, 0, 1L, 0L, 1, 0, List.of(), 1,
                listed(List.of("Dé"))));
        assertThatThrownBy(() -> commands.encode(command(1, List.of(), lines, RfqCommandCodec.Facts.NONE), 1L, 2L,
                target, 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("dealer CompID");
    }

    @Test
    @DisplayName("the journal only records and a fills check id round trip")
    void theJournalOnlyRecordsAndAFillsCheckIdRoundTrip() {
        long check = (55L << 16) | 1;
        List<RfqEventCodec.Journaled> records = List.of(
                journaled(RfqEvent.PARTICIPANT, 0, 0L, 0L, 0L, 0, MAX_COMP_ID, 3),
                journaled(RfqEvent.RFQ_CONTEXT, 0, 0L, 812L, 42L, RfqEvent.CLIENT_ID_QUOTE_REQ_ID, MAX_CLIENT_ID, 3),
                journaled(RfqEvent.RFQ_CONTEXT, 0, 0L, 813L, 0L, RfqEvent.CLIENT_ID_QUOTE_STATUS_REQ_ID, "", 4),
                riskCheck(check),
                journaled(RfqEvent.RISK_RESOLVED, RfqEvent.RISK_TRADED, check, 0L, 0L, 0, "", 0),
                journaled(RfqEvent.RISK_RESOLVED, RfqEvent.RISK_ENDED, check + 1, 0L, 0L, 0, "", 0),
                journaled(RfqEvent.TRADE_EXECUTED, 0, check, 0L, 0L, 0, "", 3));

        for (final RfqEventCodec.Journaled in : records) {
            int length = events.encode(in, buffer, 3);
            RfqEvent out = events.decode(buffer, 3);
            assertThat(length).isLessThanOrEqualTo(RfqEventCodec.MAX_EVENT_LENGTH);
            assertThat(out).isEqualTo(in);
        }
        RfqEvent out = events.decode(buffer, 3);
        assertThat(out.checkId()).isEqualTo(check);
    }

    @Test
    @DisplayName("a risk check keeps both legs")
    void aRiskCheckKeepsBothLegs() {
        events.encode(riskCheck(9L), buffer, 0);
        RfqEvent out = events.decode(buffer, 0);

        assertThat(out.checkId()).isEqualTo(9L);
        assertThat(out.price()).isEqualTo(101L);
        assertThat(out.side()).isZero();
        assertThat(out.quantity()).isEqualTo(10L);
        assertThat(out.participantId()).isEqualTo(3);
        assertThat(out.firmId()).isEqualTo(21);
        assertThat(out.accountId()).isEqualTo(31);
        assertThat(out.counterpartyPrice()).isEqualTo(102L);
        assertThat(out.counterpartySide()).isEqualTo(1);
        assertThat(out.counterpartyQuantity()).isEqualTo(11L);
        assertThat(out.counterpartyId()).isEqualTo(5);
        assertThat(out.counterpartyFirmId()).isEqualTo(22);
        assertThat(out.counterpartyAccountId()).isEqualTo(32);
    }

    @Test
    @DisplayName("an event written over a fuller one reads the new fields as none")
    void anEventWrittenOverAFullerOneReadsTheNewFieldsAsNone() {
        events.encode(riskCheck(9L), buffer, 0);
        RfqEventCodec.Journaled plain = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 6, 1L, 0L, 0, 0, 0L, 0L,
                0L, 0L, 0L, 0L, -1, 0L, 0, 0L, "", 0, 0L);

        events.encode(plain, buffer, 0);

        assertThat(events.decode(buffer, 0)).isEqualTo(RfqCodecsTest.versioned(plain, RfqEventCodec.SCHEMA_VERSION));
    }

    private static RfqEventCodec.Journaled riskCheck(final long check) {
        return new RfqEventCodec.Journaled(RfqEvent.RISK_CHECK, 0, 0, 42L, 77L, 9, 0, 101L, 10L, 0L, 0L, 0L, 0L, -1,
                0L, 3, 0L, "", 31, 1_700_000_000_000L, RfqEventCodec.SCHEMA_VERSION, 0, 0, 5, 0L, check, 0L, 0L, 0,
                21, 1, 102L, 11L, 22, 32);
    }

    private static RfqEventCodec.Journaled journaled(final int type, final int status, final long check,
            final long commandSeqNo, final long venueId, final int kind, final String text, final int participant) {
        return new RfqEventCodec.Journaled(type, 0, status, 42L, 0L, 9, 0, 0L, 0L, 0L, 0L, 0L, 0L, -1, 0L,
                participant, 0L, text, 0, 0L, RfqEventCodec.SCHEMA_VERSION, 0, 0, 0, 0L, check, commandSeqNo,
                venueId, kind, 0, 0, 0L, 0L, 0, 0);
    }

    /// A command implementing only what every command must: the defaults give the rest.
    private static final class PlainCommand implements RfqCommand {
        @Override public int commandType() { return 7; }
        @Override public int sessionId() { return 3; }
        @Override public int side() { return 1; }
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
}
