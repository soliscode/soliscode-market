/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.ExecInstCancelReplacePolicy;
import com.soliscode.market.session.OeInputVenue;
import com.soliscode.market.session.fixp.sbe.oe.generated.NewOrderSingleDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelReplaceRequestDecoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182: what the venue does with FIXP's new orders and replaces, as it did before plugin API 2.0.0
/// gave the codes types of their own. FIXP shares the order views and the translator with FIX 4.4,
/// and reads each code from one byte in its own way. `fixp-oe-input.txt.gz` was recorded by the code
/// from before the change: **never record it again to make this test pass.**
@Tag("unit")
class FixpOeInputParityTest {

    private static final int BLOCK = Sofh.MIN_FRAME_LENGTH;
    private static final List<String> EXEC_INSTS = List.of("", "G", "6", "E", "F", "S", "Z", "d", "M", "P", "R",
            "L", "g", "G6", "6EF", "EE", "GZ", "Sd", "G ", " G");
    private static final String ORD_TYPES = "12345MCP?\0";
    private static final String TIFS = "012345678A\0";

    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
    private final SbeRequestViews views = new SbeRequestViews();

    /// A one-byte code, and where a new order and a replace have it.
    private enum Code {
        SIDE(NewOrderSingleDecoder.sideEncodingOffset(), OrderCancelReplaceRequestDecoder.sideEncodingOffset()),
        ORD_TYPE(NewOrderSingleDecoder.ordTypeEncodingOffset(),
                OrderCancelReplaceRequestDecoder.ordTypeEncodingOffset()),
        TIME_IN_FORCE(NewOrderSingleDecoder.timeInForceEncodingOffset(),
                OrderCancelReplaceRequestDecoder.timeInForceEncodingOffset()),
        HANDL_INST(NewOrderSingleDecoder.handlInstEncodingOffset(),
                OrderCancelReplaceRequestDecoder.handlInstEncodingOffset()),
        PEG_PRICE_TYPE(NewOrderSingleDecoder.pegPriceTypeEncodingOffset(),
                OrderCancelReplaceRequestDecoder.pegPriceTypeEncodingOffset());

        private final int order;
        private final int replace;

        Code(final int orderArg, final int replaceArg) {
            this.order = orderArg;
            this.replace = replaceArg;
        }
    }

    @Test
    @DisplayName("FIXP input has the outcome it had before plugin API 2.0.0")
    void fixpInputHasTheOutcomeItHadBeforePluginApi200() throws IOException {
        List<String> actual = new ArrayList<>();
        for (final boolean everyFeature : new boolean[] {false, true}) {
            for (final Code code : Code.values()) {
                for (int value = 0; value < 256; value++) {
                    actual.add(order(everyFeature, code, value));
                    for (final char side : new char[] {'1', '2'}) {
                        actual.add(replace(everyFeature, code, value, side));
                    }
                }
            }
            combinations(actual, everyFeature);
            for (final ExecInstCancelReplacePolicy policy : ExecInstCancelReplacePolicy.values()) {
                for (final String execInst : EXEC_INSTS) {
                    execInsts(actual, everyFeature, policy, execInst);
                }
            }
        }
        OeInputVenue.compareWithRecording("fixp-oe-input", actual);
    }

    private String order(final boolean everyFeature, final Code code, final int value) {
        request().sbeOrder(frame, false);
        frame.putByte(BLOCK + code.order, (byte) value);
        wrapOrder();
        return venue(everyFeature).order(code + "=" + value, views.order());
    }

    private String replace(final boolean everyFeature, final Code code, final int value, final char side) {
        OeInputVenue venue = venue(everyFeature);
        original(venue, side);
        SbeRequest r = replacement(side);
        r.sbeOrder(frame, true);
        frame.putByte(BLOCK + code.replace, (byte) value);
        wrapReplace();
        return venue.replace(code + "=" + value, views.order());
    }

    /// Every order type with every time in force, with and without each price.
    private void combinations(final List<String> actual, final boolean everyFeature) {
        for (final char ordType : ORD_TYPES.toCharArray()) {
            for (final char tif : TIFS.toCharArray()) {
                for (int prices = 0; prices < 4; prices++) {
                    SbeRequest r = request();
                    r.ordType = ordType;
                    r.timeInForce = tif;
                    r.price = (prices & 1) != 0 ? r.price : SbeRequest.NONE;
                    r.stopPx = (prices & 2) != 0 ? 9_500_000_000L : SbeRequest.NONE;
                    r.expireDate = "20991231";
                    r.sbeOrder(frame, false);
                    wrapOrder();
                    actual.add(venue(everyFeature).order("ordType=" + (int) ordType + " tif=" + (int) tif
                            + " prices=" + prices, views.order()));
                }
            }
        }
    }

    private void execInsts(final List<String> actual, final boolean everyFeature,
            final ExecInstCancelReplacePolicy policy, final String execInst) {
        SbeRequest r = request();
        r.execInst = execInst;
        r.sbeOrder(frame, false);
        wrapOrder();
        actual.add(new OeInputVenue(everyFeature, policy).order(policy + " execInst=" + execInst, views.order()));

        OeInputVenue venue = new OeInputVenue(everyFeature, policy);
        original(venue, '1');
        SbeRequest replacement = replacement('1');
        replacement.execInst = execInst;
        replacement.sbeOrder(frame, true);
        wrapReplace();
        actual.add(venue.replace(policy + " execInst=" + execInst, views.order()));
    }

    private void original(final OeInputVenue venue, final char side) {
        SbeRequest first = request();
        first.clOrdId = "O-1";
        first.side = side;
        first.sbeOrder(frame, false);
        wrapOrder();
        assertThat(venue.order("original", views.order())).contains("order O-1 ");
    }

    private void wrapOrder() {
        assertThat(views.wrap(SbeRequestViews.NEW_ORDER_SINGLE, frame, 0)).isEqualTo(SbeRequestViews.Wrap.OK);
    }

    private void wrapReplace() {
        assertThat(views.wrap(SbeRequestViews.ORDER_CANCEL_REPLACE_REQUEST, frame, 0))
                .isEqualTo(SbeRequestViews.Wrap.OK);
    }

    private static OeInputVenue venue(final boolean everyFeature) {
        return new OeInputVenue(everyFeature, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
    }

    private static SbeRequest request() {
        SbeRequest r = new SbeRequest();
        r.clOrdId = "C-1";
        r.account = "ACCT1";
        return r;
    }

    private static SbeRequest replacement(final char side) {
        SbeRequest r = request();
        r.clOrdId = "R-1";
        r.origClOrdId = "O-1";
        r.side = side;
        r.orderQty = 120;
        return r;
    }
}
