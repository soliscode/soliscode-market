/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.ThrottleDescription;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0376: the FIX throttle extension's messages on the wire, through the FIX 5.0 SP2 dialect (Feature 027
/// Rules TX-1 to TX-4, TX-6, TX-7; AC-RL-68 to AC-RL-71, AC-RL-73, AC-RL-76).
@Tag("unit")
class FixThrottleExtensionTest {

    private static final String SP2_CLIENT = "SP2CLIENT";
    private static final String FIX44_CLIENT = "FIX44CLIENT";

    private final OeFixFormatPlugin sp2 = new Fix50Sp2OeStandardPlugin();
    private final OeFixFormatPlugin fix44 = new Fix44OeStandardPlugin();
    private final OeSessionDialects dialects = dialects();
    private final OeOutboundSender sender = new OeOutboundSender(dialects);
    private final FixThrottleExtension extension = new FixThrottleExtension(sender, MessageWeightTable.defaults());
    private final RateLimitSettings venue = RateLimitSettings.withDefaults(true);
    private final List<String> sent = new ArrayList<>();
    private final Session sp2Session = session(1L, SP2_CLIENT);
    private final Session fix44Session = session(2L, FIX44_CLIENT);

    FixThrottleExtensionTest() {
        venue.setSessionCapacity(500);
        venue.setSessionRefillPerSecond(100);
        venue.setAction(RateLimitAction.REJECT);
        dialects.onAcquired(1L, SP2_CLIENT, 50L, "FIXT.1.1");
        dialects.onAcquired(2L, FIX44_CLIENT, 51L, "FIX.4.4");
    }

    private OeSessionDialects dialects() {
        List<OeFixFormatPlugin> plugins = List.of(fix44, sp2);
        Map<String, DialectIdentity> identities = Map.of(
                fix44.manifest().formatId(), DialectIdentity.of(fix44.manifest()),
                sp2.manifest().formatId(), DialectIdentity.of(sp2.manifest()));
        SessionDialectResolver resolver = new SessionDialectResolver(Map.of(SP2_CLIENT, sp2.manifest().formatId()),
                id -> Optional.ofNullable(identities.get(id)), fix44.manifest().formatId());
        return new OeSessionDialects(plugins, fix44.manifest().formatId(), resolver, true,
                OeSessionSetup.byVersion("FIX.4.4"), new Fix44OeStandardPlugin());
    }

    private SessionRateLimitContext context(final boolean extensionOn, final boolean notifyOnLogon) {
        SessionThrottleSettings settings = new SessionThrottleSettings(venue, SessionRateLimitOverride.inheritAll(),
                extensionOn, notifyOnLogon);
        return new SessionRateLimitContext("S", settings, null);
    }

    private SessionRateLimitContext loggedOn(final boolean notifyOnLogon) {
        SessionRateLimitContext ctx = context(true, notifyOnLogon);
        extension.loggedOn(sp2Session, ctx, sp2, true);
        return ctx;
    }

    @Test
    @DisplayName("AC-RL-68: a UserNotification with UserStatus 1, the TX-4 group and its text follows the logon")
    void theLimitsAreAnnouncedAtLogon() {
        SessionRateLimitContext ctx = loggedOn(true);

        assertThat(ctx.extension()).isNotNull();
        assertThat(sent).singleElement().asString()
                .startsWith("8=FIXT.1.1|").contains("|35=CB|", "|926=1|", "|1610=1|", "|1612=0|", "|1613=100|",
                        "|1614=1|", "|1615=0|", "|1611=2|", "|1618=5|", "|1619=AJ|1619=D|1619=G|1619=R|1619=S|",
                        "|58=Burst capacity 500.|");
    }

    @Test
    @DisplayName("TX-1, TX-2: without notify-on-logon, or without the extension, nothing is sent at logon")
    void noAnnouncementWithoutItsSettingOrTheExtension() {
        SessionRateLimitContext quiet = loggedOn(false);
        SessionRateLimitContext off = context(false, true);
        extension.loggedOn(sp2Session, off, sp2, true);
        SessionRateLimitContext fix44Ctx = context(true, true);
        extension.loggedOn(fix44Session, fix44Ctx, fix44, true);
        SessionRateLimitContext away = context(true, true);
        extension.loggedOn(sp2Session, away, sp2, false);

        assertThat(sent).isEmpty();
        assertThat(quiet.extension()).isNotNull();
        assertThat(off.extension()).isNull();
        assertThat(fix44Ctx.extension()).as("a FIX 4.4 dialect has no extension").isNull();
        assertThat(away.extension()).as("a session taken over offline is told at its participant's logon")
                .isNotNull();
    }

    @Test
    @DisplayName("AC-RL-69: a UserRequest of type 4 or 5 for the session's own user gets UserStatus 1 and its limits")
    void aUserRequestForTheSessionsOwnUserGetsItsLimits() {
        SessionRateLimitContext ctx = loggedOn(false);

        assertThat(extension.userRequest(sp2Session, ctx, userRequest("R1", 5, SP2_CLIENT), 0,
                userRequestLength("R1", 5, SP2_CLIENT))).isTrue();
        assertThat(extension.userRequest(sp2Session, ctx, userRequest("R2", 4, SP2_CLIENT), 0,
                userRequestLength("R2", 4, SP2_CLIENT))).isTrue();

        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("|35=BF|", "|923=R1|", "|553=SP2CLIENT|", "|926=1|", "|1610=1|",
                "|1613=100|", "|927=Burst capacity 500.|").doesNotContain("|58=");
        assertThat(sent.get(1)).contains("|923=R2|", "|926=1|", "|1610=1|");
    }

    @Test
    @DisplayName("AC-RL-70: another user gets UserStatus 3 and no limits; another type gets 6 and its text")
    void otherUsersAndTypes() {
        SessionRateLimitContext ctx = loggedOn(false);

        extension.userRequest(sp2Session, ctx, userRequest("R3", 5, "SOMEONE"), 0,
                userRequestLength("R3", 5, "SOMEONE"));
        extension.userRequest(sp2Session, ctx, userRequest("R4", 7, SP2_CLIENT), 0,
                userRequestLength("R4", 7, SP2_CLIENT));

        assertThat(sent.get(0)).contains("|923=R3|", "|553=SOMEONE|", "|926=3|").doesNotContain("1610=", "927=");
        assertThat(sent.get(1)).contains("|923=R4|", "|926=6|", "|927=Unsupported UserRequestType|")
                .doesNotContain("1610=");
        assertThat(ctx.tokenBucket().tokens()).as("a UserRequest takes no tokens").isEqualTo(500.0);
    }

    @Test
    @DisplayName("TX-3: a session without the extension does not answer a UserRequest here")
    void aSessionWithoutTheExtensionDoesNotAnswer() {
        SessionRateLimitContext off = context(false, false);
        extension.loggedOn(sp2Session, off, sp2, true);

        assertThat(extension.userRequest(sp2Session, off, userRequest("R5", 5, SP2_CLIENT), 0,
                userRequestLength("R5", 5, SP2_CLIENT))).isFalse();
        assertThat(extension.userRequest(sp2Session, null, userRequest("R6", 5, SP2_CLIENT), 0,
                userRequestLength("R6", 5, SP2_CLIENT))).isFalse();
        assertThat(sent).isEmpty();
    }

    @Test
    @DisplayName("AC-RL-69: a runtime change sends UserStatus 9 and the new group; switched off, no group")
    void aRuntimeChangeIsAnnounced() {
        SessionRateLimitContext ctx = loggedOn(false);
        assertThat(ctx.takeAnnouncedLimitsChange()).isFalse();

        venue.setSessionRefillPerSecond(50);
        assertThat(ctx.takeAnnouncedLimitsChange()).isTrue();
        extension.limitsChanged(sp2Session, ctx);
        venue.setSessionRefillPerSecond(50);
        assertThat(ctx.takeAnnouncedLimitsChange()).as("written with its old value").isFalse();
        venue.setEnabled(false);
        assertThat(ctx.takeAnnouncedLimitsChange()).isTrue();
        extension.limitsChanged(sp2Session, ctx);
        venue.setWarningThresholdPct(20.0);

        assertThat(ctx.takeAnnouncedLimitsChange()).as("the warning threshold is not announced").isFalse();
        assertThat(sent.get(0)).contains("|35=CB|", "|926=9|", "|1613=50|");
        assertThat(sent.get(1)).contains("|926=9|", "|58=No throttle applies.|").doesNotContain("1610=");
    }

    @Test
    @DisplayName("AC-RL-71: the group's action per session action, and the text of what it cannot say")
    void theGroupAndItsText() {
        SessionRateLimitContext ctx = context(true, false);
        SessionThrottleSettings s = ctx.settings();

        venue.setAction(RateLimitAction.QUEUE);
        venue.setQueueMaxMessages(20);
        venue.setQueueMaxWaitMillis(250);
        assertThat(Objects.requireNonNull(extension.describe(s, null))).satisfies(d -> {
            assertThat(d.action()).isEqualTo(ThrottleDescription.Action.QUEUE_INBOUND);
            assertThat(d.messages()).isEqualTo(100);
            assertThat(d.countedMsgTypes()).containsExactly("AJ", "D", "G", "R", "S");
        });
        assertThat(extension.text(s)).isEqualTo("Burst capacity 500. Over-limit messages are queued: at most 20, "
                + "for at most 250 ms.");

        venue.setAction(RateLimitAction.DROP);
        venue.setDisconnectEnabled(true);
        venue.setDisconnectMaxThrottled(500);
        venue.setDisconnectWindowSeconds(10);
        assertThat(Objects.requireNonNull(extension.describe(s, null)).action())
                .isEqualTo(ThrottleDescription.Action.REJECT);
        assertThat(extension.text(s)).isEqualTo("Burst capacity 500. Over-limit messages are discarded without "
                + "reply. Disconnect after 500 throttled messages in 10 s.");
    }

    @Test
    @DisplayName("TX-4: weights other than 0 and 1, and a refill that is not whole, are in the text")
    void weightsAndRefillInTheText() {
        FixThrottleExtension weighted = new FixThrottleExtension(sender,
                MessageWeightTable.of(1.0, 0.0, 2.0, 0.0, 1.0, 1.0, 1.0, 0.5));
        venue.setSessionRefillPerSecond(2.5);

        assertThat(weighted.text(context(true, false).settings())).isEqualTo(
                "Burst capacity 500. Refill 2.5 per second. 35=G counts 2. 35=Z counts 0.5.");
    }

    @Test
    @DisplayName("AC-RL-76: the warning is a UserNotification with UserStatus 6, ThrottleAction 4 and its text")
    void theWarning() {
        SessionRateLimitContext ctx = loggedOn(false);

        assertThat(extension.warn(sp2Session, ctx, "Rate limit warning: 10/500 tokens remaining (2%)")).isTrue();
        assertThat(extension.warn(sp2Session, context(false, false), "x")).isFalse();

        assertThat(sent).singleElement().asString().contains("|35=CB|", "|926=6|", "|1611=4|",
                "|58=Rate limit warning: 10/500 tokens remaining (2%)|");
    }

    @Test
    @DisplayName("TX-6: a throttle reject is a BusinessMessageReject with its reason, RefSeqNum and id")
    void theReject() {
        extension.reject(sp2Session, "D", "C-9", 42, ThrottleHost.REJECT_THROTTLED_ON_REQUEST,
                "Rate limit exceeded: session message rate");

        assertThat(sent).singleElement().asString().contains("|35=j|", "|45=42|", "|372=D|", "|379=C-9|",
                "|380=10|", "|58=Rate limit exceeded: session message rate|");
    }

    @Test
    @DisplayName("AC-RL-73: the report of a released order carries ThrottleStatus 1 and its ThrottleInst, once")
    void theReportOfAReleasedOrder() {
        sender.releasedRequests().record(1L, "C-1", SessionRateLimitContext.THROTTLE_INST_QUEUE);
        sender.releasedRequests().record(1L, "C-2", SessionRateLimitContext.NO_THROTTLE_INST);
        sender.releasedRequests().record(1L, "C-3", SessionRateLimitContext.NO_THROTTLE_INST);

        MutableOeExecReportView status = report("C-1");
        status.execType(OeExecType.ORDER_STATUS);
        sender.sendExecutionReport(sp2Session, status);
        sender.sendExecutionReport(sp2Session, report("C-1"));
        sender.sendExecutionReport(sp2Session, report("C-1"));
        sender.sendExecutionReport(sp2Session, report("C-2"));
        sender.sendExecutionReport(sp2Session, report("C-4"));
        sender.releasedRequests().forget(1L);

        assertThat(sent.get(0)).as("a status report answers a status request").doesNotContain("1609=");
        assertThat(sent.get(1)).contains("|1609=1|", "|1685=1|");
        assertThat(sent.get(2)).as("only the first report answers it").doesNotContain("1609=");
        assertThat(sent.get(3)).contains("|1609=1|").doesNotContain("1685=");
        assertThat(sent.get(4)).as("an order never queued").doesNotContain("1609=");
        assertThat(sender.releasedRequests().isEmpty()).as("a session's marks go at its disconnection").isTrue();
    }

    @Test
    @DisplayName("TX-6: a cancel's reject takes its mark, and carries no ThrottleResponse")
    void aCancelRejectTakesTheMark() {
        sender.releasedRequests().record(1L, "X-1", SessionRateLimitContext.NO_THROTTLE_INST);
        MutableOeCancelRejectView cancelReject = new MutableOeCancelRejectView();
        cancelReject.set("7", "X-1", "C-1", OeOrdStatus.NEW, true, 1, "Unknown order");

        sender.sendOrderCancelReject(sp2Session, cancelReject);

        assertThat(sender.releasedRequests().isEmpty()).isTrue();
        assertThat(sent).singleElement().asString().contains("|35=9|").doesNotContain("1609=");
    }

    @Test
    @DisplayName("TX-1: a session whose dialect has no extension is sent no UserNotification or UserResponse")
    void noUserMessagesWithoutTheExtension() {
        SessionRateLimitContext ctx = loggedOn(false);
        extension.limitsChanged(fix44Session, ctx);
        extension.userRequest(fix44Session, ctx, userRequest("R7", 5, FIX44_CLIENT), 0,
                userRequestLength("R7", 5, FIX44_CLIENT));

        assertThat(sent).isEmpty();
    }

    private static MutableOeExecReportView report(final String clOrdId) {
        MutableOeExecReportView v = new MutableOeExecReportView();
        v.orderId(7L);
        v.execId("E-1");
        v.execType(OeExecType.NEW);
        v.ordStatus(OeOrdStatus.NEW);
        v.clOrdId(clOrdId);
        v.symbol("AAPL");
        v.side(OeSide.BUY, 1);
        return v;
    }

    private static String userRequestText(final String id, final int type, final String username) {
        return "8=FIXT.1.1\u00019=0\u000135=BE\u000149=" + SP2_CLIENT + "\u000156=MARKET\u000134=3\u0001923=" + id
                + "\u0001924=" + type + "\u0001553=" + username + "\u000110=000\u0001";
    }

    private static DirectBuffer userRequest(final String id, final int type, final String username) {
        return new UnsafeBuffer(userRequestText(id, type, username).getBytes(StandardCharsets.US_ASCII));
    }

    private static int userRequestLength(final String id, final int type, final String username) {
        return userRequestText(id, type, username).length();
    }

    private Session session(final long id, final String remote) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn(remote);
        Session session = mock(Session.class);
        when(session.id()).thenReturn(id);
        when(session.compositeKey()).thenReturn(key);
        when(session.lastSentMsgSeqNum()).thenReturn(4);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenAnswer(inv -> {
            DirectBuffer buffer = inv.getArgument(0);
            byte[] bytes = new byte[(int) inv.getArgument(2)];
            buffer.getBytes(inv.getArgument(1), bytes);
            sent.add(new String(bytes, StandardCharsets.US_ASCII).replace('\u0001', '|'));
            return 1L;
        });
        return session;
    }
}
