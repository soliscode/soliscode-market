package com.soliscode.market.session.dialect;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import quickfix.Message;
import quickfix.field.MDReqID;
import quickfix.field.MDUpdateType;
import quickfix.field.MarketDepth;
import quickfix.field.SubscriptionRequestType;
import quickfix.fix44.MarketDataRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class QfjMdRequestViewTest {

    private QfjMdRequestView view;

    @BeforeEach
    void setUp() {
        view = new QfjMdRequestView();
    }

    @AfterEach
    void tearDown() {
        view.unbind();
    }

    @Test
    void readsStandardFields() {
        final MarketDataRequest req = new MarketDataRequest(
                new MDReqID("REQ-1"),
                new SubscriptionRequestType(SubscriptionRequestType.SNAPSHOT_UPDATES),
                new MarketDepth(0));
        req.set(new MDUpdateType(MDUpdateType.INCREMENTAL_REFRESH));
        view.bind(req);

        assertThat(view.mdReqId().toString()).isEqualTo("REQ-1");
        assertThat(view.subscriptionRequestType()).isEqualTo('1');
        assertThat(view.marketDepth()).isZero();
        assertThat(view.mdUpdateType()).isEqualTo(1);
    }

    @Test
    void mdUpdateTypeReturnsNegativeOneWhenAbsent() {
        final MarketDataRequest req = new MarketDataRequest(
                new MDReqID("REQ-2"),
                new SubscriptionRequestType(SubscriptionRequestType.SNAPSHOT),
                new MarketDepth(0));
        view.bind(req);

        assertThat(view.mdUpdateType()).isEqualTo(-1);
    }

    @Test
    void getStringReturnsNullForAbsentTag() {
        final MarketDataRequest req = new MarketDataRequest(
                new MDReqID("REQ-3"),
                new SubscriptionRequestType(SubscriptionRequestType.SNAPSHOT),
                new MarketDepth(0));
        view.bind(req);

        assertThat(view.getString(9999)).isNull();
        assertThat(view.hasField(9999)).isFalse();
    }

    @Test
    void getIntReturnsMinValueForAbsentTag() {
        final MarketDataRequest req = new MarketDataRequest(
                new MDReqID("REQ-4"),
                new SubscriptionRequestType(SubscriptionRequestType.SNAPSHOT),
                new MarketDepth(0));
        view.bind(req);

        assertThat(view.getInt(9999)).isEqualTo(Integer.MIN_VALUE);
        assertThat(view.getChar(9999)).isEqualTo((char) 0);
    }

    @Test
    void readsDialectExtensionTags() {
        final MarketDataRequest req = new MarketDataRequest(
                new MDReqID("REQ-5"),
                new SubscriptionRequestType(SubscriptionRequestType.SNAPSHOT_UPDATES),
                new MarketDepth(5));
        req.setString(20000, "dialect-token-value");
        req.setInt(20001, 42);
        req.setChar(20002, 'Z');
        view.bind(req);

        assertThat(view.hasField(20000)).isTrue();
        assertThat(view.getString(20000).toString()).isEqualTo("dialect-token-value");
        assertThat(view.getInt(20001)).isEqualTo(42);
        assertThat(view.getChar(20002)).isEqualTo('Z');
    }

    @Test
    void unbindClearsTheReference() {
        final MarketDataRequest req = new MarketDataRequest(
                new MDReqID("REQ-6"),
                new SubscriptionRequestType(SubscriptionRequestType.SNAPSHOT),
                new MarketDepth(0));
        view.bind(req);
        view.unbind();

        assertThatThrownBy(() -> view.mdReqId())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not bound");
    }

    @Test
    void unboundAdapterRejectsReads() {
        assertThatThrownBy(() -> view.subscriptionRequestType())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> view.hasField(1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsMessageMissingRequiredMdReqId() {
        final Message msg = new Message();
        view.bind(msg);

        assertThatThrownBy(() -> view.mdReqId())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Tag 262");
    }
}
