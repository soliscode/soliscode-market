/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.session.ArtioOutboundTestFrames;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §5.3 and tech design decision 6 (T-0433): each SBE request read as its
/// order-entry view gives, getter for getter, what FIX 4.4's dialect decoder gives for the same
/// request; a frame that is not a request, or whose block is short, is not wrapped.
@Tag("unit")
class SbeRequestViewsTest {

    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
    private final SbeRequestViews views = new SbeRequestViews();

    private static String order(final OeNewOrderView v) {
        List<Object> f = new ArrayList<>(Arrays.asList(v.clOrdId().toString(), v.hasSymbol(), v.symbol().toString(),
                v.securityId().toString(), v.securityIdSource().toString(), v.side(), v.rawSide(),
                v.hasOrderType(), v.orderType(), v.rawOrderType(), v.hasHandlInst(), v.handlInst(), v.hasTimeInForce(),
                v.timeInForce(), v.rawTimeInForce(), v.hasPrice(),
                v.price(), v.hasStopPx(), v.stopPx(), v.orderQty(), v.hasDisplayQty(), v.displayQty(), v.hasMinQty(),
                v.minQty(), v.hasAccount(), v.account().toString(), v.hasExecInst(), v.rawExecInst().toString(),
                Arrays.stream(OeExecInst.values()).filter(v::execInst).toList()));
        f.addAll(List.of(v.hasPegPriceType(), v.pegPriceType(), v.hasPegOffset(), v.pegOffset(),
                v.hasPegLimitPrice(), v.pegLimitPrice(), v.hasExpireDate(), v.expireDate().toString(),
                v.hasExpireTime(), v.expireTime().toString(), String.valueOf(v.inexactValue())));
        if (v instanceof OeCancelReplaceView r) {
            f.add(r.origClOrdId().toString());
        }
        return f.toString();
    }

    private static String cancel(final OeCancelView v) {
        return List.of(v.clOrdId().toString(), v.origClOrdId().toString(), v.symbol().toString(),
                v.securityId().toString(), v.securityIdSource().toString()).toString();
    }

    private static String massCancel(final OeMassCancelView v) {
        return List.of(v.clOrdId().toString(), v.massCancelRequestType(), v.hasSymbol(), v.symbol().toString(),
                v.securityId().toString(), v.securityIdSource().toString()).toString();
    }

    /// The FIX dialect's view of a FIX message, described.
    private static String fix(final Encoder message, final long msgType) {
        byte[] bytes = ArtioOutboundTestFrames.bytes(message);
        List<String> described = new ArrayList<>();
        new Fix44OeStandardPlugin().decodeApplicationMessage(msgType, bytes, 0, bytes.length, new OeRequestSink() {
            @Override
            public void onNewOrder(final OeNewOrderView view) {
                described.add(order(view));
            }

            @Override
            public void onCancel(final OeCancelView view) {
                described.add(cancel(view));
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView view) {
                described.add(order(view));
            }

            @Override
            public void onMassCancel(final OeMassCancelView view) {
                described.add(massCancel(view));
            }
        });
        assertThat(described).hasSize(1);
        return described.get(0);
    }

    private static SbeRequest request(final Consumer<SbeRequest> set) {
        SbeRequest r = new SbeRequest();
        set.accept(r);
        return r;
    }

    @Test
    @DisplayName("a NewOrderSingle's view is FIX's, with every field set and with only the required ones")
    void newOrder() {
        for (final SbeRequest r : List.of(new SbeRequest(), request(x -> {
            x.account = "ACCT1";
            x.securityId = "91282CJL6";
            x.securityIdSource = '1';
            x.ordType = 'P';
            x.timeInForce = '6';
            x.stopPx = 9_500_000_000L;
            x.maxFloor = 10;
            x.minQty = 5;
            x.execInst = "G6E";
            x.pegPriceType = 1;
            x.pegOffset = -2;
            x.pegLimitPrice = 11_250_000_000L;
            x.expireDate = "20991231";
            x.expireTime = "20991231-15:00:00.000";
        }))) {
            r.sbeOrder(frame, false);
            assertThat(views.wrap(SbeRequestViews.NEW_ORDER_SINGLE, frame, 0)).isEqualTo(SbeRequestViews.Wrap.OK);
            assertThat(order(views.order())).as(r.toString()).isEqualTo(fix(r.fixNewOrder(), 'D'));
            assertThat(views.clOrdId().toString()).isEqualTo(r.clOrdId);
            assertThat(views.symbol().toString()).isEqualTo(r.symbol);
            assertThat(views.side()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("an OrderCancelReplaceRequest's view is FIX's, OrigClOrdID included")
    void replace() {
        SbeRequest r = request(x -> {
            x.origClOrdId = "O1";
            x.clOrdId = "O1-R";
            x.account = "ACCT1";
            x.timeInForce = '0';
        });
        r.sbeOrder(frame, true);
        assertThat(views.wrap(SbeRequestViews.ORDER_CANCEL_REPLACE_REQUEST, frame, 0))
                .isEqualTo(SbeRequestViews.Wrap.OK);
        // FIX's replace carries no SecurityID, pegs, expiry or quantities but OrderQty in this test
        assertThat(order(views.order())).isEqualTo(fix(r.fixReplace(), 'G'));
        assertThat(views.origClOrdId().toString()).isEqualTo("O1");
    }

    @Test
    @DisplayName("an OrderCancelRequest's and an OrderMassCancelRequest's views are FIX's")
    void cancels() {
        SbeRequest cancel = request(x -> {
            x.origClOrdId = "O1";
            x.securityId = "91282CJL6";
            x.securityIdSource = '1';
        });
        cancel.sbeCancel(frame);
        assertThat(views.wrap(SbeRequestViews.ORDER_CANCEL_REQUEST, frame, 0)).isEqualTo(SbeRequestViews.Wrap.OK);
        assertThat(cancel(views.cancel())).isEqualTo(fix(cancel.fixCancel(), 'F'));
        assertThat(views.origClOrdId().toString()).isEqualTo("O1");
        assertThat(views.massCancelRequestType()).isEqualTo((char) 0);

        SbeRequest mass = request(x -> x.massCancelRequestType = '1');
        mass.sbeMassCancel(frame);
        assertThat(views.wrap(SbeRequestViews.ORDER_MASS_CANCEL_REQUEST, frame, 0)).isEqualTo(SbeRequestViews.Wrap.OK);
        assertThat(massCancel(views.massCancel())).isEqualTo(fix(mass.fixMassCancel(), 'q'));
        assertThat(views.massCancelRequestType()).isEqualTo('1');
        assertThat(views.origClOrdId()).isEmpty();
    }

    @Test
    @DisplayName("a template that is not a request is UNKNOWN; a block shorter than the template's is SHORT")
    void notWrapped() {
        new SbeRequest().sbeOrder(frame, false);
        assertThat(views.wrap(UnsupportedMessageReject.TEMPLATE_ID, frame, 0)).isEqualTo(SbeRequestViews.Wrap.UNKNOWN);
        frame.putShort(Sofh.HEADER_LENGTH, (short) 8, java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int template = SbeRequestViews.NEW_ORDER_SINGLE; template <= SbeRequestViews.ORDER_MASS_CANCEL_REQUEST;
                template++) {
            assertThat(views.wrap(template, frame, 0)).as("template " + template).isEqualTo(SbeRequestViews.Wrap.SHORT);
        }
    }

    @Test
    @DisplayName("the character sequences read in place, and refuse an index outside them")
    void characterSequences() {
        new SbeRequest().clOrdId("ABC").sbeOrder(frame, false);
        views.wrap(SbeRequestViews.NEW_ORDER_SINGLE, frame, 0);
        CharSequence id = views.clOrdId();
        assertThat(id.length()).isEqualTo(3);
        assertThat(id.subSequence(1, 3).toString()).isEqualTo("BC");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> id.charAt(3)))
                .isInstanceOf(IndexOutOfBoundsException.class);
        CharSequence execInst = new SbeExecInst().wrap("GS");
        assertThat(execInst.toString()).isEqualTo("G S");
        assertThat(execInst.subSequence(0, 1).toString()).isEqualTo("G");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> execInst.charAt(3)))
                .isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(new SbeExecInst().length()).isZero();
    }
}
