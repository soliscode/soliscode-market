/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeThrottleExtension;
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.api.fixoe.spi.OeUserRequestView;
import com.soliscode.market.api.fixoe.spi.OeUserResponseView;
import com.soliscode.market.api.fixoe.spi.ThrottleDescription;
import com.soliscode.market.session.fixoe.MutableOeRejectView;

import uk.co.real_logic.artio.session.Session;

/// T-0376: the FIX throttle extension on the order-entry sessions whose dialect has it (Feature 027
/// Rules TX-1 to TX-7, Feature 040 Rule CAP-3). It decides at logon whether a session uses it, and
/// sends what the extension adds: the limits in a `UserNotification (35=CB)` at logon, after a runtime
/// change and as the warning; the answer to a `UserRequest (35=BE)`; and the throttle's rejects as
/// `BusinessMessageReject (35=j)` with `BusinessRejectReason` 8, 9 or 10.
///
/// Called on the order-entry library's poller thread, the one that receives the sessions' messages.
final class FixThrottleExtension {

    /// `UserStatus (926)` 1: logged in.
    static final int USER_STATUS_LOGGED_IN = 1;
    /// `UserStatus (926)` 3: user not recognised.
    static final int USER_STATUS_NOT_RECOGNISED = 3;
    /// `UserStatus (926)` 6: other.
    static final int USER_STATUS_OTHER = 6;
    /// `UserStatus (926)` 9: throttle parameters changed.
    static final int USER_STATUS_THROTTLE_CHANGED = 9;
    /// `UserRequestType (924)` 4: request individual user status.
    static final int USER_REQUEST_STATUS = 4;
    /// `UserRequestType (924)` 5: request throttle limit.
    static final int USER_REQUEST_THROTTLE_LIMIT = 5;
    /// The `UserStatusText` of a `UserRequest` of a type the venue does not answer (Rule TX-3).
    static final String UNSUPPORTED_TYPE = "Unsupported UserRequestType";
    /// The free text when the session's throttle is off (Rule TX-4).
    static final String NO_THROTTLE = "No throttle applies.";

    private static final Logger LOG = LoggerFactory.getLogger(FixThrottleExtension.class);

    private final OeOutboundSender sender;
    private final MessageWeightTable weights;
    private final Notification notification = new Notification();
    private final Response response = new Response();
    private final MutableOeRejectView reject = new MutableOeRejectView();

    /// Creates the extension's side of the order-entry sessions.
    ///
    /// @param senderArg what sends to the sessions, in their dialects
    /// @param weightsArg the message weights, for the limits' description
    FixThrottleExtension(final OeOutboundSender senderArg, final MessageWeightTable weightsArg) {
        this.sender = senderArg;
        this.weights = weightsArg;
    }

    /// Rule TX-1: the extension of a session's dialect, if the session's settings turn it on and the
    /// dialect has it.
    ///
    /// @param settings the session's settings
    /// @param plugin the session's dialect, or `null`
    /// @return the extension, or `null` when the session does not use it
    static @Nullable OeThrottleExtension forSession(final SessionThrottleSettings settings,
            final @Nullable OeFixFormatPlugin plugin) {
        return settings.extensionEnabled() && plugin != null && plugin.capabilities().throttleExtension()
                ? plugin.throttleExtension() : null;
    }

    /// At a session's logon, when its dialect is bound: records whether it uses the extension, for
    /// the life of the session (Rule TX-1), and announces its limits if it does and its settings ask
    /// (Rule TX-2).
    ///
    /// @param session the session
    /// @param ctx its rate-limit state
    /// @param plugin its dialect, or `null`
    /// @param connected whether its participant is connected (not a session taken over offline)
    void loggedOn(final Session session, final SessionRateLimitContext ctx, final @Nullable OeFixFormatPlugin plugin,
            final boolean connected) {
        ctx.extension(forSession(ctx.settings(), plugin));
        if (ctx.extension() != null && connected && ctx.settings().extensionNotifyOnLogon()) {
            notify(session, ctx, USER_STATUS_LOGGED_IN, null, null);
        }
    }

    /// Rule TX-4: a runtime change of the session's announced limits; the session is told the new ones.
    ///
    /// @param session the session
    /// @param ctx its rate-limit state
    void limitsChanged(final Session session, final SessionRateLimitContext ctx) {
        if (ctx.extension() != null) {
            notify(session, ctx, USER_STATUS_THROTTLE_CHANGED, null, null);
        }
    }

    /// Rule TX-7: the warning, on a session with the extension.
    ///
    /// @param session the session
    /// @param ctx its rate-limit state
    /// @param text the warning's text (Rule RL-8)
    /// @return whether it was sent this way; `false` on a session without the extension
    boolean warn(final Session session, final SessionRateLimitContext ctx, final String text) {
        if (ctx.extension() == null) {
            return false;
        }
        notify(session, ctx, USER_STATUS_OTHER, text, ThrottleDescription.Action.WARNING);
        return true;
    }

    /// Rule TX-3: answers a `UserRequest` on a session with the extension. It is not rate-limited.
    ///
    /// @param session the session
    /// @param ctx its rate-limit state, or `null`
    /// @param buffer the message's buffer
    /// @param offset its offset
    /// @param length its length
    /// @return whether it was answered; `false` on a session without the extension
    boolean userRequest(final Session session, final @Nullable SessionRateLimitContext ctx,
            final DirectBuffer buffer, final int offset, final int length) {
        OeThrottleExtension extension = ctx != null ? ctx.extension() : null;
        if (ctx == null || extension == null) {
            return false;
        }
        byte[] bytes = new byte[length];
        buffer.getBytes(offset, bytes);
        extension.decodeUserRequest(bytes, 0, length, request -> answer(session, ctx, request));
        return true;
    }

    /// Rule TX-6: the throttle's reject of a message on a session with the extension.
    ///
    /// @param session the session
    /// @param msgType the message's `MsgType`
    /// @param refId its `ClOrdID`, or its type's identifier (empty for none)
    /// @param refSeqNum its `MsgSeqNum` (0 if not known)
    /// @param reason `BusinessRejectReason` 8, 9 or 10
    /// @param text the reject's text (Rule RL-6)
    void reject(final Session session, final String msgType, final String refId, final int refSeqNum,
            final int reason, final String text) {
        reject.set(msgType, reason, refId, text);
        if (refSeqNum > 0) {
            reject.refSeqNum(refSeqNum);
        }
        long position = sender.sendBusinessReject(session, reject);
        if (position < 0L) {
            LOG.warn("Rate limit: the BusinessMessageReject of 35={} id={} to {} was not sent ({})", msgType, refId,
                    session.compositeKey(), position);
        }
    }

    private void answer(final Session session, final SessionRateLimitContext ctx, final OeUserRequestView request) {
        int type = request.userRequestType();
        response.userRequestId = request.userRequestId().toString();
        response.username = request.username().toString();
        response.throttle = null;
        response.userStatusText = "";
        if (type == USER_REQUEST_STATUS || type == USER_REQUEST_THROTTLE_LIMIT) {
            if (session.compositeKey().remoteCompId().contentEquals(request.username())) {
                response.userStatus = USER_STATUS_LOGGED_IN;
                response.throttle = describe(ctx.settings(), null);
                response.userStatusText = text(ctx.settings());
            } else {
                response.userStatus = USER_STATUS_NOT_RECOGNISED;
            }
        } else {
            response.userStatus = USER_STATUS_OTHER;
            response.userStatusText = UNSUPPORTED_TYPE;
        }
        long position = sender.sendUserResponse(session, response);
        if (position < 0L) {
            LOG.warn("Rate limit: the UserResponse to {} was not sent ({})", session.compositeKey(), position);
        }
    }

    private void notify(final Session session, final SessionRateLimitContext ctx, final int userStatus,
            final @Nullable String text, final ThrottleDescription.@Nullable Action action) {
        notification.userStatus = userStatus;
        notification.throttle = describe(ctx.settings(), action);
        notification.text = text != null ? text : text(ctx.settings());
        long position = sender.sendUserNotification(session, notification);
        if (position < 0L) {
            LOG.warn("Rate limit: the UserNotification (UserStatus {}) to {} was not sent ({})", userStatus,
                    session.compositeKey(), position);
        }
    }

    /// Rule TX-4: the session's limit as a `ThrottleParamsGrp` describes it, or `null` when its
    /// throttle is off.
    ///
    /// @param settings the session's settings
    /// @param action the action to give in place of the session's ([ThrottleDescription.Action#WARNING]
    ///        for the warning), or `null`
    /// @return the description, or `null`
    @Nullable ThrottleDescription describe(final SessionThrottleSettings settings,
            final ThrottleDescription.@Nullable Action action) {
        if (!settings.enabled()) {
            return null;
        }
        ThrottleDescription.Action a = action != null ? action
                : settings.action() == RateLimitAction.QUEUE ? ThrottleDescription.Action.QUEUE_INBOUND
                : ThrottleDescription.Action.REJECT;
        return new ThrottleDescription((int) Math.round(settings.refillPerSecond()), 1, a, weights.countedTypes());
    }

    /// Rule TX-4: what the group cannot say: the burst capacity, the weights other than 0 and 1, the
    /// queue's bounds under `QUEUE`, discarding under `DROP`, and the disconnection threshold.
    ///
    /// @param settings the session's settings
    /// @return the text
    String text(final SessionThrottleSettings settings) {
        if (!settings.enabled()) {
            return NO_THROTTLE;
        }
        StringBuilder b = new StringBuilder("Burst capacity ").append(number(settings.capacity())).append('.');
        double refill = settings.refillPerSecond();
        if (refill != Math.rint(refill)) {
            b.append(" Refill ").append(number(refill)).append(" per second.");
        }
        for (final String type : weights.countedTypes()) {
            double w = weights.weightFor(type);
            if (w != 1.0) {
                b.append(" 35=").append(type).append(" counts ").append(number(w)).append('.');
            }
        }
        switch (settings.action()) {
            case QUEUE -> b.append(" Over-limit messages are queued: at most ").append(settings.queueMaxMessages())
                    .append(", for at most ").append(settings.queueMaxWaitNanos() / 1_000_000L).append(" ms.");
            case DROP -> b.append(" Over-limit messages are discarded without reply.");
            default -> { }
        }
        if (settings.disconnectEnabled()) {
            b.append(" Disconnect after ").append(settings.disconnectMaxThrottled()).append(" throttled messages in ")
                    .append(settings.disconnectWindowSeconds()).append(" s.");
        }
        return b.toString();
    }

    private static String number(final double value) {
        return value == Math.rint(value) && Math.abs(value) < Long.MAX_VALUE ? Long.toString((long) value)
                : Double.toString(value);
    }

    /// The notification being sent; reused.
    private static final class Notification implements OeUserNotificationView {
        private int userStatus;
        private CharSequence text = "";
        private @Nullable ThrottleDescription throttle;

        @Override
        public int userStatus() {
            return userStatus;
        }

        @Override
        public CharSequence text() {
            return text;
        }

        @Override
        public @Nullable ThrottleDescription throttle() {
            return throttle;
        }
    }

    /// The response being sent; reused.
    private static final class Response implements OeUserResponseView {
        private CharSequence userRequestId = "";
        private CharSequence username = "";
        private int userStatus;
        private CharSequence userStatusText = "";
        private @Nullable ThrottleDescription throttle;

        @Override
        public CharSequence userRequestId() {
            return userRequestId;
        }

        @Override
        public CharSequence username() {
            return username;
        }

        @Override
        public int userStatus() {
            return userStatus;
        }

        @Override
        public CharSequence userStatusText() {
            return userStatusText;
        }

        @Override
        public @Nullable ThrottleDescription throttle() {
            return throttle;
        }
    }
}
