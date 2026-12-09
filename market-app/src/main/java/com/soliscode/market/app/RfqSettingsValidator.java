/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.RfqClusterSettings;
import com.soliscode.market.app.config.RfqConfiguration;
import com.soliscode.market.app.config.RfqListConfig;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.transport.codec.sbe.RfqBestExecutionCodec;

/// T-0304 (Feature 011, RQ-4): the RFQ settings checked at start-up, run by [MarketConfigValidator]
/// so that every refusal is reported together.
///
/// - **Keys that are retired, or not built yet**, are refused whether or not RFQ is enabled, each
///   naming the key and what to do instead.
/// - **A negative minimum quote size** (T-0358), at the venue, a group or an instrument, is refused
///   likewise, naming its key.
/// - **Feature 011's FATAL rules** refuse start-up when RFQ is enabled: AUTO_BEST with an
///   INDICATIVE default quote type, with a REQUESTER_CLOSE window (the venue's, or an
///   instrument's), or with negotiation; WEIGHTED selection without its weights.
/// - **Feature 011's WARN rules** are logged, per RFQ instrument, and do not stop the venue.
///
/// An RFQ instrument is one whose `trading-mode` is `RFQ` or `BOTH`. Its eligible dealers are its
/// own list, else its group's, else every configured session whose RFQ role lets it quote
/// (`market.sessions.list` and `market.firms[*].sessions`). T-0352: with `no-dealer-list=REJECT`,
/// an RFQ instrument naming no list is warned of instead, since every request on it is refused.
public final class RfqSettingsValidator {

    /// ADR 048: what a restart does with an RFQ that was open.
    static final String RESTART_OPEN_RFQS = "market.rfq.restart.open-rfqs";
    /// T-0361: the shortest window an ExpireTime may give (Rule W-1).
    static final String MIN_TIMER_KEY = "market.rfq.quote-window.min-timer-seconds";

    /// ADR 065 (T-0310, section 6): how long the engine waits for the gateway's answer to a risk check.
    static final String RISK_ANSWER_TIMEOUT = "market.rfq.risk.answer-timeout";

    /// T-0309: the quotes an RFQ's best-execution record lists.
    static final String BEST_EXECUTION_MAX_QUOTES = "market.rfq.best-execution.max-quotes";
    /// T-0309: the record's caps (`RfqBestExecutionCodec.MAX_QUOTES`, `MAX_DEALERS`).
    static final int MAX_RECORD_QUOTES = RfqBestExecutionCodec.MAX_QUOTES;
    /// T-0309: see [#MAX_RECORD_QUOTES].
    static final int MAX_RECORD_DEALERS = RfqBestExecutionCodec.MAX_DEALERS;

    private static final Logger LOG = LoggerFactory.getLogger(RfqSettingsValidator.class);

    /// The keys that are retired or not built, with the reason given when one is set.
    private static final Map<String, String> REFUSED_KEYS = Map.ofEntries(
            Map.entry("market.rfq.fix-port", "was retired by ADR 047: RFQ runs on the order-entry sessions "
                    + "(market.artio.session.order-entry-port)"),
            Map.entry("market.artio.session.rfq-port", "was retired by ADR 047: RFQ runs on the order-entry "
                    + "sessions (market.artio.session.order-entry-port)"),
            Map.entry("market.rfq.quote-window.min-dealer-count", "is not a setting: the MIN_DEALER "
                    + "threshold is market.rfq.quote-window.min-dealers"),
            Map.entry("market.rfq.id-retention", "was retired by T-0304: a session's RFQ ids stay reserved "
                    + "while the venue remembers their RFQ (its most recent RFQs, ADR 044)"),
            Map.entry("market.rfq.recovery-timeout-seconds", "is not built: RFQ state is not recovered after "
                    + "a restart until RQ-10 (T-0310); remove it"),
            Map.entry("market.rfq.done-away-notification", "was replaced by market.rfq.dealer-feedback (T-0314): "
                    + "true is TRADED_AWAY (the default), false is NONE"),
            Map.entry("market.rfq.lease.etcd.lease-key", "is not built: the RFQ engine holds no etcd lease "
                    + "until RQ-10 (T-0310); remove it"),
            Map.entry("market.rfq.window-timeout-max-seconds", "is not a setting: the cap on an RFQ's window "
                    + "is market.rfq.quote-window.max-timer-seconds"),
            Map.entry("market.rfq.cluster.journal-path", "was replaced by market.rfq.cluster.gateway-dir (T-0617, ADR "
                    + "067): a gateway keeps no copy of RFQ's output; set market.rfq.cluster.gateway-dir instead"));

    private final RfqProperties rfq;
    private final InstrumentsProperties instruments;
    private final InstrumentGroupsProperties groups;
    private final SessionsProperties sessions;
    private final @Nullable FirmsProperties firms;
    private final @Nullable Environment environment;

    /// Creates the checks.
    ///
    /// @param rfqArg the RFQ settings
    /// @param instrumentsArg the instruments
    /// @param groupsArg the instrument groups
    /// @param sessionsArg the configured sessions
    /// @param firmsArg the configured firms and their sessions, when bound
    /// @param environmentArg the environment, for keys that are not bound; null skips those checks
    public RfqSettingsValidator(final RfqProperties rfqArg, final InstrumentsProperties instrumentsArg,
                                final InstrumentGroupsProperties groupsArg, final SessionsProperties sessionsArg,
                                final @Nullable FirmsProperties firmsArg, final @Nullable Environment environmentArg) {
        this.rfq = rfqArg;
        this.instruments = instrumentsArg;
        this.groups = groupsArg;
        this.sessions = sessionsArg;
        this.firms = firmsArg;
        this.environment = environmentArg;
    }

    /// Adds each refusal to `errors` and logs each warning.
    ///
    /// @param errors the start-up refusals so far
    public void validate(final List<String> errors) {
        for (final String warning : validate(errors, new ArrayList<>())) {
            LOG.warn("{}", warning);
        }
    }

    /// Adds each refusal to `errors` and each warning to `warnings`, logging none.
    ///
    /// @param errors the start-up refusals so far
    /// @param warnings the warnings so far
    /// @return `warnings`
    List<String> validate(final List<String> errors, final List<String> warnings) {
        check(errors, warnings);
        return warnings;
    }

    private void check(final List<String> errors, final List<String> warnings) {
        refuseRetiredKeys(errors);
        if (environment != null) {
            // T-0355: the order-entry engine's FIX message buffers, whether or not RFQ is enabled.
            RfqListConfig.validateBuffers(environment, errors);
        }
        // T-0357 (RQ-18): the reply window is built; 0 takes the selection timeout's.
        if (rfq.negotiationTimeoutSeconds() < 0) {
            errors.add("market.rfq.negotiation-timeout-seconds=" + rfq.negotiationTimeoutSeconds()
                    + " must be 0 or more");
        }
        checkMinQuoteSizes(errors);
        if (!rfq.enabled()) {
            return;
        }
        boolean autoBest = rfq.executionMode() == RfqProperties.ExecutionMode.AUTO_BEST;
        refuseContradictions(errors, autoBest);
        checkRequestDefault(errors, warnings);
        checkRestartOpenRfqs(errors);
        checkDealerBounds(errors);
        checkBestExecution(errors);
        checkRelationships(errors);
        if (environment != null) {
            // T-0355 (Rule RF-LS): the list settings, and the largest message a list makes the venue write.
            long maxTimer = intProperty("market.rfq.quote-window.max-timer-seconds", 0);
            long effectiveMax = maxTimer > 0 ? maxTimer : RfqConfiguration.DEFAULT_MAX_TIMER_SECONDS;
            checkWindowMinimum(effectiveMax, errors);
            RfqListConfig.validateLists(environment, effectiveMax, errors, warnings);
            checkRiskAnswerTimeout(environment, errors);
        }
        warnPerInstrument(autoBest, warnings);
        warnUnboundedCounters(warnings);
    }

    /// T-0361 (Feature 011 Rule W-1): the shortest window an ExpireTime may give,
    /// `quote-window.min-timer-seconds`, is 0 (none) or more and no more than the maximum in effect; a list's
    /// own window (`list.quote-window-seconds`), an ExpireTime the venue supplies, is at least it, so that
    /// setting does what it says.
    ///
    /// @param maxTimerSeconds the maximum in effect, `max-timer-seconds` or its default
    /// @param errors the start-up errors, added to
    private void checkWindowMinimum(final long maxTimerSeconds, final List<String> errors) {
        int min = intProperty(MIN_TIMER_KEY, 0);
        if (min < 0) {
            errors.add(MIN_TIMER_KEY + "=" + min + " must be 0 or more");
            return;
        }
        if (min > maxTimerSeconds) {
            errors.add(MIN_TIMER_KEY + "=" + min + " must be no more than market.rfq.quote-window.max-timer-seconds ("
                    + maxTimerSeconds + ")");
        }
        int listWindow = intProperty(RfqListConfig.QUOTE_WINDOW_KEY, 0);
        if (min > 0 && listWindow > 0 && listWindow < min) {
            errors.add(RfqListConfig.QUOTE_WINDOW_KEY + "=" + listWindow + " must be at least " + MIN_TIMER_KEY
                    + " (" + min + ")");
        }
    }

    /// ADR 065 (T-0310, section 6): the risk answer timeout is a duration of more than 0; a value that is not
    /// a duration is refused.
    ///
    /// @param env the environment
    /// @param errors the start-up errors, added to
    static void checkRiskAnswerTimeout(final Environment env, final List<String> errors) {
        String value = env.getProperty(RISK_ANSWER_TIMEOUT);
        if (value == null) {
            return;
        }
        try {
            Duration timeout = DurationStyle.detectAndParse(value.trim());
            if (timeout.isNegative() || timeout.isZero()) {
                errors.add(RISK_ANSWER_TIMEOUT + "=" + value + " must be more than 0");
            }
        } catch (final IllegalArgumentException e) {
            errors.add(RISK_ANSWER_TIMEOUT + "=" + value + " is not a duration");
        }
    }

    /// T-0357 (Feature 011 design "Counters", Settings): with negotiation on, a counter's reply window is
    /// `negotiation-timeout-seconds`, else the selection timeout; with both 0 a counter the dealer never
    /// answers holds the RFQ until the requester acts. A list's own selection timeout bounds its lines.
    private void warnUnboundedCounters(final List<String> warnings) {
        if (!rfq.allowNegotiation() || rfq.negotiationTimeoutSeconds() != 0 || rfq.selectionTimeoutSeconds() != 0) {
            return;
        }
        int listTimeout = environment != null ? intProperty("market.rfq.list.selection-timeout-seconds", -1) : -1;
        warnings.add("market.rfq.allow-negotiation=true with negotiation-timeout-seconds=0 and "
                + "selection-timeout-seconds=0: a counter the dealer never answers holds the RFQ until the requester "
                + "acts" + (listTimeout > 0 ? " (lines of a list are bounded by market.rfq.list.selection-timeout-"
                + "seconds=" + listTimeout + ")" : ""));
    }

    /// T-0358: the minimum quote size of the venue, each group and each instrument is 0 (none) or more,
    /// whether or not RFQ is enabled. No warning goes with it: the minimum means something under every
    /// quantity policy.
    private void checkMinQuoteSizes(final List<String> errors) {
        checkMinQuoteSize("market.rfq.min-quote-size", rfq.minQuoteSize(), errors);
        if (groups.groups() != null) {
            for (final InstrumentGroupsProperties.GroupConfig g : groups.groups()) {
                if (g != null) {
                    checkMinQuoteSize("market.instrument-groups.groups[" + g.groupId() + "].rfq-min-quote-size",
                            g.rfqMinQuoteSize(), errors);
                }
            }
        }
        for (final InstrumentsProperties.InstrumentConfig inst : instrumentList()) {
            InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig own = inst.rfq();
            checkMinQuoteSize("market.instruments[" + inst.symbol() + "].rfq.min-quote-size",
                    own != null ? own.minQuoteSize() : null, errors);
        }
    }

    private static void checkMinQuoteSize(final String key, final @Nullable Long value, final List<String> errors) {
        if (value != null && value < 0) {
            errors.add(key + "=" + value + " must be 0 or more");
        }
    }

    /// T-0311 (RQ-11): the dealers-per-request bounds of the venue, each group and each instrument,
    /// and of every instrument as they resolve (instrument, then group, then venue), whatever its
    /// trading mode, so that a later change of mode can't expose a bad pair.
    private void checkDealerBounds(final List<String> errors) {
        int capacity = rfq.maxDealers();
        int venueMin = intProperty("market.rfq.dealers-per-request.min", 1);
        int venueMax = intProperty("market.rfq.dealers-per-request.max", capacity);
        checkBound("market.rfq.dealers-per-request.min", venueMin, capacity, false, errors);
        checkBound("market.rfq.dealers-per-request.max", venueMax, capacity, true, errors);
        // T-0313: the anonymous minimum is bounded as the maximum is, from 1 to max-dealers.
        checkBound("market.rfq.anonymization.min-dealers", venueAnonymization().minDealers(), capacity, true,
                errors);
        if (groups.groups() != null) {
            for (final InstrumentGroupsProperties.GroupConfig g : groups.groups()) {
                if (g != null) {
                    checkGroupDealerBounds(g, capacity, errors);
                }
            }
        }
        for (final InstrumentsProperties.InstrumentConfig inst : instrumentList()) {
            checkInstrumentDealerBounds(inst, capacity, errors);
        }
    }

    /// T-0311, T-0313: a group's dealers-per-request and anonymous-minimum bounds.
    private static void checkGroupDealerBounds(final InstrumentGroupsProperties.GroupConfig g, final int capacity,
                                               final List<String> errors) {
        String at = "market.instrument-groups.groups[" + g.groupId() + "].rfq-dealers-per-request-";
        checkBound(at + "min", g.rfqDealersPerRequestMin(), capacity, false, errors);
        checkBound(at + "max", g.rfqDealersPerRequestMax(), capacity, true, errors);
        checkBound("market.instrument-groups.groups[" + g.groupId() + "].rfq-anonymization-min-dealers",
                g.rfqAnonymizationMinDealers(), capacity, true, errors);
    }

    /// T-0311, T-0313: an instrument's own bounds, and its resolved pair (instrument, then group, then
    /// venue) against each other and against a FIRST_RESPONSE window.
    private void checkInstrumentDealerBounds(final InstrumentsProperties.InstrumentConfig inst, final int capacity,
                                             final List<String> errors) {
        InstrumentsProperties.InstrumentConfig.RfqInstrumentConfig own = inst.rfq();
        String at = "market.instruments[" + inst.symbol() + "].rfq.dealers-per-request-";
        checkBound(at + "min", own != null ? own.dealersPerRequestMin() : null, capacity, false, errors);
        checkBound(at + "max", own != null ? own.dealersPerRequestMax() : null, capacity, true, errors);
        int min = perRequestMin(inst);
        int max = perRequestMax(inst);
        String id = inst.symbol() + " (id " + inst.id() + ")";
        if (min > max) {
            errors.add("instrument " + id + ": dealers-per-request min " + min + " is above its max " + max);
        }
        boolean firstResponse = windowType(inst) == RfqWindowType.FIRST_RESPONSE;
        if (min > 1 && firstResponse) {
            errors.add("instrument " + id + ": dealers-per-request min " + min + " with a FIRST_RESPONSE "
                    + "window: Rule W-4 allows one dealer, so no request on it could be taken");
        }
        // T-0313: the anonymous minimum, and an anonymous instrument's under Rule W-4.
        checkBound("market.instruments[" + inst.symbol() + "].rfq.anonymization-min-dealers",
                own != null ? own.anonymizationMinDealers() : null, capacity, true, errors);
        int anonymousMin = anonymousMin(inst);
        if (disclosure(inst) == RfqDisclosure.ANONYMOUS && anonymousMin > 1 && firstResponse) {
            errors.add("instrument " + id + ": anonymization min-dealers " + anonymousMin + " for an "
                    + "ANONYMOUS model with a FIRST_RESPONSE window: Rule W-4 allows one dealer, so no "
                    + "request on it could be taken");
        }
    }

    /// T-0311: the instrument's dealers-per-request minimum as it resolves (instrument, then group, then
    /// venue).
    private int perRequestMin(final InstrumentsProperties.InstrumentConfig inst) {
        Integer own = inst.rfq() != null ? inst.rfq().dealersPerRequestMin() : null;
        if (own != null) {
            return own;
        }
        InstrumentGroupsProperties.@Nullable GroupConfig group = group(inst.groupId());
        Integer ofGroup = group != null ? group.rfqDealersPerRequestMin() : null;
        return ofGroup != null ? ofGroup : intProperty("market.rfq.dealers-per-request.min", 1);
    }

    /// T-0313: the venue's `market.rfq.anonymization` block, or its defaults when it is left out.
    private RfqProperties.Anonymization venueAnonymization() {
        RfqProperties.Anonymization a = rfq.anonymization();
        return a != null ? a : RfqProperties.Anonymization.defaults();
    }

    /// T-0313: the instrument's disclosure model as it resolves (instrument, then group, then venue).
    private RfqDisclosure disclosure(final InstrumentsProperties.InstrumentConfig inst) {
        RfqDisclosure own = inst.rfq() != null ? inst.rfq().anonymizationStrategy() : null;
        if (own != null) {
            return own;
        }
        InstrumentGroupsProperties.@Nullable GroupConfig group = group(inst.groupId());
        RfqDisclosure ofGroup = group != null ? group.rfqAnonymizationStrategy() : null;
        return ofGroup != null ? ofGroup : venueAnonymization().strategy();
    }

    /// T-0314: the instrument's dealer-feedback level as it resolves (instrument, then group, then venue).
    private RfqDealerFeedback dealerFeedback(final InstrumentsProperties.InstrumentConfig inst) {
        RfqDealerFeedback own = inst.rfq() != null ? inst.rfq().dealerFeedback() : null;
        if (own != null) {
            return own;
        }
        InstrumentGroupsProperties.@Nullable GroupConfig group = group(inst.groupId());
        RfqDealerFeedback ofGroup = group != null ? group.rfqDealerFeedback() : null;
        if (ofGroup != null) {
            return ofGroup;
        }
        RfqDealerFeedback venue = rfq.dealerFeedback();
        return venue != null ? venue : RfqDealerFeedback.TRADED_AWAY;
    }

    /// T-0312: whether the instrument's RFQ invitations carry the size, as it resolves (instrument, then
    /// group, then venue).
    private boolean showsSize(final InstrumentsProperties.InstrumentConfig inst) {
        Boolean own = inst.rfq() != null ? inst.rfq().showSizeToDealers() : null;
        if (own != null) {
            return own;
        }
        InstrumentGroupsProperties.@Nullable GroupConfig group = group(inst.groupId());
        Boolean ofGroup = group != null ? group.rfqShowSizeToDealers() : null;
        if (ofGroup != null) {
            return ofGroup;
        }
        return !Boolean.FALSE.equals(rfq.showSizeToDealers());
    }

    /// T-0313: the instrument's anonymous minimum as it resolves (instrument, then group, then venue).
    private int anonymousMin(final InstrumentsProperties.InstrumentConfig inst) {
        Integer own = inst.rfq() != null ? inst.rfq().anonymizationMinDealers() : null;
        if (own != null) {
            return own;
        }
        InstrumentGroupsProperties.@Nullable GroupConfig group = group(inst.groupId());
        Integer ofGroup = group != null ? group.rfqAnonymizationMinDealers() : null;
        return ofGroup != null ? ofGroup : venueAnonymization().minDealers();
    }

    /// T-0313: the instrument's dealers-per-request maximum as it resolves (instrument, then group, then
    /// venue).
    private int perRequestMax(final InstrumentsProperties.InstrumentConfig inst) {
        Integer own = inst.rfq() != null ? inst.rfq().dealersPerRequestMax() : null;
        if (own != null) {
            return own;
        }
        InstrumentGroupsProperties.@Nullable GroupConfig group = group(inst.groupId());
        Integer ofGroup = group != null ? group.rfqDealersPerRequestMax() : null;
        return ofGroup != null ? ofGroup : intProperty("market.rfq.dealers-per-request.max", rfq.maxDealers());
    }

    private static void checkBound(final String key, final @Nullable Integer value, final int capacity,
                                   final boolean isMax, final List<String> errors) {
        if (value == null) {
            return;
        }
        if (value < 1) {
            errors.add(key + "=" + value + " must be 1 or more");
        } else if (isMax && value > capacity) {
            errors.add(key + "=" + value + " is above market.rfq.max-dealers (" + capacity + ")");
        }
    }

    /// T-0309 (RQ-9): the best-execution record lists at most [#MAX_RECORD_DEALERS] dealers and
    /// [#MAX_RECORD_QUOTES] quotes (the journal entry's fixed caps), and never fewer quotes than dealers,
    /// so that every standing quote is listed.
    private void checkBestExecution(final List<String> errors) {
        int capacity = rfq.maxDealers();
        if (capacity > MAX_RECORD_DEALERS) {
            errors.add("market.rfq.max-dealers=" + capacity + " is above " + MAX_RECORD_DEALERS
                    + ", the most dealers an RFQ's best-execution record lists");
        }
        if (environment == null || !environment.containsProperty(BEST_EXECUTION_MAX_QUOTES)) {
            // T-0614: unset, the record lists as many quotes as dealers (RfqProperties.bestExecutionMaxQuotes).
            checkRecordFits(capacity, RfqProperties.bestExecutionMaxQuotes(capacity, 0), errors);
            return;
        }
        int maxQuotes = intProperty(BEST_EXECUTION_MAX_QUOTES, capacity);
        if (maxQuotes < capacity) {
            errors.add(BEST_EXECUTION_MAX_QUOTES + "=" + maxQuotes + " is below market.rfq.max-dealers (" + capacity
                    + "): every quote standing at once must be listed");
        }
        if (maxQuotes > MAX_RECORD_QUOTES) {
            errors.add(BEST_EXECUTION_MAX_QUOTES + "=" + maxQuotes + " is above " + MAX_RECORD_QUOTES
                    + ", the most quotes an RFQ's best-execution record lists");
        }
        checkRecordFits(capacity, maxQuotes, errors);
    }

    /// T-0614 (ADR 066, section 3): on RFQ's cluster, a best-execution record of `max-dealers` dealers and
    /// `max-quotes` quotes is one output record, of at most [RfqProtocol#MAX_EVENT_BODY] bytes.
    private void checkRecordFits(final int dealers, final int quotes, final List<String> errors) {
        if (environment == null || !RfqClusterSettings.modeOf(environment).clustered()) {
            return;
        }
        int length = RfqProtocol.bestExecutionBodyLength(dealers, quotes);
        if (length > RfqProtocol.MAX_EVENT_BODY) {
            errors.add("market.rfq.max-dealers=" + dealers + " with " + BEST_EXECUTION_MAX_QUOTES + "=" + quotes
                    + " makes a best-execution record of " + length + " bytes, past the " + RfqProtocol.MAX_EVENT_BODY
                    + " an RFQ cluster's output record holds (ADR 066): lower either");
        }
    }

    /// T-0311 (RQ-11): each firm's `rfq-dealer-firms` names firms that exist, and not itself.
    private void checkRelationships(final List<String> errors) {
        Map<Integer, String> ids = firmIds();
        for (final Map.Entry<Integer, String> firm : ids.entrySet()) {
            FirmsProperties.Firm config = firmByName(firm.getValue());
            if (config == null || config.rfqDealerFirms() == null) {
                continue;
            }
            for (final Integer dealer : config.rfqDealerFirms()) {
                String key = "market.firms[" + firm.getValue() + "].rfq-dealer-firms";
                if (dealer == null || !ids.containsKey(dealer)) {
                    errors.add(key + " names firm " + dealer + ", which no firm has");
                } else if (dealer.intValue() == firm.getKey().intValue()) {
                    errors.add(key + " names the firm itself (" + dealer + ")");
                }
            }
        }
    }

    /// The firms' ids, as the membership bootstrap gives them (an explicit id, else the next in order).
    private Map<Integer, String> firmIds() {
        Map<Integer, String> ids = new LinkedHashMap<>();
        int nextAutoId = 1;
        for (final FirmsProperties.Firm firm : firmList()) {
            if (firm == null || firm.name() == null) {
                continue;
            }
            int id = firm.id() != null ? firm.id() : nextAutoId;
            nextAutoId = Math.max(nextAutoId, id + 1);
            ids.put(id, firm.name());
        }
        return ids;
    }

    /// The configured firms, none when they are not bound.
    private List<FirmsProperties.Firm> firmList() {
        FirmsProperties f = firms;
        return f != null && f.firms() != null ? f.firms() : List.of();
    }

    /// A firm's sessions, none when it lists none.
    private static List<SessionsProperties.SessionConfig> sessionsOf(final FirmsProperties.Firm firm) {
        return firm.sessions() != null ? firm.sessions() : List.of();
    }

    /// Whether the session's RFQ role lets it quote, by its client CompID.
    private static boolean quotes(final SessionsProperties.@Nullable SessionConfig s) {
        return s != null && s.targetCompId() != null && s.rfqRoleOrDefault().mayQuote();
    }

    private FirmsProperties.@Nullable Firm firmByName(final String name) {
        for (final FirmsProperties.Firm firm : firmList()) {
            if (firm != null && name.equals(firm.name())) {
                return firm;
            }
        }
        return null;
    }

    /// The firm of each configured session's client CompID; a session of `market.sessions.list` has
    /// none and is left out.
    private Map<String, Integer> firmOfCompId() {
        Map<String, Integer> byCompId = new HashMap<>();
        Map<Integer, String> ids = firmIds();
        for (final Map.Entry<Integer, String> firm : ids.entrySet()) {
            FirmsProperties.Firm config = firmByName(firm.getValue());
            if (config == null) {
                continue;
            }
            for (final SessionsProperties.SessionConfig s : sessionsOf(config)) {
                if (quotes(s)) {
                    byCompId.put(s.targetCompId(), firm.getKey());
                }
            }
        }
        return byCompId;
    }

    private int intProperty(final String key, final int fallback) {
        if (environment == null) {
            return fallback;
        }
        Integer value = environment.getProperty(key, Integer.class);
        return value != null ? value : fallback;
    }

    private InstrumentGroupsProperties.@Nullable GroupConfig group(final @Nullable String groupId) {
        if (groupId == null || groups.groups() == null) {
            return null;
        }
        for (final InstrumentGroupsProperties.GroupConfig g : groups.groups()) {
            if (g != null && groupId.equals(g.groupId())) {
                return g;
            }
        }
        return null;
    }

    private RfqWindowType windowType(final InstrumentsProperties.InstrumentConfig inst) {
        return inst.rfq() != null && inst.rfq().quoteWindowType() != null
                ? inst.rfq().quoteWindowType() : venueWindowType();
    }

    /// ADR 048 (T-0306), ADR 065 (T-0310): what a restart does with an open RFQ. `END` and `REBUILD` are
    /// built; `REBUILD` needs what RFQ's cluster keeps across a restart, so it is refused without persistence
    /// (Topology A, where nothing of RFQ survives a restart).
    private void checkRestartOpenRfqs(final List<String> errors) {
        String value = environment != null
                ? environment.getProperty(RESTART_OPEN_RFQS, "END").trim() : "END";
        if ("REBUILD".equalsIgnoreCase(value)) {
            boolean persistence = environment != null
                    && Boolean.parseBoolean(environment.getProperty("market.persistence.enabled", "false"));
            if (!persistence) {
                errors.add(RESTART_OPEN_RFQS + "=REBUILD needs persistence: without it (Topology A) nothing of RFQ "
                        + "survives a restart; use END");
            }
            int gateways = environment == null ? 1
                    : Integer.parseInt(environment.getProperty("market.session.gateways", "1").trim());
            if (gateways > 1) {
                // T-0614 (ADR 066, section 5): other gateways' participants trade on while one restarts.
                errors.add(RESTART_OPEN_RFQS + "=REBUILD keeps a restarted gateway's dealers' quotes: with "
                        + gateways + " gateways other gateways' requesters could trade against them while it is "
                        + "down (ADR 066); use END");
            }
        } else if (!"END".equalsIgnoreCase(value)) {
            errors.add(RESTART_OPEN_RFQS + "=" + value + " is not a choice: use END (the default) or REBUILD");
        }
    }

    /// T-0342 (Feature 011 Rule QT-1): what a QuoteRequest without QuoteType (537) asks for.
    private void checkRequestDefault(final List<String> errors, final List<String> warnings) {
        String requestDefault = environment != null
                ? environment.getProperty("market.rfq.quote-type.request-default", "TRADEABLE") : "TRADEABLE";
        RfqProperties.QuoteType.QuoteTypeDefault asked = RfqConfiguration.requestDefault(requestDefault);
        RfqProperties.QuoteType quoteType = rfq.quoteType() != null
                ? rfq.quoteType() : RfqProperties.QuoteType.defaults();
        if (asked == null) {
            errors.add("market.rfq.quote-type.request-default=" + requestDefault
                    + " is not a QuoteType: use TRADEABLE (the default) or INDICATIVE");
        } else if (asked == RfqProperties.QuoteType.QuoteTypeDefault.TRADEABLE
                && quoteType.defaultValue() == RfqProperties.QuoteType.QuoteTypeDefault.INDICATIVE) {
            warnings.add("quote-type.default-value=INDICATIVE with quote-type.request-default=TRADEABLE: a "
                    + "dealer's Quote without QuoteType (537) is indicative, and is refused on every request that "
                    + "does not ask for indicative quotes (Feature 011 Rule QT-1)");
        }
    }

    private void refuseRetiredKeys(final List<String> errors) {
        if (environment == null) {
            return;
        }
        REFUSED_KEYS.entrySet().stream()
                .filter(e -> environment.containsProperty(e.getKey()))
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> errors.add(e.getKey() + " " + e.getValue()));
    }

    private void refuseContradictions(final List<String> errors, final boolean autoBest) {
        RfqProperties.QuoteType quoteType = rfq.quoteType() != null
                ? rfq.quoteType() : RfqProperties.QuoteType.defaults();
        if (autoBest && quoteType.defaultValue() == RfqProperties.QuoteType.QuoteTypeDefault.INDICATIVE) {
            errors.add("execution-mode=AUTO_BEST requires at least one tradeable quote; quote-type.default="
                    + "INDICATIVE means all quotes are indicative by default. AUTO_BEST will never execute. "
                    + "Configure quote-type.default=TRADEABLE or use execution-mode=EXPLICIT.");
        }
        if (autoBest && rfq.allowNegotiation()) {
            errors.add("market.rfq.allow-negotiation=true is incompatible with execution-mode=AUTO_BEST: "
                    + "AUTO_BEST executes when quoting closes, so no quote can be countered (Feature 011 "
                    + "Rule NEG-0). Use execution-mode=EXPLICIT or allow-negotiation=false.");
        }
        List<String> requesterClose = autoBest ? requesterCloseWindows() : List.of();
        if (!requesterClose.isEmpty()) {
            errors.add("execution-mode=AUTO_BEST is incompatible with quote-window-type=REQUESTER_CLOSE "
                    + "(W-3). W-3 requires EXPLICIT execution mode. Set on: "
                    + String.join(", ", requesterClose));
        }
        if (rfq.quoteSelection() != null
                && rfq.quoteSelection().strategy() == RfqProperties.QuoteSelection.SelectionStrategy.WEIGHTED) {
            checkWeights(errors);
        }
    }

    /// The WEIGHTED strategy's two weights are set, each from 0 to 1.
    private void checkWeights(final List<String> errors) {
        Double price = weight("market.rfq.quote-selection.weighted.price-weight");
        Double size = weight("market.rfq.quote-selection.weighted.size-weight");
        if (price == null || size == null) {
            errors.add("market.rfq.quote-selection.weighted.price-weight and size-weight are required "
                    + "when strategy=WEIGHTED");
        } else if (!(price >= 0 && price <= 1) || !(size >= 0 && size <= 1)) {
            errors.add("market.rfq.quote-selection.weighted.price-weight and size-weight must each be "
                    + "between 0.0 and 1.0 (got " + price + " and " + size + ")");
        }
    }

    /// The places a REQUESTER_CLOSE window is set: the venue's default, and each instrument's.
    private List<String> requesterCloseWindows() {
        List<String> at = new ArrayList<>();
        if (venueWindowType() == RfqWindowType.REQUESTER_CLOSE) {
            at.add("market.rfq.quote-window.default-type");
        }
        for (final InstrumentsProperties.InstrumentConfig inst : instrumentList()) {
            if (inst.rfq() != null && inst.rfq().quoteWindowType() == RfqWindowType.REQUESTER_CLOSE) {
                at.add("market.instruments[" + inst.symbol() + "].rfq.quote-window-type");
            }
        }
        return at;
    }

    private void warnPerInstrument(final boolean autoBest, final List<String> warnings) {
        int minDealers = window().minDealers();
        int everyDealer = dealerCapableSessions();
        for (final InstrumentsProperties.InstrumentConfig inst : instrumentList()) {
            if (tradesByRfq(inst)) {
                warnInstrument(inst, autoBest, minDealers, everyDealer, warnings);
            }
        }
    }

    private void warnInstrument(final InstrumentsProperties.InstrumentConfig inst, final boolean autoBest,
                                final int minDealers, final int everyDealer, final List<String> warnings) {
        Set<String> listed = listedDealers(inst);
        String id = inst.symbol() + " (id " + inst.id() + ")";
        if (listed.isEmpty() && rfq.noDealerList() == RfqProperties.NoDealerList.REJECT) {
            // T-0352: unless the database's rfq_dealer_allowlist names its dealers.
            warnings.add(fmt("no-dealer-list=REJECT and RFQ instrument {} names no dealer list (nor its "
                    + "group) — every QuoteRequest on it will be refused (658=8) unless its "
                    + "rfq_dealer_allowlist rows or a list set through the admin API name its dealers.", id));
            return;
        }
        int eligible = listed.isEmpty() ? everyDealer : listed.size();
        RfqWindowType type = windowType(inst);
        // T-0313: each instrument's own resolved model, not the venue's.
        RfqDisclosure anonymization = disclosure(inst);
        warnDealerFirms(inst, id, listed, type, anonymization, warnings);
        if (anonymization == RfqDisclosure.ANONYMOUS) {
            warnAnonymousAboveMax(inst, id, warnings);
        }
        boolean multiDealer = eligible > 1 || (type == RfqWindowType.MIN_DEALER && minDealers > 1);
        // T-0314: each instrument's own resolved dealer-feedback level.
        if (dealerFeedback(inst) == RfqDealerFeedback.NONE && multiDealer) {
            warnNoFeedback(id, anonymization, warnings);
        }
        warnQuantity(inst, id, autoBest, warnings);
        if (type == RfqWindowType.MIN_DEALER && eligible > 0) {
            warnMinDealers(id, minDealers, eligible, warnings);
        }
    }

    /// The dealers the instrument lists, else its group's; none when neither lists any.
    private Set<String> listedDealers(final InstrumentsProperties.InstrumentConfig inst) {
        Set<String> own = inst.rfq() != null && inst.rfq().dealers() != null
                ? new HashSet<>(inst.rfq().dealers()) : Set.of();
        return own.isEmpty() ? groupDealers(inst.groupId()) : own;
    }

    /// T-0313: an ANONYMOUS instrument whose anonymous minimum is above its dealers-per-request maximum.
    private void warnAnonymousAboveMax(final InstrumentsProperties.InstrumentConfig inst, final String id,
                                       final List<String> warnings) {
        int anonymousMin = anonymousMin(inst);
        int perRequestMax = perRequestMax(inst);
        if (anonymousMin > perRequestMax) {
            warnings.add(fmt("anonymization.min-dealers {} for ANONYMOUS RFQ instrument {} is above its "
                    + "dealers-per-request max {} — every anonymous request on it that names dealers will be "
                    + "refused (658=8); only an ask-all request can reach the minimum", anonymousMin, id,
                    perRequestMax));
        }
    }

    /// T-0314: a multi-dealer instrument whose losing dealers are not told the RFQ traded elsewhere.
    private static void warnNoFeedback(final String id, final RfqDisclosure anonymization,
                                       final List<String> warnings) {
        warnings.add(fmt("dealer-feedback=NONE for multi-dealer RFQ instrument {} — losing dealers are "
                + "told only that their quote was removed, not that the RFQ traded elsewhere. Dealer risk "
                + "systems that rely on post-trade done-away messages for position reconciliation cannot "
                + "tell a lost RFQ from a withdrawn quote. Consider dealer-feedback=TRADED_AWAY (the "
                + "default) or COVER.", id));
        if (anonymization == RfqDisclosure.FULL_DISCLOSURE) {
            warnings.add(fmt("anonymization.strategy=FULL_DISCLOSURE with dealer-feedback=NONE for "
                    + "instrument {} — dealer identities are disclosed to the requester during selection, "
                    + "but non-selected dealers are not told the RFQ traded elsewhere. Consider "
                    + "dealer-feedback=TRADED_AWAY for symmetric post-trade disclosure.", id));
        } else if (anonymization == RfqDisclosure.POST_TRADE) {
            warnings.add(fmt("anonymization.strategy=POST_TRADE with dealer-feedback=NONE for "
                    + "instrument {} — the winning dealer's identity is revealed to the requester after "
                    + "the trade, but non-selected dealers are not told the RFQ traded elsewhere. Consider "
                    + "dealer-feedback=TRADED_AWAY so that non-winning dealers can reconcile their open "
                    + "quote records.", id));
        }
    }

    /// T-0312 (RQ-12) and AUTO_BEST: the instrument's quantity matching against what dealers are told.
    private void warnQuantity(final InstrumentsProperties.InstrumentConfig inst, final String id,
                              final boolean autoBest, final List<String> warnings) {
        // T-0312 (RQ-12): dealers not told the size can only quote for the whole of it under EXACT.
        if (!showsSize(inst) && rfq.quantityMatching() == RfqProperties.QuantityMatching.EXACT) {
            warnings.add(fmt("show-size-to-dealers=false with quantity-matching=EXACT for instrument {} — "
                    + "dealers quote without the size and must quote for the whole of it; a quote stating any "
                    + "other size is refused. Consider quantity-matching=DEALER_QUANTITY or MINIMUM, where a "
                    + "dealer states the size it will trade.", id));
        }
        if (autoBest && rfq.quantityMatching() == RfqProperties.QuantityMatching.DEALER_QUANTITY) {
            warnings.add(fmt("execution-mode=AUTO_BEST with quantity-matching=DEALER_QUANTITY for instrument {} "
                    + "— auto-execution will occur at the dealer's quoted quantity even if less than the "
                    + "requested quantity, producing partial fills without requester confirmation. Consider "
                    + "quantity-matching=EXACT if full-quantity auto-execution is required.", id));
        }
    }

    /// A MIN_DEALER instrument whose threshold can't be reached, or is 1 with several dealers.
    private static void warnMinDealers(final String id, final int minDealers, final int eligible,
                                       final List<String> warnings) {
        if (minDealers > eligible) {
            warnings.add(fmt("quote-window.min-dealers={} for instrument {} with {} eligible dealers — the "
                    + "MIN_DEALER threshold cannot be reached; the window always closes at its timer",
                    minDealers, id, eligible));
        } else if (minDealers == 1 && eligible > 1) {
            warnings.add(fmt("quote-window.min-dealers=1 for instrument {} with {} eligible dealers — W-2 "
                    + "will close on the first tradeable quote, equivalent to W-4 (FIRST_RESPONSE); consider "
                    + "using quote-window-type=FIRST_RESPONSE explicitly if single-response close is "
                    + "intended.", id, eligible));
        }
    }

    /// T-0311 (RQ-11): an instrument whose minimum no request could reach, and a FIRST_RESPONSE
    /// instrument whose ask-all requests Rule W-4 refuses; T-0313 (RQ-13): an ANONYMOUS instrument whose
    /// anonymous minimum no request could reach. Counted in dealer firms, a session with no firm
    /// counting as one; skipped when no session is configured here (the membership may be in the
    /// database).
    private void warnDealerFirms(final InstrumentsProperties.InstrumentConfig inst, final String id,
                                 final Set<String> listed, final RfqWindowType type, final RfqDisclosure model,
                                 final List<String> warnings) {
        Map<String, Integer> firmOf = firmOfCompId();
        Set<String> quoting = quotingCompIds(firmOf);
        if (quoting.isEmpty()) {
            return;
        }
        Set<String> firmsReached = firmsReached(listed.isEmpty() ? quoting : listed, firmOf);
        int min = perRequestMin(inst);
        if (min > firmsReached.size()) {
            warnings.add(fmt("dealers-per-request min {} for RFQ instrument {} with {} dealer firms it could reach "
                    + "— every QuoteRequest on it will be refused (658=8)", min, id, firmsReached.size()));
        }
        int anonymousMin = anonymousMin(inst);
        if (model == RfqDisclosure.ANONYMOUS && anonymousMin > firmsReached.size()) {
            warnings.add(fmt("anonymization.min-dealers {} for ANONYMOUS RFQ instrument {} with {} dealer firms it "
                    + "could reach — every QuoteRequest on it will be refused (658=8)", anonymousMin, id,
                    firmsReached.size()));
        }
        if (type == RfqWindowType.FIRST_RESPONSE) {
            warnFirstResponse(id, listed.isEmpty(), firmsReached.size(), warnings);
        }
    }

    /// The CompIDs of the sessions that may quote: the firms' and `market.sessions.list`'s.
    private Set<String> quotingCompIds(final Map<String, Integer> firmOf) {
        Set<String> quoting = new HashSet<>(firmOf.keySet());
        for (final SessionsProperties.SessionConfig s : listedSessions()) {
            if (quotes(s)) {
                quoting.add(s.targetCompId());
            }
        }
        return quoting;
    }

    /// T-0311: a FIRST_RESPONSE instrument whose ask-all requests Rule W-4 refuses.
    private static void warnFirstResponse(final String id, final boolean noList, final int firms,
                                          final List<String> warnings) {
        if (noList || firms > 1) {
            warnings.add(fmt("FIRST_RESPONSE RFQ instrument {} {} — Rule W-4 refuses (658=99) a request reaching "
                    + "more than one dealer firm, so only a request naming one firm is taken", id,
                    noList ? "names no dealer list" : "lists " + firms + " dealer firms"));
        }
    }

    /// The dealer firms the CompIDs reach: a firm's sessions count once; a session with no firm counts
    /// as one of its own.
    private static Set<String> firmsReached(final Set<String> reach, final Map<String, Integer> firmOf) {
        Set<String> firmsReached = new HashSet<>();
        for (final String compId : reach) {
            Integer firm = firmOf.get(compId);
            firmsReached.add(firm != null ? "firm " + firm : "session " + compId);
        }
        return firmsReached;
    }

    /// Fills each `{}` in `template` with the next argument, as the logger would.
    private static String fmt(final String template, final Object... args) {
        StringBuilder out = new StringBuilder();
        int from = 0;
        for (final Object arg : args) {
            int at = template.indexOf("{}", from);
            if (at < 0) {
                break;
            }
            out.append(template, from, at).append(arg);
            from = at + 2;
        }
        return out.append(template.substring(from)).toString();
    }

    private static boolean tradesByRfq(final InstrumentsProperties.InstrumentConfig inst) {
        String mode = inst.tradingMode();
        if (mode == null) {
            return false;
        }
        String upper = mode.trim().toUpperCase(Locale.ROOT);
        return upper.equals("RFQ") || upper.equals("BOTH");
    }

    private Set<String> groupDealers(final @Nullable String groupId) {
        if (groupId == null || groups.groups() == null) {
            return Set.of();
        }
        for (final InstrumentGroupsProperties.GroupConfig g : groups.groups()) {
            if (g != null && groupId.equals(g.groupId()) && g.rfqDealers() != null) {
                return g.rfqDealers();
            }
        }
        return Set.of();
    }

    /// The configured sessions whose RFQ role lets them quote; 0 when none is configured here (the
    /// membership may be in the database), which skips the dealer-count warnings.
    private int dealerCapableSessions() {
        int count = mayQuote(listedSessions());
        for (final FirmsProperties.Firm firm : firmList()) {
            if (firm != null) {
                count += mayQuote(sessionsOf(firm));
            }
        }
        return count;
    }

    /// The sessions of `market.sessions.list`, none when it is left out.
    private List<SessionsProperties.SessionConfig> listedSessions() {
        return sessions.list() != null ? sessions.list() : List.of();
    }

    /// How many of the sessions have an RFQ role that lets them quote.
    private static int mayQuote(final List<SessionsProperties.SessionConfig> list) {
        int count = 0;
        for (final SessionsProperties.SessionConfig s : list) {
            if (s != null && s.rfqRoleOrDefault().mayQuote()) {
                count++;
            }
        }
        return count;
    }

    private RfqProperties.QuoteWindow window() {
        return rfq.quoteWindow() != null ? rfq.quoteWindow() : RfqProperties.QuoteWindow.defaults();
    }

    private RfqWindowType venueWindowType() {
        return RfqWindowType.valueOf(window().defaultType().name());
    }

    private List<InstrumentsProperties.InstrumentConfig> instrumentList() {
        return instruments.instruments() != null ? instruments.instruments() : List.of();
    }

    private @Nullable Double weight(final String key) {
        if (environment == null) {
            return null;
        }
        String raw = environment.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(raw.trim());
        } catch (final NumberFormatException e) {
            return Double.NaN;
        }
    }
}
