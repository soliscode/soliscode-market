/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0355 (RQ-21): an RFQ list in the session layer's id store, its context log record, the command's
/// lines and the QuoteRequestReject refusing a list as a whole.
@Tag("unit")
class RfqListIdsTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("a list takes its id and one a line from the rfq counter")
    void aListTakesItsIdAndOneALineFromTheRfqCounter() {
        RfqIds ids = new RfqIds(100);
        long single = ids.openRfq(1, "S-1", 9);
        RfqIds.RfqList list = Objects.requireNonNull(
                ids.openList(1, "L-1", "CLIENT1", true, new int[] {7, 8}, new int[] {0, 1}));

        assertThat(list.listId()).isEqualTo(single + 1);
        assertThat(list.lineRfqId(0)).isEqualTo(single + 2);
        assertThat(list.lineRfqId(1)).isEqualTo(single + 3);
        assertThat(ids.openRfq(1, "S-2", 9)).as("the counter goes on").isEqualTo(single + 4);
        assertThat(ids.openList(1, "L-1", "CLIENT1", true, new int[] {7}, new int[] {0})).as("used").isNull();
        assertThat(ids.isQuoteReqIdUsed(1, "L-1")).isTrue();
        assertThat(ids.requesterList(1, "L-1")).isSameAs(list);
        assertThat(ids.requesterRfq(1, "L-1")).as("a list's QuoteReqID names no single RFQ").isNull();
        assertThat(ids.dealerList(RfqIds.venueListId(list.listId()))).isSameAs(list);
        assertThat(ids.dealerList("R" + list.listId())).isNull();
        assertThat(list.lineOn(8)).isEqualTo(list.lineRfqId(1));
        assertThat(list.lineOn(9)).isZero();
        RfqIds.Rfq line = Objects.requireNonNull(ids.rfq(list.lineRfqId(1)));
        assertThat(line.listId()).isEqualTo(list.listId());
        assertThat(line.side()).isEqualTo(1);
        assertThat(ids.dealerQuoteReqId(line.rfqId())).as("WHOLE_LIST: the list's id").isEqualTo("L" + list.listId());
        assertThat(ids.dealerQuoteReqId(single)).isEqualTo("R" + single);
    }

    @Test
    @DisplayName("a per line list shows dealers each lines own id")
    void aPerLineListShowsDealersEachLinesOwnId() {
        RfqIds ids = new RfqIds(100);
        RfqIds.RfqList list = Objects.requireNonNull(
                ids.openList(1, "L-1", "CLIENT1", false, new int[] {7, 8}, new int[] {0, 0}));
        assertThat(ids.dealerQuoteReqId(list.lineRfqId(0))).isEqualTo("R" + list.lineRfqId(0));
    }

    @Test
    @DisplayName("a list is forgotten whole when its oldest line would be")
    void aListIsForgottenWholeWhenItsOldestLineWouldBe() {
        RfqIds ids = new RfqIds(3);
        RfqIds.RfqList list = Objects.requireNonNull(
                ids.openList(1, "L-1", "CLIENT1", false, new int[] {7, 8}, new int[] {0, 0}));
        ids.openRfq(1, "S-1", 9);
        ids.openRfq(1, "S-2", 9);

        assertThat(ids.list(list.listId())).isNull();
        assertThat(ids.rfq(list.lineRfqId(0))).isNull();
        assertThat(ids.rfq(list.lineRfqId(1))).as("its other line too").isNull();
        assertThat(ids.isQuoteReqIdUsed(1, "L-1")).as("free again with the list").isFalse();
        assertThat(ids.requesterRfq(1, "S-2")).isNotNull();
    }

    @Test
    @DisplayName("a list is restored from the context log with its mode and lines")
    void aListIsRestoredFromTheContextLogWithItsModeAndLines() {
        long listId;
        try (RfqContextLog log = new RfqContextLog(dir.resolve("context"))) {
            RfqIds ids = new RfqIds(100);
            ids.setContextLog(log);
            listId = Objects.requireNonNull(
                    ids.openList(1, "L-1", "CLIENT1", true, new int[] {7, 8}, new int[] {1, 0})).listId();
        }
        RfqIds restored = new RfqIds(100);
        try (RfqContextLog log = new RfqContextLog(dir.resolve("context"))) {
            log.replayInto(restored);
        }
        RfqIds.RfqList list = Objects.requireNonNull(restored.list(listId));
        assertThat(list.wholeListInvitation()).isTrue();
        assertThat(list.quoteReqId()).isEqualTo("L-1");
        assertThat(list.requesterSessionId()).as("no session after a restart").isZero();
        assertThat(list.lineCount()).isEqualTo(2);
        assertThat(list.lineSide(0)).isEqualTo(1);
        assertThat(Objects.requireNonNull(restored.rfq(list.lineRfqId(1))).listId()).isEqualTo(listId);
        assertThat(restored.dealerQuoteReqId(list.lineRfqId(1))).isEqualTo("L" + listId);
        assertThat(restored.openRfq(1, "S-1", 9)).as("ids go on past the list's lines")
                .isGreaterThan(list.lineRfqId(1));
    }

    @Test
    @DisplayName("a command carries its lines and a reset clears them")
    void aCommandCarriesItsLinesAndAResetClearsThem() {
        MutableRfqCommand cmd = new MutableRfqCommand()
                .addLine(11L, 7, 1, 100L, 5L, 1, 3, new int[] {4, 5})
                .addLine(12L);
        assertThat(cmd.lineCount()).isEqualTo(2);
        assertThat(cmd.lineRfqId(0)).isEqualTo(11L);
        assertThat(cmd.lineInstrumentId(0)).isEqualTo(7);
        assertThat(cmd.lineSide(0)).isEqualTo(1);
        assertThat(cmd.lineQuantity(0)).isEqualTo(100L);
        assertThat(cmd.lineExpireTimeMs(0)).isEqualTo(5L);
        assertThat(cmd.lineQuoteType(0)).isEqualTo(1);
        assertThat(cmd.lineAccountId(0)).isEqualTo(3);
        assertThat(cmd.lineNamedDealerCount(0)).isEqualTo(2);
        assertThat(cmd.lineNamedDealer(0, 1)).isEqualTo(5);
        assertThat(cmd.lineRfqId(1)).isEqualTo(12L);
        assertThat(cmd.lineQuoteType(1)).isEqualTo(0xFF);
        assertThat(cmd.lineNamedDealerCount(1)).isZero();
        assertThatThrownBy(() -> cmd.lineRfqId(2)).isInstanceOf(IndexOutOfBoundsException.class);
        cmd.reset();
        assertThat(cmd.lineCount()).isZero();
    }

    @Test
    @DisplayName("a list refused as a whole names every line")
    void aListRefusedAsAWholeNamesEveryLine() {
        QuoteRequestRejectEncoder enc = ArtioRfqListTranslator.listReject("L-1", List.of("AAPL", "", "IBM"), 99,
                "Instrument AAPL is on lines 1 and 3");
        String sent = ArtioOutboundTestSupport.encode(enc).toString();
        assertThat(sent).contains("146=3", "55=AAPL", "55=[N/A]", "55=IBM", "658=99", "131=L-1");
    }
}
