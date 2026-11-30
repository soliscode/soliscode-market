/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.fixoe.OeSessionDialects;

import uk.co.real_logic.artio.session.Session;

/// T-0181 (Feature 040 Rule NEG-3): binds the order-entry library's sessions to their dialects in
/// [OeSessionDialects], for [ArtioMarketAcceptor]. The drop-copy library shares the acceptor, with
/// session ids that overlap, and an Artio session does not say which library holds it: so the
/// order-entry library's acquire handler marks each session it hands over ([#acquiring]), by id and
/// object, and only a marked session, or a message from the order-entry library, is bound.
///
/// Thread safety: the marks are written on the order-entry poll thread and read on both poll threads;
/// bindings are written on the order-entry poll thread only.
final class OeSessionBinding {

    private static final long MSG_TYPE_NEW_ORDER_SINGLE = 'D';
    private static final long MSG_TYPE_ORDER_CANCEL_REQUEST = 'F';
    private static final long MSG_TYPE_ORDER_CANCEL_REPLACE = 'G';
    private static final long MSG_TYPE_ORDER_MASS_CANCEL = 'q';

    private final OeSessionDialects dialects;
    private final OeApplVerIdValidator applVerIds;
    /// Weak: a session the library no longer holds is not kept alive by its mark.
    private final ConcurrentHashMap<Long, WeakReference<Session>> orderEntryLibrarySessions =
            new ConcurrentHashMap<>();

    OeSessionBinding(final OeSessionDialects dialectsArg) {
        this.dialects = dialectsArg;
        this.applVerIds = new OeApplVerIdValidator(dialectsArg.defaultDialect());
    }

    /// Whether the session's dialect refuses an application message, which it has then answered: a
    /// header `ApplVerID (1128)` other than a FIXT.1.1 dialect's, with a session reject (Rule NEG-4);
    /// an order-entry message type the dialect does not decode, with a `35=j` (Rule DEC-4). On the
    /// order-entry poll thread.
    ///
    /// @return `true` if refused
    boolean refuses(final Session session, final long messageType, final String msgTypeStr,
            final InboundOrderContext context, final OeRejectSender rejects) {
        OeSessionDialects.Dialect dialect = dialects.forSession(session.id());
        if (!applVerIds.accept(session, dialect, context)) {
            return true;
        }
        if (isDialectMessage(messageType) && !dialect.supportsInbound(msgTypeStr)) {
            rejects.sendBusinessMessageReject(session, msgTypeStr, dialect.unsupportedText());
            return true;
        }
        return false;
    }

    /// Whether a message type is one a dialect plugin decodes (Feature 040 §3.1).
    static boolean isDialectMessage(final long messageType) {
        return messageType == MSG_TYPE_NEW_ORDER_SINGLE || messageType == MSG_TYPE_ORDER_CANCEL_REQUEST
                || messageType == MSG_TYPE_ORDER_CANCEL_REPLACE || messageType == MSG_TYPE_ORDER_MASS_CANCEL;
    }

    /// The order-entry library is handing this session over, before `onSessionAcquired`.
    void acquiring(final Session session) {
        orderEntryLibrarySessions.put(session.id(), new WeakReference<>(session));
    }

    /// At `onSessionAcquired`, first: binds a session of the order-entry library.
    ///
    /// @return `null`, or why the session could not have the dialect resolved for it
    @Nullable String onAcquired(final Session session) {
        return fromOrderEntryLibrary(session) ? bind(session) : null;
    }

    /// At `onSessionStart`: a Logon reaching a session the library already holds takes its record.
    void onSessionStart(final Session session) {
        if (fromOrderEntryLibrary(session)) {
            dialects.onLogonWithoutAcquisition(session.id(), session.connectionId());
        }
    }

    /// A message before the session's acquisition (the lazy registration): binds it if it came from
    /// the order-entry library.
    ///
    /// @return `null`, or why the session could not have the dialect resolved for it
    @Nullable String onEarlyMessage(final Session session, final boolean orderEntryLibrary) {
        return orderEntryLibrary ? bind(session) : null;
    }

    private @Nullable String bind(final Session session) {
        return dialects.onAcquired(session.id(), session.compositeKey().remoteCompId(), session.connectionId(),
                session.beginString());
    }

    @SuppressWarnings("ReferenceEquality") // the order-entry library's object, not a drop-copy one of the same id
    private boolean fromOrderEntryLibrary(final Session session) {
        WeakReference<Session> marked = orderEntryLibrarySessions.get(session.id());
        return marked != null && marked.get() == session;
    }
}
