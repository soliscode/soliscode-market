/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.builder;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.Encoded;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThat;

/// What the order, replace and quote builders put on the wire.
@Tag("unit")
class ArtioOrderBuildersTest {

    private static final LocalDateTime TRANSACT = LocalDateTime.of(2026, 1, 5, 12, 30, 15, 250_000_000);

    @Test
    void aPlainLimitOrderCarriesItsFieldsAndNoOptionalOnes() {
        FixView nos = Encoded.view(ArtioNewOrderSingleBuilder.create().clOrdId("O1").symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("99.25").transactTime(TRANSACT).build());

        assertThat(nos.msgType()).isEqualTo("D");
        assertThat(nos.getString(FixTags.CL_ORD_ID)).isEqualTo("O1");
        assertThat(nos.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        assertThat(nos.getChar(54)).isEqualTo('1');
        assertThat(nos.getChar(40)).isEqualTo('2');
        assertThat(nos.getString(FixTags.ORDER_QTY)).isEqualTo("100");
        assertThat(nos.getString(FixTags.PRICE)).isEqualTo("99.25");
        assertThat(nos.getChar(FixTags.TIME_IN_FORCE)).isEqualTo('0');
        assertThat(nos.getString(60)).isEqualTo("20260105-12:30:15.250");
        for (final int absent : new int[] {99, FixTags.EXEC_INST, FixTags.ACCOUNT, FixTags.MIN_QTY,
                FixTags.HANDL_INST, FixTags.MAX_FLOOR, FixTags.PEG_PRICE_TYPE, 432, 126}) {
            assertThat(nos.isSetField(absent)).as("tag %d", absent).isFalse();
        }
    }

    @Test
    void everyOptionalFieldSetIsWritten() {
        FixView nos = Encoded.view(ArtioNewOrderSingleBuilder.create().clOrdId("O2").symbol("AAPL").side('2')
                .orderType('4').quantity(new BigDecimal("10")).price(new BigDecimal("101"))
                .stopPx(new BigDecimal("100.5")).timeInForce('6').execInst("P").account("ACC")
                .minQty(5).handlInst('1').maxFloor(3).pegPriceType(1)
                .expireDate("20260106").expireTime("20260106-20:00:00").build());

        assertThat(nos.getString(99)).isEqualTo("100.5");
        assertThat(nos.getString(FixTags.EXEC_INST)).isEqualTo("P");
        assertThat(nos.getString(FixTags.ACCOUNT)).isEqualTo("ACC");
        assertThat(nos.getString(FixTags.MIN_QTY)).isEqualTo("5");
        assertThat(nos.getChar(FixTags.HANDL_INST)).isEqualTo('1');
        assertThat(nos.getString(FixTags.MAX_FLOOR)).isEqualTo("3");
        assertThat(nos.getInt(FixTags.PEG_PRICE_TYPE)).isEqualTo(1);
        assertThat(nos.getString(432)).isEqualTo("20260106");
        assertThat(nos.getString(126)).isEqualTo("20260106-20:00:00");
        assertThat(nos.getChar(FixTags.TIME_IN_FORCE)).isEqualTo('6');
        assertThat(nos.isSetField(60)).isTrue();
    }

    @Test
    void aReplaceCarriesTheOriginalOrderAndItsNewTerms() {
        FixView replace = Encoded.view(ArtioOrderCancelReplaceRequestBuilder.create().origClOrdId("O1")
                .clOrdId("O1R").symbol("AAPL").side('1').orderType('2').quantity(new BigDecimal("50"))
                .price(new BigDecimal("98")).timeInForce('1').execInst("G").transactTime(TRANSACT).build());

        assertThat(replace.msgType()).isEqualTo("G");
        assertThat(replace.getString(FixTags.ORIG_CL_ORD_ID)).isEqualTo("O1");
        assertThat(replace.getString(FixTags.CL_ORD_ID)).isEqualTo("O1R");
        assertThat(replace.getString(FixTags.ORDER_QTY)).isEqualTo("50");
        assertThat(replace.getString(FixTags.PRICE)).isEqualTo("98");
        assertThat(replace.getString(FixTags.EXEC_INST)).isEqualTo("G");
        assertThat(replace.getString(60)).isEqualTo("20260105-12:30:15.250");
    }

    @Test
    void aReplaceWithoutPriceOrInstructionLeavesThemOut() {
        FixView replace = Encoded.view(ArtioOrderCancelReplaceRequestBuilder.create().origClOrdId("O1")
                .clOrdId("O1R").symbol("AAPL").side('1').orderType('1').quantity(new BigDecimal("50")).build());

        assertThat(replace.isSetField(FixTags.PRICE)).isFalse();
        assertThat(replace.isSetField(FixTags.EXEC_INST)).isFalse();
        assertThat(replace.isSetField(60)).isTrue();
    }

    @Test
    void aMassCancelHasASideOnlyWhenItIsSet() {
        FixView both = Encoded.view(ArtioOrderMassCancelRequestBuilder.create().clOrdId("M1")
                .massCancelRequestType('7').build());
        assertThat(both.msgType()).isEqualTo("q");
        assertThat(both.isSetField(54)).as("T-0487: a side would leave the other side's orders open").isFalse();
        assertThat(both.isSetField(FixTags.SYMBOL)).isFalse();

        FixView sells = Encoded.view(ArtioOrderMassCancelRequestBuilder.create().clOrdId("M2")
                .massCancelRequestType('1').symbol("AAPL").side('2').build());
        assertThat(sells.getChar(54)).isEqualTo('2');
        assertThat(sells.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
    }

    @Test
    void aTwoSidedQuoteCarriesBothPricesItsQuantityAndType() {
        FixView quote = Encoded.view(ArtioQuoteBuilder.create().quoteReqId("QR1").quoteId("Q1").symbol("AAPL")
                .bidPx("99.5").offerPx("100.5").orderQty(25).quoteType(1).build());

        assertThat(quote.msgType()).isEqualTo("S");
        assertThat(quote.getString(FixTags.QUOTE_REQ_ID)).isEqualTo("QR1");
        assertThat(quote.getString(FixTags.QUOTE_ID)).isEqualTo("Q1");
        assertThat(quote.getString(132)).isEqualTo("99.5");
        assertThat(quote.getString(133)).isEqualTo("100.5");
        assertThat(quote.getString(FixTags.ORDER_QTY)).isEqualTo("25");
        assertThat(quote.getInt(FixTags.QUOTE_TYPE)).isEqualTo(1);
    }

    @Test
    void aQuoteLeavesOutWhatIsNotSet() {
        FixView quote = Encoded.view(ArtioQuoteBuilder.create().quoteReqId("QR1").quoteId("Q1").symbol("AAPL")
                .build());

        assertThat(quote.isSetField(132)).isFalse();
        assertThat(quote.isSetField(133)).isFalse();
        assertThat(quote.isSetField(FixTags.ORDER_QTY)).isFalse();
        assertThat(quote.isSetField(FixTags.QUOTE_TYPE)).isFalse();
    }
}
