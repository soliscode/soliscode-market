/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.FixpProperties;
import com.soliscode.market.app.config.OeFixProperties;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.app.config.SessionsProperties.SessionConfig;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.SessionRegistry.SessionType;
import com.soliscode.market.session.fixp.FixpFieldLimits;

/// T-0439 (Feature 042): the binary order-entry settings checked at start-up, run by
/// [MarketConfigValidator] so that every refusal is reported together. Each names the session.
///
/// - **SET-1.** A session configured for FIXP while `market.order-entry.fixp.enabled` is `false`,
///   which could log on nowhere. (Two FIXP CompIDs that differ only in case are refused by
///   `FixpConfiguration`, before either session is opened.)
/// - **SET-4.** A FIXP session with a `session-type` other than `ORDER_ENTRY`, an `rfq-role` or an
///   `rfq-cancel-on-disconnect`: the binary schema carries order entry only. In `market_sessions`,
///   whose columns always hold a value, one other than the default (`BOTH`, `true`).
/// - **SET-5.** A FIXP session with a `heartbeat-interval` or a FIX dialect
///   (`market.oe-fix.dialects.<CompID>`): FIXP has its keepalive bounds instead.
/// - **SET-1, shared CompIDs.** A FIXP session's client CompID used by another session too, under
///   another acceptor CompID: the FIX ports and the reports' routing look sessions up by it alone;
///   and one acceptor and client pair declared more than once with a FIXP declaration among them,
///   which the registry would keep as one entry.
/// - **The field limits** (design §5.3), with FIXP enabled, whether or not a session uses it: a
///   configured symbol, security id or type, or account too long for its SBE field ([FixpFieldLimits]).
/// - **Open orders** (design §5.3, the user's decision of 2026-11-18), with FIXP enabled: an order
///   of a FIXP session, recovered from the order-context log, whose ClOrdID, OrigClOrdID or Account is
///   too long for its SBE field. A session's protocol changed to FIXP while it has orders entered over
///   FIX with longer values could not be sent their reports; the orders that fit carry on over FIXP.
public final class FixpSettingsValidator {

    private final FixpProperties fixp;
    private final SessionsProperties sessions;
    private final boolean jdbc;
    private final @Nullable FirmsProperties firms;
    private final Map<String, String> dialects;
    private final Collection<SessionInfo> registered;
    private final Collection<Instrument> instruments;
    private final Collection<String> accounts;
    private final Collection<MutableOrderContext> orders;

    /// Creates the checks.
    ///
    /// @param fixpArg the binary order-entry settings
    /// @param sessionsArg the configured sessions (`market.sessions.list[]`)
    /// @param jdbcArg whether the sessions come from `market_sessions` (`market.config.source=JDBC`),
    ///     which leaves `market.sessions.list[]` unread
    /// @param firmsArg the configured firms and their sessions, when bound
    /// @param dialectsArg the FIX dialects by CompID (`market.oe-fix.dialects`)
    /// @param registeredArg every session the registry holds, from every source (`market_sessions`
    ///     among them)
    /// @param instrumentsArg the configured instruments
    /// @param accountsArg the configured accounts' names
    /// @param ordersArg the orders the session layer holds, recovered at start-up
    public FixpSettingsValidator(final FixpProperties fixpArg, final SessionsProperties sessionsArg,
            final boolean jdbcArg, final @Nullable FirmsProperties firmsArg, final Map<String, String> dialectsArg,
            final Collection<SessionInfo> registeredArg, final Collection<Instrument> instrumentsArg,
            final Collection<String> accountsArg, final Collection<MutableOrderContext> ordersArg) {
        this.fixp = fixpArg;
        this.sessions = sessionsArg;
        this.jdbc = jdbcArg;
        this.firms = firmsArg;
        this.dialects = dialectsArg;
        this.registered = registeredArg;
        this.instruments = instrumentsArg;
        this.accounts = accountsArg;
        this.orders = ordersArg;
    }

    /// Creates the checks from what the process has: a relay process has no session layer, so no
    /// registry, instruments, accounts or orders.
    ///
    /// @param fixp the binary order-entry settings
    /// @param sessions the configured sessions
    /// @param jdbc whether the sessions come from `market_sessions`
    /// @param firms the configured firms, when bound
    /// @param oeFix the FIX dialects, when bound
    /// @param registry the sessions of every source, where the session layer runs
    /// @param instrumentService the instruments, where there are any
    /// @param membership the accounts, where there are any
    /// @param orders the orders the session layer recovered, where it runs
    /// @return the checks
    public static FixpSettingsValidator of(final FixpProperties fixp, final SessionsProperties sessions,
            final boolean jdbc, final @Nullable FirmsProperties firms, final @Nullable OeFixProperties oeFix,
            final @Nullable SessionRegistry registry, final @Nullable InstrumentService instrumentService,
            final @Nullable MembershipService membership, final @Nullable OrderContextStore orders) {
        List<String> accounts = new ArrayList<>();
        if (membership != null) {
            for (final Account account : membership.allAccounts()) {
                accounts.add(account.name());
            }
        }
        List<MutableOrderContext> recovered = new ArrayList<>();
        if (orders != null) {
            orders.forEach(recovered::add);
        }
        return new FixpSettingsValidator(fixp, sessions, jdbc, firms, oeFix != null ? oeFix.dialects() : Map.of(),
                registry != null ? registry.sessions() : List.of(),
                instrumentService != null ? instrumentService.allInstruments() : List.of(), accounts, recovered);
    }

    /// Adds each refusal to `errors`.
    ///
    /// @param errors the start-up refusals so far
    public void validate(final List<String> errors) {
        Map<String, String> configured = configuredFixpSessions(errors);
        Map<String, String> all = new LinkedHashMap<>(configured);
        for (final SessionInfo info : registered) {
            if (info.protocol() == SessionProtocol.FIXP && !configured.containsKey(info.targetCompId())) {
                String where = "session " + info.targetCompId() + " (market_sessions)";
                all.put(info.targetCompId(), where);
                checkStored(errors, info, where);
            }
        }
        for (final Map.Entry<String, String> session : all.entrySet()) {
            if (dialects.containsKey(session.getKey())) {
                errors.add(session.getValue() + " is FIXP and has a FIX dialect (market.oe-fix.dialects."
                        + session.getKey() + "); FIXP sessions have no dialect (Feature 042 SET-5)");
            }
        }
        checkShared(errors);
        if (!fixp.enabled()) {
            if (!all.isEmpty()) {
                errors.add(String.join(", ", all.values()) + (all.size() == 1 ? " is" : " are")
                        + " FIXP but market.order-entry.fixp.enabled is false; enable binary order entry or make "
                        + (all.size() == 1 ? "it" : "them") + " FIX (Feature 042 SET-1)");
            }
            return;
        }
        for (final String problem : FixpFieldLimits.problems(instruments, accounts)) {
            errors.add(problem + " (binary order entry is enabled; Feature 042 design §5.3)");
        }
        checkOpenOrders(errors, all);
    }

    /// The FIXP sessions of `market.firms[].sessions[]` and `market.sessions.list[]`, each checked,
    /// by CompID.
    private Map<String, String> configuredFixpSessions(final List<String> errors) {
        Map<String, String> found = new LinkedHashMap<>();
        Map<String, List<String>> declared = new LinkedHashMap<>();
        if (firms != null && firms.firms() != null) {
            List<FirmsProperties.Firm> list = firms.firms();
            for (int f = 0; f < list.size(); f++) {
                FirmsProperties.Firm firm = list.get(f);
                if (firm != null && firm.sessions() != null) {
                    collect(errors, found, declared, firm.sessions(), "market.firms[" + f + "].sessions");
                }
            }
        }
        if (!jdbc && sessions.list() != null) {
            collect(errors, found, declared, sessions.list(), "market.sessions.list");
        }
        for (final List<String> same : declared.values()) {
            if (same.size() > 1 && same.stream().anyMatch(where -> where.endsWith(" FIXP"))) {
                errors.add("one session is declared " + same.size() + " times, " + String.join(" and ", same)
                        + "; a FIXP session is declared once (Feature 042 SET-1)");
            }
        }
        return found;
    }

    /// The acceptor CompID a declaration without one takes.
    private String acceptorCompId() {
        return sessions.acceptorCompId() != null ? sessions.acceptorCompId() : "MARKET";
    }

    private void collect(final List<String> errors, final Map<String, String> found,
            final Map<String, List<String>> declared, final List<SessionConfig> list, final String key) {
        for (int i = 0; i < list.size(); i++) {
            SessionConfig session = list.get(i);
            if (session == null || session.targetCompId() == null) {
                continue;
            }
            String sender = session.senderCompId() != null ? session.senderCompId() : acceptorCompId();
            declared.computeIfAbsent(sender + "/" + session.targetCompId(), k -> new ArrayList<>())
                    .add(key + "[" + i + "] as " + session.protocolOrDefault());
            if (session.protocolOrDefault() != SessionProtocol.FIXP) {
                continue;
            }
            String where = "session " + session.targetCompId() + " (" + key + "[" + i + "])";
            found.put(session.targetCompId(), where);
            checkConfigured(errors, session, where);
        }
    }

    private static void checkConfigured(final List<String> errors, final SessionConfig session, final String where) {
        if (session.sessionType() != null && !"ORDER_ENTRY".equalsIgnoreCase(session.sessionType())) {
            errors.add(where + " is FIXP with session-type " + session.sessionType()
                    + "; a FIXP session is an order-entry session (Feature 042 SET-4)");
        }
        if (session.rfqRole() != null) {
            errors.add(where + " is FIXP with rfq-role " + session.rfqRole()
                    + "; the binary schema carries no RFQ (Feature 042 SET-4)");
        }
        if (session.rfqCancelOnDisconnect() != null) {
            errors.add(where + " is FIXP with rfq-cancel-on-disconnect; the binary schema carries no RFQ "
                    + "(Feature 042 SET-4)");
        }
        if (session.heartbeatInterval() != 0) {
            errors.add(where + " is FIXP with heartbeat-interval " + session.heartbeatInterval()
                    + "; FIXP has keepalive bounds instead (market.order-entry.fixp.keepalive.*, Feature 042 SET-5)");
        }
    }

    private static void checkStored(final List<String> errors, final SessionInfo info, final String where) {
        if (info.sessionType() != SessionType.ORDER_ENTRY) {
            errors.add(where + " is FIXP with session_type " + info.sessionType()
                    + "; a FIXP session is an order-entry session (Feature 042 SET-4)");
        }
        if (info.rfqRole() != RfqRole.BOTH || !info.rfqCancelOnDisconnect()) {
            errors.add(where + " is FIXP with rfq_role " + info.rfqRole() + " and rfq_cancel_on_disconnect "
                    + info.rfqCancelOnDisconnect() + "; the binary schema carries no RFQ, so they keep their "
                    + "defaults, BOTH and true (Feature 042 SET-4)");
        }
    }

    /// SET-1: a FIXP session's client CompID names one session. The registry keeps a session by its
    /// acceptor and client CompIDs, but the FIX ports' refusal and the reports' routing by participant
    /// look a session up by its client CompID alone, so one that a FIXP session shares with another
    /// session (under another acceptor CompID) is refused.
    private void checkShared(final List<String> errors) {
        Map<String, List<SessionInfo>> byCompId = new LinkedHashMap<>();
        for (final SessionInfo info : registered) {
            byCompId.computeIfAbsent(info.targetCompId(), compId -> new ArrayList<>()).add(info);
        }
        for (final Map.Entry<String, List<SessionInfo>> entry : byCompId.entrySet()) {
            List<SessionInfo> infos = entry.getValue();
            if (infos.size() > 1 && infos.stream().anyMatch(i -> i.protocol() == SessionProtocol.FIXP)) {
                List<String> named = new ArrayList<>();
                for (final SessionInfo info : infos) {
                    named.add(info.senderCompId() + "/" + info.targetCompId() + " (" + info.protocol() + ")");
                }
                errors.add("client CompID " + entry.getKey() + " is configured for " + String.join(" and ", named)
                        + "; a FIXP session's CompID names no other session (Feature 042 SET-1)");
            }
        }
    }

    private void checkOpenOrders(final List<String> errors, final Map<String, String> all) {
        Set<String> reported = new HashSet<>();
        for (final MutableOrderContext order : orders) {
            String compId = order.senderCompID();
            if (compId == null || order.closedStatus() != 0 || !all.containsKey(compId)) {
                continue;
            }
            List<String> over = new ArrayList<>();
            over(over, "ClOrdID", order.clOrdId(), FixpFieldLimits.CL_ORD_ID);
            over(over, "OrigClOrdID", order.prevClOrdId(), FixpFieldLimits.ORIG_CL_ORD_ID);
            over(over, "Account", order.account(), FixpFieldLimits.ACCOUNT);
            MutableOrderContext.PendingRequest pending = order.pendingRequest();
            if (pending != null) {
                over(over, "the pending request's ClOrdID", pending.requestClOrdId(), FixpFieldLimits.CL_ORD_ID);
            }
            if (!over.isEmpty() && reported.add(compId + "/" + order.orderId())) {
                errors.add(all.get(compId) + " is FIXP and has open order " + order.orderId() + " (ClOrdID "
                        + order.clOrdId() + ") whose " + String.join(", ", over) + " cannot be sent over FIXP; "
                        + "change the session's protocol only when its orders fit (Feature 042 design §5.3)");
            }
        }
    }

    private static void over(final List<String> over, final String field, final @Nullable String value,
            final int limit) {
        if (value != null && value.length() > limit) {
            over.add(field + " (" + value.length() + " characters, over " + limit + ")");
        }
    }
}
