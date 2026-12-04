/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: what [InboundOrderContext] keeps of an inbound message, field by field.
@Tag("unit")
class InboundOrderContextTest {

    private final InboundOrderContext ctx = new InboundOrderContext();

    private void field(final int tag, final String value) {
        ctx.onField(tag, new MutableAsciiBuffer(value.getBytes(StandardCharsets.US_ASCII)), 0, value.length());
    }

    @Test
    @DisplayName("each id field is kept as sent, a QuoteRespID as the ClOrdID")
    void eachIdFieldIsKeptAsSent() {
        field(InboundOrderContext.TAG_ORIG_CL_ORD_ID, "ORIG-1");
        field(InboundOrderContext.TAG_SYMBOL, "AAPL");
        field(InboundOrderContext.TAG_QUOTE_REQ_ID, "QR-1");
        field(InboundOrderContext.TAG_QUOTE_ID, "Q-1");
        field(ArtioFixDecoders.TAG_QUOTE_RESP_ID, "RESP-1");
        field(InboundOrderContext.TAG_SIDE, "2");
        field(9999, "ignored");

        assertThat(ctx.origClOrdId).isEqualTo("ORIG-1");
        assertThat(ctx.symbol).isEqualTo("AAPL");
        assertThat(ctx.quoteReqId).isEqualTo("QR-1");
        assertThat(ctx.quoteId).isEqualTo("Q-1");
        assertThat(ctx.clOrdId).isEqualTo("RESP-1");
        assertThat(ctx.side).isEqualTo('2');

        ctx.reset();
        assertThat(ctx.clOrdId).isNull();
    }

    @Test
    @DisplayName("T-0376: a ThrottleInst of 0 or 1 is kept; any other value, or none, is no instruction")
    void throttleInstIsKeptOnlyForTheValuesFixDefines() {
        assertThat(ctx.throttleInst).isEqualTo(SessionRateLimitContext.NO_THROTTLE_INST);
        field(InboundOrderContext.TAG_THROTTLE_INST, "1");
        assertThat(ctx.throttleInst).isEqualTo(SessionRateLimitContext.THROTTLE_INST_QUEUE);
        field(InboundOrderContext.TAG_THROTTLE_INST, "0");
        assertThat(ctx.throttleInst).isEqualTo(SessionRateLimitContext.THROTTLE_INST_REJECT);
        for (final String other : new String[] {"2", "01", "", "x"}) {
            field(InboundOrderContext.TAG_THROTTLE_INST, other);
            assertThat(ctx.throttleInst).as(other).isEqualTo(SessionRateLimitContext.NO_THROTTLE_INST);
        }
        field(InboundOrderContext.TAG_THROTTLE_INST, "1");
        ctx.reset();
        assertThat(ctx.throttleInst).isEqualTo(SessionRateLimitContext.NO_THROTTLE_INST);
    }

    @Test
    @DisplayName("an ApplVerID is kept, compared with a dialect's, and cleared by a reset")
    void anApplVerIdIsKeptComparedAndCleared() {
        byte[] nine = "9".getBytes(StandardCharsets.US_ASCII);
        assertThat(ctx.applVerIdDiffers(nine)).as("none sent").isFalse();

        field(InboundOrderContext.TAG_APPL_VER_ID, "9");
        assertThat(ctx.applVerIdDiffers(nine)).isFalse();
        assertThat(ctx.applVerIdDiffers("8".getBytes(StandardCharsets.US_ASCII))).isTrue();

        ctx.reset();
        field(InboundOrderContext.TAG_APPL_VER_ID, "9-and-much-longer-than-any");
        assertThat(ctx.applVerIdTooLong).isTrue();
        assertThat(ctx.applVerIdDiffers(nine)).as("too long matches none").isTrue();

        ctx.reset();
        assertThat(ctx.applVerIdLength).isZero();
        assertThat(ctx.applVerIdTooLong).isFalse();
    }

    @Test
    @DisplayName("an empty side keeps none")
    void anEmptySideKeepsNone() {
        field(InboundOrderContext.TAG_SIDE, "");
        assertThat(ctx.side).isZero();
    }

    @Test
    @DisplayName("PossDupFlag is Y only when sent as Y")
    void possDupFlagIsYOnlyWhenSentAsY() {
        field(InboundOrderContext.TAG_POSS_DUP_FLAG, "Y");
        assertThat(ctx.possDup).isTrue();
        field(InboundOrderContext.TAG_POSS_DUP_FLAG, "N");
        assertThat(ctx.possDup).isFalse();
        field(InboundOrderContext.TAG_POSS_DUP_FLAG, "");
        assertThat(ctx.possDup).isFalse();
    }

    @Test
    @DisplayName("a SenderCompID other than the expected one, by length or by byte, is a mismatch")
    void aSenderCompIdOtherThanTheExpectedOneIsAMismatch() {
        field(InboundOrderContext.TAG_SENDER_COMP_ID, "ANY");
        assertThat(ctx.senderMismatch).as("none expected").isFalse();
        ctx.expectedSender = "CLIENT1";
        field(InboundOrderContext.TAG_SENDER_COMP_ID, "CLIENT1");
        assertThat(ctx.senderMismatch).isFalse();
        field(InboundOrderContext.TAG_SENDER_COMP_ID, "CLIENT2");
        assertThat(ctx.senderMismatch).as("same length, another byte").isTrue();
        field(InboundOrderContext.TAG_SENDER_COMP_ID, "CLIENT");
        assertThat(ctx.senderMismatch).as("another length").isTrue();
    }
}
