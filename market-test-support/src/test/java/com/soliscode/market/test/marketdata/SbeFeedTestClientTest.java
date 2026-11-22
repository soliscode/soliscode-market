/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.FakeFixVenue;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The SBE feed client's control plane against [FakeFixVenue], a loopback socket (its data
/// channel needs a media driver, and is not tested here).
@Tag("integration")
class SbeFeedTestClientTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    private FakeFixVenue venue;
    private SbeFeedTestClient client;

    @BeforeEach
    void setUp() throws IOException {
        venue = new FakeFixVenue();
        client = new SbeFeedTestClient(venue.host(), venue.port(), "SBECLIENT", "VENUE", "/tmp/none");
        client.startControl(new Socket(venue.host(), venue.port()));
    }

    @AfterEach
    void tearDown() {
        client.close();
        venue.close();
    }

    @Test
    void theControlPlaneLogsOnWithAReset() {
        FixView logon = venue.awaitInbound("A", WAIT);

        assertThat(logon.getString(49)).isEqualTo("SBECLIENT");
        assertThat(logon.getString(56)).isEqualTo("VENUE");
        assertThat(logon.getString(141)).isEqualTo("Y");
        assertThat(logon.getInt(34)).isEqualTo(1);
    }

    @Test
    void aRequestNamesEverySymbolAndItsRepliesAreKeptByRequest() {
        String reqId = client.request('1', "AAPL", "MSFT");
        FixView request = venue.awaitInbound("V", WAIT);
        assertThat(request.getString(FixTags.MD_REQ_ID)).isEqualTo(reqId);
        assertThat(request.getChar(263)).isEqualTo('1');
        assertThat(request.getAll(FixTags.SYMBOL)).containsExactly("AAPL", "MSFT");

        venue.send("35=Y|262=" + reqId + "|10001=aeron:udp?endpoint=localhost:4000;stream=7|");
        venue.send("35=Y|262=" + reqId + "|281=0|58=unknown symbol|");
        venue.send("35=Y|262=OTHER|");

        List<SbeFeedTestClient.Reply> replies = client.awaitReplies(reqId, 2, WAIT);
        assertThat(replies).extracting(SbeFeedTestClient.Reply::isReject).containsExactly(false, true);
        assertThat(replies.get(0).fields()).containsEntry(10001, "aeron:udp?endpoint=localhost:4000;stream=7");
        assertThat(client.repliesTo("NONE")).isEmpty();
        assertThatThrownBy(() -> client.awaitReplies(reqId, 3, Duration.ofMillis(50)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("3 control-plane replies to " + reqId);
    }

    @Test
    void aTestRequestIsAnsweredWithItsId() {
        venue.awaitInbound("A", WAIT);
        venue.send("35=1|112=PING|");

        assertThat(venue.awaitInbound("0", WAIT).getString(FixTags.TEST_REQ_ID)).isEqualTo("PING");
    }

    @Test
    void listenNeedsAnAcceptNamingTheLiveChannelAndAStartedClient() {
        SbeFeedTestClient.Reply none = new SbeFeedTestClient.Reply(Map.of(262, "R"));
        SbeFeedTestClient.Reply noStream = new SbeFeedTestClient.Reply(Map.of(10001, "aeron:ipc"));
        SbeFeedTestClient.Reply accept = new SbeFeedTestClient.Reply(Map.of(10001, "aeron:ipc;stream=7"));

        assertThatThrownBy(() -> client.listen(none)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("names no live channel");
        assertThatThrownBy(() -> client.listen(noStream)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("names no live channel");
        assertThatThrownBy(() -> client.listen(accept)).isInstanceOf(IllegalStateException.class)
                .hasMessage("not started");
        assertThat(client.isLiveChannelConnected()).isFalse();
        assertThat(client.trades()).isEmpty();
    }

    @Test
    void theDataWaitsTimeOutWithoutData() {
        assertThatThrownBy(() -> client.awaitSnapshot(7, Duration.ofMillis(30)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("instrument 7");
        assertThatThrownBy(() -> client.awaitTrade(t -> true, Duration.ofMillis(30)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("TradeReport");
    }

    @Test
    void fieldsAreReadInOrderSkippingThoseWithoutATag() {
        Map<Integer, String> fields =
                SbeFeedTestClient.fields("8=FIX.4.4\u000135=Y\u0001=x\u0001junk\u0001262=R1\u0001");

        assertThat(fields).containsExactly(Map.entry(8, "FIX.4.4"), Map.entry(35, "Y"), Map.entry(262, "R1"));
    }

    @Test
    void closeEndsTheSessionAndASecondCloseDoesNothing() {
        client.close();
        client.close();

        assertThatThrownBy(() -> new SbeFeedTestClient("h", 1, "A", "B", "/tmp/none").request('1', "AAPL"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("could not send");
    }
}
