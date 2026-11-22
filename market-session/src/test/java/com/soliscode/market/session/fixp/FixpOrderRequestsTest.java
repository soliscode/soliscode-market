/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.util.Objects;
import java.util.function.Consumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.session.OrderEntryCoreFixture;
import com.soliscode.market.session.OrderEntrySessionsFixture;
import com.soliscode.market.session.RateLimitAction;
import com.soliscode.market.session.fixp.sbe.oe.generated.BusinessMessageRejectDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.ExecutionReportDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderCancelRejectDecoder;
import com.soliscode.market.session.fixp.sbe.oe.generated.OrderMassCancelReportDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminateDecoder;

import static com.soliscode.market.session.fixp.FixpFixture.CLIENT;
import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §4.1, §5, §9 and Rules APP-2, APP-3, APP-5, THR-2 (T-0433): SBE requests from a
/// client, through the acceptor, the throttle and the shared order-entry core, applied as on FIX;
/// their rejects written in the venue's schema, numbered and echoing the request; the throttle's
/// rejects each type's FIX counterpart; a type the catalog does not enable refused before the
/// throttle counts it.
@Tag("unit")
class FixpOrderRequestsTest {

    private final UnsafeBuffer out = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
    private OrderEntrySessionsFixture limits = new OrderEntrySessionsFixture(RateLimitAction.REJECT);
    private OrderEntryCoreFixture core = new OrderEntryCoreFixture(limits);
    private FixpFixture fixture = fixture();

    @AfterEach
    void close() {
        fixture.close();
    }

    private FixpFixture fixture() {
        FixpOrderRequests requests = new FixpOrderRequests(core.core());
        return new FixpFixture(sessions -> new FixpOrderEntry(limits.sessions(), sessions, requests, requests,
                SbeReportEncoder::new));
    }

    /// A bucket of `capacity` messages that does not refill.
    private void withCapacity(final int capacity) {
        fixture.close();
        limits = new OrderEntrySessionsFixture(RateLimitAction.REJECT);
        limits.venue().setSessionCapacity(capacity);
        core = new OrderEntryCoreFixture(limits);
        fixture = fixture();
    }

    private static SbeRequest request(final Consumer<SbeRequest> set) {
        SbeRequest r = new SbeRequest();
        set.accept(r);
        return r;
    }

    private void newOrder(final TestClient client, final SbeRequest r) {
        client.bytes(SbeRequest.bytes(out, r.sbeOrder(out, false)));
    }

    private void cancel(final TestClient client, final SbeRequest r) {
        client.bytes(SbeRequest.bytes(out, r.sbeCancel(out)));
    }

    private void massCancel(final TestClient client, final SbeRequest r) {
        client.bytes(SbeRequest.bytes(out, r.sbeMassCancel(out)));
    }

    private static ExecutionReportDecoder executionReport(final TestClient.Frame f) {
        assertThat(f.templateId()).isEqualTo(ExecutionReportDecoder.TEMPLATE_ID);
        return new ExecutionReportDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    private static OrderCancelRejectDecoder cancelReject(final TestClient.Frame f) {
        assertThat(f.templateId()).isEqualTo(OrderCancelRejectDecoder.TEMPLATE_ID);
        return new OrderCancelRejectDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    private static BusinessMessageRejectDecoder businessReject(final TestClient.Frame f) {
        assertThat(f.templateId()).isEqualTo(BusinessMessageRejectDecoder.TEMPLATE_ID);
        return new BusinessMessageRejectDecoder().wrap(f.buffer(), f.body(), f.blockLength(), f.version());
    }

    @Test
    @DisplayName("APP-2: a new order is applied as on FIX, its command built by the shared core; no reply but "
            + "matching's")
    void newOrderApplied() {
        TestClient client = fixture.established();
        newOrder(client, new SbeRequest());
        fixture.poll();

        assertThat(core.commands()).hasSize(2).first().asString().startsWith("new [1, 1, ");
        assertThat(core.knows("C1")).isTrue();
        assertThat(client.drain()).isEmpty();
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(1);
    }

    @Test
    @DisplayName("APP-3: a refused order is answered with an ExecutionReport rejected, numbered, echoing the "
            + "request, with FIX's reason and text")
    void orderRejected() {
        TestClient client = fixture.established();
        newOrder(client, request(r -> {
            r.clOrdId = "C-BAD";
            r.symbol = "ZZZZ";
            r.side = '2';
        }));
        fixture.poll();

        TestClient.Frame f = client.application();
        assertThat(f.seqNum()).isEqualTo(1);
        ExecutionReportDecoder er = executionReport(f);
        assertThat((char) er.execType()).isEqualTo('8');
        assertThat((char) er.ordStatus()).isEqualTo('8');
        assertThat(er.execId()).isEqualTo("0");
        assertThat(er.clOrdId()).isEqualTo("C-BAD");
        assertThat(er.symbol()).isEqualTo("ZZZZ");
        assertThat((char) er.side()).isEqualTo('2');
        assertThat(er.ordRejReason()).isEqualTo(1);
        assertThat(er.text()).isEqualTo("Unknown symbol: ZZZZ");
        assertThat(core.commands()).isEmpty();
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(1);
    }

    @Test
    @DisplayName("APP-3: a cancel of an unknown order is answered with an OrderCancelReject; one without its "
            + "ClOrdID with a BusinessMessageReject naming it")
    void cancelRejected() {
        TestClient client = fixture.established();
        cancel(client, request(r -> {
            r.clOrdId = "X1";
            r.origClOrdId = "NOPE";
        }));
        cancel(client, request(r -> {
            r.clOrdId = "";
            r.origClOrdId = "NOPE";
        }));
        fixture.poll();

        OrderCancelRejectDecoder ocr = cancelReject(client.application());
        assertThat(ocr.orderId()).isEqualTo("NONE");
        assertThat(ocr.clOrdId()).isEqualTo("X1");
        assertThat(ocr.origClOrdId()).isEqualTo("NOPE");
        assertThat((char) ocr.ordStatus()).isEqualTo('8');
        assertThat((char) ocr.cxlRejResponseTo()).isEqualTo('1');
        assertThat(ocr.cxlRejReason()).isEqualTo(1);
        assertThat(ocr.text()).isEqualTo("Unknown OrigClOrdID: NOPE");

        BusinessMessageRejectDecoder bmr = businessReject(client.application());
        assertThat(bmr.refSeqNum()).isEqualTo(2);
        assertThat(bmr.refMsgType()).isEqualTo(SbeRequestViews.ORDER_CANCEL_REQUEST);
        assertThat(bmr.businessRejectReason()).isEqualTo((short) FixpRejectSink.CONDITIONALLY_REQUIRED_FIELD_MISSING);
        assertThat(bmr.text()).as("refused before the core, as FIX's dictionary refuses it")
                .isEqualTo("ClOrdID (11) is required");
        assertThat(bmr.businessRejectRefId()).as("none, as on FIX").isEmpty();
    }

    @Test
    @DisplayName("a request without a field FIX 4.4 requires and the validation does not check (a ClOrdID, a mass "
            + "cancel's type) is refused with a BusinessMessageReject naming it, and nothing is applied")
    void requiredFields() {
        withCapacity(10);
        TestClient client = fixture.established();
        core.seedOrder(900L, "O1", "AAPL", 100L);
        newOrder(client, request(r -> r.clOrdId = ""));
        massCancel(client, request(r -> r.clOrdId = ""));
        massCancel(client, request(r -> {
            r.clOrdId = "M1";
            r.massCancelRequestType = 0;
        }));
        fixture.poll();

        BusinessMessageRejectDecoder first = businessReject(client.application());
        assertThat(first.refSeqNum()).isEqualTo(1);
        assertThat(first.businessRejectReason()).isEqualTo((short) FixpRejectSink.CONDITIONALLY_REQUIRED_FIELD_MISSING);
        assertThat(first.text()).isEqualTo("ClOrdID (11) is required");
        assertThat(businessReject(client.application()).text()).isEqualTo("ClOrdID (11) is required");
        assertThat(businessReject(client.application()).text()).isEqualTo("MassCancelRequestType (530) is required");

        // a replace without its Side would otherwise be taken for a sell; one without OrdType, a cancel without Side
        client.bytes(SbeRequest.bytes(out, request(r -> {
            r.clOrdId = "O1-R";
            r.origClOrdId = "O1";
            r.side = 0;
        }).sbeOrder(out, true)));
        client.bytes(SbeRequest.bytes(out, request(r -> {
            r.clOrdId = "O1-R";
            r.origClOrdId = "O1";
            r.ordType = 0;
        }).sbeOrder(out, true)));
        cancel(client, request(r -> {
            r.clOrdId = "O1-X";
            r.origClOrdId = "O1";
            r.side = 0;
        }));
        newOrder(client, request(r -> r.ordType = 0));
        fixture.poll();
        assertThat(businessReject(client.application()).text()).isEqualTo("Side (54) is required");
        assertThat(businessReject(client.application()).text()).isEqualTo("OrdType (40) is required");
        assertThat(businessReject(client.application()).text()).isEqualTo("Side (54) is required");
        assertThat(businessReject(client.application()).text()).isEqualTo("OrdType (40) is required");
        assertThat(core.commands()).isEmpty();
        assertThat(core.reports()).isEmpty();
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(7);
    }

    @Test
    @DisplayName("APP-4: a Side of '0' is present, so the validation refuses its value with FIX's order reject")
    void sideZeroIsPresent() {
        TestClient client = fixture.established();
        newOrder(client, request(r -> r.side = '0'));
        fixture.poll();

        ExecutionReportDecoder er = executionReport(client.application());
        assertThat((char) er.execType()).isEqualTo('8');
        assertThat(er.text()).isEqualTo("Unsupported Side value");
        assertThat(core.commands()).isEmpty();
    }

    @Test
    @DisplayName("a cancel/replace and a cancel of a live order are applied")
    void cancelAndReplaceApplied() {
        withCapacity(10);
        TestClient client = fixture.established();
        core.seedOrder(900L, "O1", "AAPL", 100L);
        core.seedOrder(901L, "O2", "AAPL", 100L);
        client.bytes(SbeRequest.bytes(out, request(r -> {
            r.clOrdId = "O1-R";
            r.origClOrdId = "O1";
            r.price = 10_500_000_000L;
        }).sbeOrder(out, true)));
        cancel(client, request(r -> {
            r.clOrdId = "O2-X";
            r.origClOrdId = "O2";
        }));
        fixture.poll();

        assertThat(client.drain()).isEmpty();
        assertThat(core.commands()).anySatisfy(c -> assertThat(c).startsWith("replace [1, 1, 900, "))
                .contains("cancel 1 1 901");
    }

    @Test
    @DisplayName("a mass cancel is answered with its OrderMassCancelReport through the session's sink, then its "
            + "cancels dispatched")
    void massCancelReported() {
        TestClient client = fixture.established();
        core.seedOrder(900L, "O1", "AAPL", 100L);
        massCancel(client, request(r -> {
            r.clOrdId = "M1";
            r.symbol = "";
        }));
        fixture.poll();

        TestClient.Frame f = client.application();
        assertThat(f.templateId()).isEqualTo(OrderMassCancelReportDecoder.TEMPLATE_ID);
        OrderMassCancelReportDecoder r = new OrderMassCancelReportDecoder().wrap(f.buffer(), f.body(), f.blockLength(),
                f.version());
        assertThat(r.clOrdId()).isEqualTo("M1");
        assertThat((char) r.massCancelResponse()).isEqualTo('7');
        assertThat(r.totalAffectedOrders()).isEqualTo(1);
        assertThat(core.commands()).contains("cancel 1 1 900");
    }

    @Test
    @DisplayName("APP-5 and design §9: a template that is not a request gets a BusinessMessageReject; a block "
            + "shorter than its template's ends the connection and is not accepted")
    void notRequests() {
        TestClient client = fixture.established();
        client.application(7, 1L);
        fixture.poll();
        BusinessMessageRejectDecoder bmr = businessReject(client.application());
        assertThat(bmr.refSeqNum()).isEqualTo(1);
        assertThat(bmr.refMsgType()).isEqualTo(7);
        assertThat(bmr.businessRejectReason()).isEqualTo((short) UnsupportedMessageReject.UNSUPPORTED_MESSAGE_TYPE);
        assertThat(bmr.text()).isEqualTo(UnsupportedMessageReject.TEXT);

        client.raw(FixpOutboundHeader.APPLICATION_SCHEMA_ID, SbeRequestViews.NEW_ORDER_SINGLE, 8, 8);
        fixture.poll();
        TerminateDecoder terminate = client.terminateMessage();
        assertThat(terminate.reason()).isEqualTo(FixpOrderRequests.BLOCK_TOO_SHORT);
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(1);
        assertThat(core.commands()).isEmpty();
    }

    @Test
    @DisplayName("THR-2: the throttle's rejects are each type's FIX counterpart, referring to the request")
    void throttleRejects() {
        TestClient client = fixture.established();
        core.seedOrder(900L, "O1", "AAPL", 100L);
        newOrder(client, new SbeRequest());
        newOrder(client, new SbeRequest().clOrdId("C2"));
        client.bytes(SbeRequest.bytes(out, request(r -> {
            r.clOrdId = "O1-R";
            r.origClOrdId = "O1";
        }).sbeOrder(out, true)));
        fixture.poll();

        ExecutionReportDecoder er = executionReport(client.application());
        assertThat(er.clOrdId()).isEqualTo("C2");
        assertThat((char) er.execType()).isEqualTo('8');
        assertThat(er.ordRejReason()).isZero();
        assertThat(er.text()).startsWith("Rate limit exceeded");

        OrderCancelRejectDecoder ocr = cancelReject(client.application());
        assertThat(ocr.orderId()).as("the order the replace names").isEqualTo("900");
        assertThat(ocr.clOrdId()).isEqualTo("O1-R");
        assertThat((char) ocr.cxlRejResponseTo()).isEqualTo('2');
        assertThat(ocr.cxlRejReason()).isEqualTo(99);
        assertThat(ocr.text()).startsWith("Rate limit exceeded");
        assertThat(core.commands()).hasSize(2);
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(3);
    }

    @Test
    @DisplayName("THR-2: a cancel and a mass cancel the throttle rejects (with weights that count them) get an "
            + "OrderCancelReject and an OrderMassCancelReport rejected")
    void throttleRejectsCancels() {
        TestClient client = fixture.established();
        FixpSession session = fixture.session(CLIENT);
        FixpOrderRequests requests = new FixpOrderRequests(core.core());
        int length = request(r -> {
            r.clOrdId = "X1";
            r.origClOrdId = "NOPE";
        }).sbeCancel(out);
        assertThat(requests.reject(session, 5L, SbeRequestViews.ORDER_CANCEL_REQUEST, out, 0, length, "Rate limit"))
                .isTrue();
        length = request(r -> r.clOrdId = "M2").sbeMassCancel(out);
        assertThat(requests.reject(session, 6L, SbeRequestViews.ORDER_MASS_CANCEL_REQUEST, out, 0, length,
                "Rate limit")).isTrue();
        fixture.poll();

        OrderCancelRejectDecoder ocr = cancelReject(client.application());
        assertThat(ocr.orderId()).isEqualTo("NONE");
        assertThat((char) ocr.cxlRejResponseTo()).isEqualTo('1');
        TestClient.Frame f = client.application();
        assertThat(f.templateId()).isEqualTo(OrderMassCancelReportDecoder.TEMPLATE_ID);
        OrderMassCancelReportDecoder r = new OrderMassCancelReportDecoder().wrap(f.buffer(), f.body(), f.blockLength(),
                f.version());
        assertThat(r.clOrdId()).isEqualTo("M2");
        assertThat((char) r.massCancelRequestType()).isEqualTo('7');
        assertThat((char) r.massCancelResponse()).isEqualTo('0');
        assertThat(r.massCancelRejectReason()).isEqualTo(99);
        assertThat(r.text()).isEqualTo("Rate limit");
    }

    @Test
    @DisplayName("design §9: a short block is a decoding error before the catalog's gate: a disabled mass cancel "
            + "with one ends the connection and is not accepted")
    void shortBlockBeforeTheCatalog() {
        limits.featureSet().update(MarketFeatureSet.empty());
        TestClient client = fixture.established();
        int length = request(r -> r.clOrdId = "M1").sbeMassCancel(out);
        out.putShort(Sofh.HEADER_LENGTH, (short) 8, java.nio.ByteOrder.LITTLE_ENDIAN);
        client.bytes(SbeRequest.bytes(out, length));
        fixture.poll();

        assertThat(client.terminateMessage().reason()).isEqualTo(FixpOrderRequests.BLOCK_TOO_SHORT);
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isZero();
    }

    @Test
    @DisplayName("Feature 034: a mass cancel the catalog does not enable is refused before the throttle counts it")
    void catalogRefusal() {
        limits.featureSet().update(MarketFeatureSet.empty());
        TestClient client = fixture.established();
        massCancel(client, request(r -> r.clOrdId = "M1"));
        newOrder(client, new SbeRequest());
        fixture.poll();

        BusinessMessageRejectDecoder bmr = businessReject(client.application());
        assertThat(bmr.refSeqNum()).isEqualTo(1);
        assertThat(bmr.businessRejectReason()).isEqualTo((short) UnsupportedMessageReject.UNSUPPORTED_MESSAGE_TYPE);
        assertThat(bmr.text()).isEqualTo(FeatureRejectText.forValue(MassOpFeature.MASS_CANCEL));
        assertThat(core.commands()).as("the order still had the bucket's token").hasSize(2);
        assertThat(fixture.session(CLIENT).state().highestAccepted()).isEqualTo(2);
    }

    @Test
    @DisplayName("without a registration nothing is applied and the message is not accepted")
    void withoutARegistration() {
        fixture.close();
        FixpOrderRequests requests = new FixpOrderRequests(core.core());
        fixture = new FixpFixture(FixpFixture.SETTINGS, FixpStores.inMemory(FixpFixture.GEOMETRY,
                FixpEvictionListener.warning()), requests);
        TestClient client = fixture.established();
        newOrder(client, new SbeRequest());
        fixture.poll();

        assertThat(core.commands()).isEmpty();
        assertThat(fixture.session(CLIENT).highestAccepted()).isZero();
        FixpSession session = fixture.session(CLIENT);
        assertThat(requests.reject(session, 9L, SbeRequestViews.NEW_ORDER_SINGLE, out, 0, 0, "throttled"))
                .as("answered as unsupported without a registration").isTrue();
        fixture.poll();
        assertThat(businessReject(Objects.requireNonNull(client.next())).refSeqNum()).isEqualTo(9L);
    }

    @Test
    @DisplayName("an order reject echoes what the request had: no ClOrdID or Symbol, Buy for no side, no Text; one "
            + "the store cannot take is marked failed")
    void orderRejectEcho() {
        TestClient client = fixture.established();
        SbeRequestViews views = new SbeRequestViews();
        request(r -> {
            r.clOrdId = "";
            r.symbol = "";
            r.side = 0;
        }).sbeOrder(out, false);
        views.wrap(SbeRequestViews.NEW_ORDER_SINGLE, out, 0);
        FixpRejectSink sink = new FixpRejectSink(new SbeReportEncoder());
        sink.begin(fixture.session(CLIENT), 7L, views).rejectOrderWithReason(5L, 0, "");
        assertThat(sink.failed()).isFalse();
        fixture.poll();

        ExecutionReportDecoder er = executionReport(client.application());
        assertThat(er.orderId()).isEqualTo(5L);
        assertThat(er.clOrdId()).isEmpty();
        assertThat(er.symbol()).isEmpty();
        assertThat((char) er.side()).isEqualTo('1');
        assertThat(er.text()).isEmpty();

        sink.begin(fixture.session(FixpFixture.SECURE), 8L, views).rejectOrder(6L, "no store yet");
        assertThat(sink.failed()).as("a session with no FIXP session has no store").isTrue();
    }

    @Test
    @DisplayName("design §9: a throttled request whose block is short ends the connection, as on arrival, and is "
            + "not answered")
    void throttledShortBlock() {
        TestClient client = fixture.established();
        FixpSession session = fixture.session(CLIENT);
        int length = new SbeRequest().sbeOrder(out, false);
        out.putShort(Sofh.HEADER_LENGTH, (short) 8, java.nio.ByteOrder.LITTLE_ENDIAN);
        assertThat(new FixpOrderRequests(core.core()).reject(session, 3L, SbeRequestViews.NEW_ORDER_SINGLE, out, 0,
                length, "Rate limit")).isFalse();
        fixture.poll();

        assertThat(client.terminateMessage().reason()).isEqualTo(FixpOrderRequests.BLOCK_TOO_SHORT);
    }
}
