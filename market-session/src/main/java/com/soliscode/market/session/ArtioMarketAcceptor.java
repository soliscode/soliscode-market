/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.ParticipantIdWriter;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.session.artiogen.decoder.SecurityStatusRequestDecoder;
import com.soliscode.market.session.features.SessionMsgTypeFeatureMap;
import com.soliscode.market.session.fixoe.MutableOeRejectView;
import com.soliscode.market.session.fixoe.OeSessionDialects;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.MessageStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Artio sibling of the QFJ {@code MarketAcceptor}. T-0129 Slice 3 — implements
/// Artio's [SessionAcquireHandler] + [SessionHandler] in one
/// singleton. Per-session state is keyed on `Session.id()` (the long
/// session id Artio assigns) rather than QFJ's `SessionID` type, and
/// human-readable CompID-pair lookup uses the string projection
/// `"FIX.4.4:SENDER->TARGET"` per
/// `docs/tech-design/artio-migration/session-coexistence-shim.md` §5.
///
/// **What this class does** (Artio analogues of `MarketAcceptor`'s
/// QFJ-side responsibilities):
///   - Tracks live sessions by their Artio long id + the string
///     projection, plus a venue-internal monotonic `intSessionId`
///     stamped on every outbound `MatchingCommand`.
///   - On each inbound message: demuxes by FIX MsgType, calls
///     [ArtioFixTranslator] to decode bytes into a [MatchingCommand]
///     or [RfqCommand], dispatches via [SessionDispatcher] or the
///     RFQ transport.
///   - On `onSessionStart`: registers the session, allocates the
///     intSessionId, fires drop-copy registration if needed,
///     enforces the recovery + quiescence + pending-cancel-all gates.
///   - On `onDisconnect`: fires `CancelOnDisconnect` (unless
///     displaced), unbinds session state, removes dealer mapping, and
///     (T-0237) asks for the session back offline ([OfflineSessions]), so
///     the participant's reports are kept for its resend request. A
///     session acquired offline is held there, not registered as a logon.
///   - `markDisplacement(String compositeKey)` — surface for
///     [OrderEntryAuthenticationStrategy] (slice 4 wires the
///     callback) to suppress cancel-on-disconnect when an
///     authenticated logon replaces an existing session.
///
/// **What it deliberately leaves to slice 4**:
///   - Spring wiring in `SessionConfiguration` (the bean flip).
///   - Catalog-gate Feature-034 reject paths — `BusinessMessageReject
///     (35=j) BusinessRejectReason=3` etc. — same shape as
///     [SessionHandler] but routed through the Artio outbound encoder
///     once it's wired.
///   - Latency taps (T-0071 / T-0072) — they were on the QFJ
///     `Application.fromApp` boundary; the Artio equivalents are on
///     [#onMessage] and will be added in slice 4 alongside the
///     production flip so the perf data has a single baseline.
///   - The full `SecurityStatusRequestHandler (35=e)` rewire — slice
///     4 swaps the request handler over.
///
/// Thread safety: Artio's library poll thread invokes
/// [SessionHandler] callbacks; per-session state lives in
/// `ConcurrentHashMap`s so admin queries from other threads remain
/// safe (matches the QFJ-side invariant from
/// session-coexistence-shim.md §9 risk #2).
public final class ArtioMarketAcceptor implements VenueClockAware, SessionAcquireHandler, SessionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioMarketAcceptor.class);
    /// ADR 045: clients the engine disconnected for not reading their reports.
    private static final AtomicLong SLOW_CONSUMER_DISCONNECTS = new AtomicLong();

    // FIX MsgType single-char packed forms (Artio passes `messageType`
    // as a long-encoded little-endian char form on `onMessage`).
    /// T-0375 (Feature 027 Rule RL-6): an RFQ message rejected by the throttle.
    private static final int BUSINESS_REJECT_APPLICATION_NOT_AVAILABLE = 4;
    /// T-0375 (Feature 027 Rule RL-8): the vendor-defined TradSesStatus of the rate-limit warning.
    private static final int TRAD_SES_STATUS_RATE_WARNING = 101;
    /// T-0288: `QuoteStatus (297)` of a refused quote.

    private static final long MSG_TYPE_NEW_ORDER_SINGLE      = 'D';
    private static final long MSG_TYPE_ORDER_CANCEL_REQUEST  = 'F';
    private static final long MSG_TYPE_ORDER_CANCEL_REPLACE  = 'G';
    private static final long MSG_TYPE_ORDER_MASS_CANCEL     = 'q';
    private static final long MSG_TYPE_ORDER_MASS_STATUS     = ('A' | ((long) 'F' << 8));
    private static final long MSG_TYPE_SECURITY_STATUS_REQ   = 'e';
    /// Feature 041: SecurityDefinitionRequest and SecurityListRequest.
    private static final long MSG_TYPE_SECURITY_DEFINITION_REQ = 'c';
    private static final long MSG_TYPE_SECURITY_LIST_REQ     = 'x';
    private static final long MSG_TYPE_QUOTE_REQUEST         = 'R';
    private static final long MSG_TYPE_QUOTE                 = 'S';
    private static final long MSG_TYPE_QUOTE_CANCEL          = 'Z';
    private static final long MSG_TYPE_QUOTE_RESPONSE        = ('A' | ((long) 'J' << 8));
    /// T-0303: a dealer's pass (QuoteRequestReject, reason 10) and QuoteStatusRequest.
    private static final long MSG_TYPE_QUOTE_REQUEST_REJECT  = ('A' | ((long) 'G' << 8));
    private static final long MSG_TYPE_QUOTE_STATUS_REQUEST  = 'a';
    private static final long MSG_TYPE_USER_REQUEST          = ('B' | ((long) 'E' << 8));
    // T-0261: the session-level messages (Artio's, not the venue's).
    private static final long MSG_TYPE_HEARTBEAT             = '0';
    private static final long MSG_TYPE_TEST_REQUEST          = '1';
    private static final long MSG_TYPE_RESEND_REQUEST        = '2';
    private static final long MSG_TYPE_SESSION_REJECT        = '3';
    private static final long MSG_TYPE_SEQUENCE_RESET        = '4';
    private static final long MSG_TYPE_LOGOUT                = '5';
    private static final long MSG_TYPE_LOGON                 = 'A';

    // --- Subsystems (mirror MarketAcceptor) ---

    // Subsystems mirror MarketAcceptor's wiring. Several are unread by the
    // slice-3 sibling because the QFJ-side equivalents do the work in
    // SessionHandler (1098 LoC) which we don't fully port until slice 4.
    // @SuppressWarnings("UnusedVariable") preserves the constructor surface
    // so the slice-4 Spring flip can wire them without changing the ctor.
    private final SessionRegistry sessionRegistry;
    @SuppressWarnings("UnusedVariable")
    private final InstrumentService instrumentService;
    private final OrderContextStore orderContextStore;
    /// T-0150 — rollback + client reject on failed matching dispatch.
    private volatile MatchingDispatchFailureHandler dispatchFailureHandler;
        private final SessionDispatcher sessionDispatcher;
        private final Transport<RfqCommand, RfqEvent> rfqTransport;
        private final @Nullable DropCopyDispatcher dropCopyDispatcher;
        @SuppressWarnings("UnusedVariable")
        private final CancelOnDisconnectHandler cancelOnDisconnectHandler;
    private final ArtioFixTranslator artioFixTranslator;
    private final PendingCancelAllRegistry pendingCancelAllRegistry;
    /// T-0303: sessions disconnected because the membership removed them.
    private final Set<String> removedSessions = ConcurrentHashMap.newKeySet();
    /// T-0303: sessions registered while their participant was away (acquired offline); the
    /// participant's logon on a dealer's invites it to RFQs. T-0342: a new session object at that
    /// logon is not a displacement.
    private final Set<String> registeredAway = ConcurrentHashMap.newKeySet();
    /// T-0304: the dealers that have quoted since their quotes were last withdrawn; only their
    /// logon waits for a withdrawal (Rule DC-3).
    private final Set<Integer> quotingDealers = ConcurrentHashMap.newKeySet();
    @SuppressWarnings("UnusedVariable")
    private final FeatureSetHolder featureSet;
    @SuppressWarnings("UnusedVariable")
    private final Map<String, Transport<MatchingCommand, MatchingEvent>> perSessionTransports;
    @SuppressWarnings("UnusedVariable")
    private final Transport<MatchingCommand, MatchingEvent> defaultTransport;
    @SuppressWarnings("UnusedVariable")
    private final @Nullable SessionRateLimitContextFactory rateLimitContextFactory;
    /// T-0375 (Feature 027): runs the message-rate throttle; `null` when no rate-limit factory is wired.
    private final @Nullable ArtioThrottle throttle;
    /// T-0376 (Feature 027 Rules TX-1 to TX-7): the FIX throttle extension; `null` without a throttle.
    private final @Nullable FixThrottleExtension throttleExtension;
    private final Map<String, Integer> dealerCompIdToId;

    /// T-0131 — venue-wide allocator that resolves a stable
    /// `participantId` for each participant CompID (ADR 023 / T-0062).
    /// When non-null, outbound `MatchingCommand`s are stamped with the
    /// participantId so the matching layer's `participantOrders` index
    /// is keyed on a venue-monotonic identity rather than the volatile
    /// process-local `sessionId`. Without this stamp, a CoD-fired
    /// `CancelAll` (which the handler already stamps with participantId
    /// when an allocator is wired) finds zero orders because the
    /// originating `NEW_ORDER`s were indexed under `sessionId` instead.
    /// `null` in Topology A / any deployment without persistence; the
    /// matching layer then falls back to `sessionId` consistently.
    private final @Nullable ParticipantIdAllocator participantIdAllocator;

    /// Per-`intSessionId` cache of the resolved `participantId`. Populated
    /// at `registerSession` so the hot dispatch path doesn't pay an
    /// allocator lookup per command.
    private final ConcurrentHashMap<Integer, Integer> participantIdByIntSessionId =
            new ConcurrentHashMap<>();

    /// Feature 042: the order-entry core both protocols share; it holds the mass-cancel flow
    /// (T-0041).
    private final ArtioOrderEntryCore orderEntryCore;
    /// Per-session rate-limit context keyed on intSessionId. Created at
    /// `registerSession` from the [SessionRateLimitContextFactory] when one
    /// is wired (rate-limit feature enabled). Consulted by `onMessage` when
    /// invoking the translator for OTR / token-bucket checks.
    private final ConcurrentHashMap<Integer, SessionRateLimitContext> rateLimitCtxByIntSessionId
            = new ConcurrentHashMap<>();

    /// Drop-copy sessions tracked by their composite-key string projection,
    /// mapping to the live Artio `Session` we registered with `DropCopyDispatcher`.
    /// Needed so [#onDisconnect] can unregister using the same Session
    /// reference it registered with. T-0129 slice 4c2g — fully migrated
    /// to Artio (`Session.trySend` consumer path).
    private final ConcurrentHashMap<String, Session> dropCopySessions = new ConcurrentHashMap<>();

    /// T-0456: the last inbound message taken on each order-entry session, kept across the
    /// library's reconnects.
    private final ReceivedSequenceNumbers receivedSequenceNumbers = new ReceivedSequenceNumbers();

    /// T-0456: what the order-entry library reads just after a stall, held until it is known
    /// whether the engine took the sessions back.
    private final LibraryStallHold stallHold = new LibraryStallHold();

    /// T-0469: what the venue sends on the order-entry sessions waits for while the engine may hold
    /// them ([LibraryTakeoverGate]).
    private final LibraryTakeoverGate takeoverGate = new LibraryTakeoverGate(this::heldSession);

    // --- Lifecycle gates ---

    /// The logon-time admission gates, shared with the other order-entry protocols (Feature 042).
    private final LogonGates logonGates;

    // --- Per-session state ---

    /// Venue-internal monotonic int id; rolls over at 0xFFFF.
    private final AtomicInteger sessionIdCounter = new AtomicInteger(1);
    private volatile SessionIds sessionIds = SessionIds.SINGLE; // T-0522

    /// Long Artio Session.id() → string projection ("FIX.4.4:SENDER->TARGET").
    private final ConcurrentHashMap<Long, String> compositeKeyByArtioId = new ConcurrentHashMap<>();

    /// String projection → live Session reference.
    private final ConcurrentHashMap<String, Session> sessionByCompositeKey = new ConcurrentHashMap<>();

    /// String projection → venue-internal intSessionId.
    private final ConcurrentHashMap<String, Integer> intSessionIdByCompositeKey = new ConcurrentHashMap<>();

    /// Reverse map for RFQ + admin lookups.
    private final ConcurrentHashMap<Integer, Session> sessionByIntId = new ConcurrentHashMap<>();
    /// Feature 042: the venue-internal ids of the registered sessions of other protocols (FIXP),
    /// which [#allocateSessionId] skips.
    private final Set<Integer> otherProtocolSessionIds = ConcurrentHashMap.newKeySet();
    /// Feature 042: another protocol's sessions, registered as this acceptor's.
    private final ArtioOrderEntrySessions orderEntrySessions;
    /// T-0148 / ADR-020 — participant CompID -> live Session. The CompID is
    /// stable across session-layer restarts (the integer sessionId is not),
    /// so the outbound poller falls back to this map when an event's
    /// encoded sessionId resolves to no live session.
    private final ConcurrentHashMap<String, Session> sessionByParticipantCompId = new ConcurrentHashMap<>();

    /// Composite keys whose next [#onDisconnect] should skip cancel-on-disconnect
    /// because the session is being displaced by a new authenticated logon
    /// (industry convention; see [ForceLogoutIoFilter] for the QFJ-side rationale).
    /// Populated by [OrderEntryAuthenticationStrategy] (slice 4 wires the
    /// callback). Drained by [#onDisconnect].
    private final Set<String> displacedSessions = ConcurrentHashMap.newKeySet();

    /// T-0149 / ADR-022 — lower-48-bit counter source: the venue-wide
    /// OrderIdAllocator when persistence is enabled (restart-unique by
    /// construction), else a process-local fallback (Topology A).
    private final OrderIdSource orderIdSource;

    /// Optional handler for inbound `SecurityStatusRequest (35=e)`.
    /// Wired post-construction; slice 4 binds the Artio sibling.
    private volatile @Nullable ArtioSecurityStatusRequestHandler securityStatusRequestHandler;
    /// Feature 041: answers SecurityListRequest and SecurityDefinitionRequest; `null` refuses them.
    private volatile @Nullable InstrumentDiscovery instrumentDiscovery;

    /// Reusable decoder for inbound `SecurityStatusRequest (35=e)`. Reset
    /// before each decode. Thread-safe in the single-threaded library
    /// poll thread that owns [SessionHandler] callbacks.
    private final SecurityStatusRequestDecoder securityStatusRequestDecoder = new SecurityStatusRequestDecoder();

    /// Reusable inbound-tag scanner — extracts ClOrdID / OrigClOrdID /
    /// Symbol / Side from inbound order messages so the rejection callback
    /// can echo them on the reject ER. Single-threaded (library poll thread).
    private final InboundOrderContext inboundContext = new InboundOrderContext();
    /// Feature 042: the arriving message as the throttle sees it; library poll thread only.
    private final QueuedRequest inboundRequest = new QueuedRequest();
    /// T-0513 (ADR 056, section 5): on a matching cluster, what is done with a session's reports at
    /// its logon and logoff; `null` elsewhere.
    private volatile @Nullable SessionReports sessionReports;
    /// T-0513: the connection that each session was reported as logged on with.
    private final Map<Session, Long> reportedConnections = new ConcurrentHashMap<>();
    /// T-0237: the sessions held offline, and the daily sequence resets; none until wired.
    private volatile @Nullable OfflineSessions offlineSessions;
    private volatile SequenceResets sequenceResets = new SequenceResets();
    private final OtfParser inboundContextParser = new OtfParser(inboundContext, new LongDictionary());

    /// F-040: encodes (through the order-entry dialect plugin), frames and sends the
    /// ExecutionReport / OrderCancelReject / BusinessMessageReject messages this class emits.
    private final OeOutboundSender oeSender;
    /// T-0181 (Feature 040 Rule NEG-3): each order-entry session's dialect.
    private final OeSessionDialects dialects;
    private final OeSessionBinding binding;
    /// The rejects the acceptor sends (moved out of it, T-0375).
    private final OeRejectSender rejects;

    /// The answers to mass status and instrument discovery requests (moved out, T-0376).
    private final ArtioQueryRequests queries;

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Builds the Artio market acceptor. Constructor preserves the
    /// MarketAcceptor surface where each parameter has an Artio
    /// equivalent; subsystems that don't yet exist (e.g. an Artio
    /// rateLimitContextFactory variant) accept the QFJ-side type
    /// directly since the underlying domain types are identical.
    ///
    /// @param sessionRegistryArg             participant registry
    /// @param instrumentServiceArg           symbol → instrumentId resolver
    /// @param orderContextStoreArg           order-context tracking
    /// @param sessionDispatcherArg           matching-layer dispatch
    /// @param rfqTransportArg                RFQ transport
    /// @param dropCopyDispatcherArg          DC registration + fan-out
    /// @param cancelOnDisconnectHandlerArg   cancel-on-disconnect
    /// @param artioFixTranslatorArg          inbound decoder (T-0132)
    /// @param execReportBuilderArg           outbound ER encoder (T-0133)
    /// @param pendingCancelAllRegistryArg    pending CancelAll gate
    /// @param featureSetArg                  feature catalog
    /// @param perSessionTransportsArg        per-session matching transports
    /// @param defaultTransportArg            fallback transport
    /// @param rateLimitContextFactoryArg     rate-limit context factory (nullable)
    /// @param recovered                      whether it starts recovered (it has nothing to recover)
    /// @param dealerCompIdToIdArg            dealer-CompID → dealer-id map
    /// @param orderIdAllocatorArg            venue-wide order-id allocator
    ///        (nullable; Topology A falls back to process-local)
    /// @param massCancelSemanticsArg         total-affected semantics for mass-cancel confirmation
    /// @param massCancelConfirmationTimeoutSecondsArg mass-cancel confirmation
    ///        timeout, in seconds
    /// @param massCancelTimeoutExecutorArg   scheduler for mass-cancel confirmation timeouts (nullable)
    /// @param participantIdAllocatorArg      venue-wide participant-id allocator (nullable)
    /// @param oeSenderArg                    order-entry dialect sender (F-040)
    public ArtioMarketAcceptor(
            final SessionRegistry sessionRegistryArg,
            final InstrumentService instrumentServiceArg,
            final OrderContextStore orderContextStoreArg,
            final SessionDispatcher sessionDispatcherArg,
            final Transport<RfqCommand, RfqEvent> rfqTransportArg,
            final @Nullable DropCopyDispatcher dropCopyDispatcherArg,
            final CancelOnDisconnectHandler cancelOnDisconnectHandlerArg,
            final ArtioFixTranslator artioFixTranslatorArg,
            final ArtioExecutionReportBuilder execReportBuilderArg,
            final PendingCancelAllRegistry pendingCancelAllRegistryArg,
            final @Nullable OrderIdAllocator orderIdAllocatorArg,
            final FeatureSetHolder featureSetArg,
            final Map<String, Transport<MatchingCommand, MatchingEvent>> perSessionTransportsArg,
            final Transport<MatchingCommand, MatchingEvent> defaultTransportArg,
            final @Nullable SessionRateLimitContextFactory rateLimitContextFactoryArg,
            final boolean recovered,
            final Map<String, Integer> dealerCompIdToIdArg,
            final MassCancelTotalAffectedSemantics massCancelSemanticsArg,
            final int massCancelConfirmationTimeoutSecondsArg,
            final @Nullable ScheduledExecutorService massCancelTimeoutExecutorArg,
            final @Nullable ParticipantIdAllocator participantIdAllocatorArg,
            final OeOutboundSender oeSenderArg) {
        this.oeSender = oeSenderArg;
        this.dialects = oeSenderArg.dialects();
        this.binding = new OeSessionBinding(dialects);
        this.rejects = new OeRejectSender(oeSenderArg);
        this.sessionRegistry = sessionRegistryArg;
        this.instrumentService = instrumentServiceArg;
        this.orderContextStore = orderContextStoreArg;
        this.dispatchFailureHandler = new MatchingDispatchFailureHandler(this.orderContextStore);
        this.sessionDispatcher = sessionDispatcherArg;
        this.rfqTransport = rfqTransportArg;
        this.dropCopyDispatcher = dropCopyDispatcherArg;
        this.cancelOnDisconnectHandler = cancelOnDisconnectHandlerArg;
        this.artioFixTranslator = artioFixTranslatorArg;
        this.queries = new ArtioQueryRequests(orderContextStoreArg, execReportBuilderArg, oeSenderArg);
        this.pendingCancelAllRegistry = pendingCancelAllRegistryArg;
        this.orderIdSource = new OrderIdSource(orderIdAllocatorArg);
        this.featureSet = featureSetArg;
        this.perSessionTransports = perSessionTransportsArg;
        this.defaultTransport = defaultTransportArg;
        this.rateLimitContextFactory = rateLimitContextFactoryArg;
        this.throttle = rateLimitContextFactoryArg == null ? null
                : new ArtioThrottle(rateLimitContextFactoryArg.checker());
        this.throttleExtension = rateLimitContextFactoryArg == null ? null
                : new FixThrottleExtension(oeSenderArg, rateLimitContextFactoryArg.checker().weightTable());
        this.dealerCompIdToId = dealerCompIdToIdArg;
        this.logonGates = new LogonGates(recovered, pendingCancelAllRegistryArg, dealerCompIdToIdArg);
        this.participantIdAllocator = participantIdAllocatorArg;
        this.orderEntrySessions = new ArtioOrderEntrySessions(this::allocateSessionId, otherProtocolSessionIds,
                sessionRegistryArg, participantIdAllocatorArg, participantIdByIntSessionId, rateLimitContextFactoryArg,
                rateLimitCtxByIntSessionId, throttle, cancelOnDisconnectHandlerArg, featureSetArg);
        artioFixTranslatorArg.blocks().via(sessionDispatcherArg, () -> dispatchFailureHandler);
        this.orderEntrySessions.entriesVia(sessionDispatcherArg);
        this.orderEntryCore = new ArtioOrderEntryCore(artioFixTranslatorArg, orderContextStoreArg, orderIdSource,
                rateLimitCtxByIntSessionId, throttle, this::dispatchMatching, () -> venueClock.millis(),
                this::requesterSink, massCancelSemanticsArg, massCancelConfirmationTimeoutSecondsArg,
                massCancelTimeoutExecutorArg);
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// Marks the session identified by `compositeKey` as being
    /// displaced by a new authenticated logon. Suppresses
    /// cancel-on-disconnect on the next [#onDisconnect].
    ///
    /// @param compositeKey string projection (`"FIX.4.4:SENDER->TARGET"`)
    public void markDisplacement(final String compositeKey) {
        displacedSessions.add(compositeKey);
    }

    /// T-0257: whether the acceptor takes logons (recovery is complete).
    ///
    /// @return `true` once logons are accepted
    public boolean isRecoveryComplete() {
        return logonGates.recoveryComplete();
    }

    /// Feature 042: the logon-time admission gates, for the other order-entry protocols.
    ///
    /// @return the gates
    public LogonGates logonGates() {
        return logonGates;
    }

    /// Feature 042: the order-entry sessions of the other protocols, registered with this acceptor's
    /// session ids, participant ids, rate limits, throttle and cancel on disconnect.
    ///
    /// @return the sessions
    public OrderEntrySessions orderEntrySessions() {
        return orderEntrySessions;
    }

    /// Feature 042: the order-entry core another protocol's sessions share with this acceptor's
    /// (design §4.1), for sessions registered through [#orderEntrySessions].
    ///
    /// @return the core
    public OrderEntryCore orderEntryCore() {
        return orderEntryCore;
    }

    /// The requester's sink at the time a deferred mass cancel report is sent: a FIX session's while it
    /// is logged on (one that has gone gets nothing, as before); another protocol's is the sink it asked
    /// through, its configured session's, which stores the report while it is offline (Feature 042
    /// RTX-4, T-0433).
    private @Nullable OrderEntrySink requesterSink(final int intSessionId, final OrderEntrySink asked) {
        if (!(asked instanceof ArtioSessionSink)) {
            // first: the id may by now be another session's
            return asked;
        }
        Session session = sessionByIntId.get(intSessionId);
        return session != null ? new ArtioSessionSink(session, oeSender) : null;
    }

    /// Sets the recovery-complete flag. Called by event-log catch-up
    /// in Topology B/C.
    public void setRecoveryComplete() {
        logonGates.setRecoveryComplete();
        LOG.info("Recovery complete — accepting new logons");
    }

    /// T-0236 (F-009 Rule P-20): sets the condition under which logons are refused because
    /// good-till-date orders that were overdue at recovery have not been expired yet. Set before
    /// [#setRecoveryComplete], so that there is no moment at which a logon is taken while such
    /// an order is still open.
    ///
    /// @param pending `true` while logons must be held
    public void setOverdueExpiryHold(final BooleanSupplier pending) {
        logonGates.setOverdueExpiryHold(pending);
    }

    /// LEGACY fallback reseed (T-0149): only meaningful when persistence is
    /// disabled (no OrderIdAllocator). With the allocator wired, restart
    /// uniqueness comes from the ADR-022 watermark file and this is a no-op.
    ///
    /// @param minNextCounter minimum next counter value for the fallback
    public void seedOrderIdCounter(final long minNextCounter) {
        orderIdSource.seed(minNextCounter);
        LOG.info("orderId counter seeded to >= {} after recovery", minNextCounter);
    }

    /// ADR 041 (T-0092): raises the order-id counter above `floor`: in a matching cluster
    /// deployment, a session process's counters start above every counter an earlier producer
    /// epoch issued (see [OrderIdAllocator#raiseFloor]).
    ///
    /// @param floor the lowest counter value already reserved
    public void raiseOrderIdFloor(final long floor) {
        orderIdSource.raiseFloor(floor);
        LOG.info("orderId counter raised above {}", floor);
    }

    /// T-0522 (ADR 057): sets how sessions and orders are numbered, once, before the first logon.
    /// @param sessionIdsArg the layout
    public void setSessionIds(final SessionIds sessionIdsArg) {
        this.sessionIds = sessionIdsArg;
        orderEntryCore.sessionIds(sessionIdsArg);
    }

    /// How sessions and orders are numbered (T-0522). @return the layout
    public SessionIds sessionIds() { return sessionIds; }

    /// T-0513 (ADR 056, section 4): the sessions that log on from now are numbered above `floor`.
    /// A gateway that has read its state back holds orders whose ids carry the session numbers of
    /// the gateway before; no new session is given one of those.
    ///
    /// @param floor the highest local session number already in use (T-0522: the low 16 bits)
    public void raiseSessionIdFloor(final int floor) {
        sessionIdCounter.accumulateAndGet(floor + 1, Math::max);
    }

    /// Enables / disables the quiescence gate that blocks new logons
    /// during a planned handoff.
    ///
    /// @param waiting `true` to refuse new logons
    public void setQuiescenceWaiting(final boolean waiting) {
        logonGates.setQuiescenceWaiting(waiting);
        LOG.info("Quiescence gate {}", waiting ? "enabled" : "disabled");
    }

    /// T-0035 — wires the participant `SecurityStatusRequest (35=e)`
    /// handler.
    ///
    /// @param handler the request handler, or `null` to disable
    public void setSecurityStatusRequestHandler(final @Nullable ArtioSecurityStatusRequestHandler handler) {
        this.securityStatusRequestHandler = handler;
    }

    /// Feature 041 (T-0294): wires instrument discovery, which answers `SecurityListRequest (35=x)`
    /// and `SecurityDefinitionRequest (35=c)` (each also gated by the feature catalog).
    ///
    /// @param discovery the discovery service, or `null` to refuse both
    public void setInstrumentDiscovery(final @Nullable InstrumentDiscovery discovery) {
        this.instrumentDiscovery = discovery;
    }

    /// Returns the string-projection composite keys of currently
    /// logged-in sessions. Used by `ArtioSecurityStatusBroadcaster`
    /// to fan-out `35=f` on cache transitions.
    ///
    /// @return iterable of composite keys
    public Iterable<String> loggedInSessionIds() {
        return sessionByCompositeKey.keySet();
    }

    /// T-0129 slice 4c2h — true when the venue-side `onSessionAcquired`
    /// callback has completed for the given (local, remote) compID pair.
    /// QFJ's `awaitLogon` returns when the wire-side Logon round-trip
    /// completes, which happens BEFORE Artio's library asynchronously
    /// acquires the session. Tests that send application messages
    /// immediately after `awaitLogon` would otherwise race with
    /// session registration. Used by `TopologyASystemTest.additional*`.
    ///
    /// @param senderCompId venue acceptor compID (local side)
    /// @param targetCompId client compID (remote side)
    /// @return `true` if the session is fully registered
    public boolean isSessionRegistered(final String senderCompId, final String targetCompId) {
        return registeredKey(senderCompId, targetCompId) != null;
    }

    /// T-0181 (Rule NEG-6): the key of the registered session of these CompIDs, whichever loaded
    /// dialect's `BeginString` it has; `null` if none is registered.
    private @Nullable String registeredKey(final String senderCompId, final String targetCompId) {
        for (final String beginString : dialects.beginStrings()) {
            String key = OeSessionBinding.keyText(beginString, senderCompId, targetCompId);
            if (sessionByCompositeKey.containsKey(key)) {
                return key;
            }
        }
        return null;
    }

    /// Live mapping of intSessionId → Artio Session for RFQ response
    /// delivery + admin lookups.
    ///
    /// @return reverse session map
    public Map<Integer, Session> idToSessionMap() {
        return sessionByIntId;
    }

    /// Disconnects the active session identified by `senderCompId` /
    /// `targetCompId` (if any), marking it displaced first so the
    /// resulting [#onDisconnect] skips cancel-on-disconnect. Used by
    /// the membership layer's session-removed listener.
    ///
    /// @param senderCompId venue acceptor compID (local side)
    /// @param targetCompId client compID (remote side)
    /// @param reason       human-readable reason for the disconnect
    /// @return `true` if an active session was found and disconnected
    public boolean disconnectSession(final String senderCompId, final String targetCompId, final String reason) {
        String compositeKey = registeredKey(senderCompId, targetCompId);
        Session session = compositeKey != null ? sessionByCompositeKey.get(compositeKey) : null;
        if (compositeKey == null || session == null) {
            return false;
        }
        markDisplacement(compositeKey);
        // T-0303: a removed session is not coming back: its RFQ quotes are withdrawn, unlike on a
        // re-logon displacement.
        removedSessions.add(compositeKey);
        LOG.info("Disconnecting session {} reason='{}'", compositeKey, reason);
        // T-0375 (Feature 027 Rule RL-17): its queued messages are rejected first, on the poller thread.
        Integer intId = intSessionIdByCompositeKey.get(compositeKey);
        if (throttle == null || intId == null
                || !throttle.requestVenueLogout(intId,
                        // T-0469: made later if the engine holds the session: on the object held then.
                        () -> SessionOutboundWriter.logoutAndDisconnect(heldSession(session)))) {
            SessionOutboundWriter.logoutAndDisconnect(session);
        }
        return true;
    }

    /// Resolves a participant's FIX CompID back to the live Artio
    /// [Session]. T-0148 / ADR-020 — resolves the live session for a
    /// participant CompID (stable across session-layer restarts). Used by
    /// the outbound poller's stale-sessionId routing fallback.
    ///
    /// @param participantCompId the participant's FIX CompID
    /// @return the live session, or null if not connected
    public @Nullable Session sessionForParticipant(final String participantCompId) {
        return sessionByParticipantCompId.get(participantCompId);
    }

    /// Resolves a composite-key string projection back to the live
    /// Artio [Session]. Returns `null` when no session is currently
    /// logged in for that key.
    ///
    /// Used by outbound dispatchers (e.g. [ArtioSecurityStatusBroadcaster])
    /// that key on the string projection rather than the venue-internal
    /// intSessionId.
    ///
    /// @param compositeKey string projection (`"FIX.4.4:SENDER->TARGET"`)
    /// @return the live Session or `null`
    public @Nullable Session sessionFor(final String compositeKey) {
        return sessionByCompositeKey.get(compositeKey);
    }

    // --- SessionAcquireHandler ---

    @Override
    public SessionHandler onSessionAcquired(final Session session, final SessionAcquiredInfo acquiredInfo) {
        // T-0129: after the logon and before any message. Artio's `onSessionStart` is its
        // sequence-reset callback: a client that resets by a Logon while connected.
        LOG.debug("onSessionAcquired: id={} {}", session.id(), binding.keyText(session));
        // T-0181: the session's dialect first, so nothing is sent to it in another one.
        final String mismatch = binding.onAcquired(session);
        if (mismatch != null) {
            binding.logout(session, mismatch);
            return this;
        }
        // T-0237: a session held offline for its participant's reports is not a logon.
        final OfflineSessions offline = offlineSessions;
        if (offline != null && offline.onAcquired(session)) {
            return this;
        }
        final boolean logon = session.state() != SessionState.DISCONNECTED;
        if (offline != null && logon) {
            sequenceResets.loggedOn(session.compositeKey().remoteCompId(), binding.versionOf(session));
        }
        registerSession(session);
        // The held session is released only once the logon is registered: a report routed
        // meanwhile finds the participant's session in one or the other (the same object, reattached).
        if (offline != null && logon && compositeKeyByArtioId.containsKey(session.id())) {
            offline.onLoggedOn(session);
        }
        return this;
    }

    /// T-0181: the order-entry library is handing this session over (its acquire handler calls this
    /// before [#onSessionAcquired]), so that it is bound to its dialect ([OeSessionBinding]).
    ///
    /// @param session the session
    public void orderEntryLibraryAcquiring(final Session session) {
        binding.acquiring(session);
    }

    /// T-0237: holds the sessions of participants who are logged off, so that their reports are
    /// kept for their resend request ([OfflineSessions]), and records their logons in the daily
    /// sequence resets.
    ///
    /// @param offlineArg the holder
    /// @param resetsArg the daily sequence resets
    public void setOfflineSessions(final OfflineSessions offlineArg, final SequenceResets resetsArg) {
        this.sequenceResets = resetsArg;
        this.offlineSessions = offlineArg;
    }

    /// T-0513 (ADR 056, section 5): on a matching cluster, sets what is done with a session's
    /// reports at its logon and logoff. No session is then held offline.
    ///
    /// @param reports the gateway's handling of the sessions' reports
    public void setSessionReports(final SessionReports reports) {
        this.sessionReports = reports;
    }

    /// T-0303: the RFQ logon gate shared with the RFQ response poller (Feature 011 Rule DC-3).
    ///
    /// @param gate the gate
    public void setRfqLogonGate(final RfqLogonGate gate) {
        logonGates.setRfqLogonGate(gate);
    }

    /// T-0237: the order-entry sessions logged on.
    ///
    /// @return the sessions
    public Collection<Session> loggedOnSessions() {
        return List.copyOf(sessionByCompositeKey.values());
    }

    /// T-0237: holds the session of a participant who has disconnected, unless the venue is stopping, or
    /// the participant is logged on again on another connection. T-0182: nor a drop-copy one (a gate
    /// refused it): the hold goes by id, and the order-entry engine may have that id for another.
    private void holdOffline(final Session session, final DisconnectReason reason) {
        final OfflineSessions offline = offlineSessions;
        if (offline == null) {
            return;
        }
        if (sessionReports != null) {
            // T-0513 (ADR 056, section 5): on a matching cluster no session is held offline. The
            // reports made while a participant is away are fetched from a replica at its Logon.
            offline.letGo(session);
            return;
        }
        offline.letGo(session); // T-0182: first, whatever the reason
        CompositeKey ck = session.compositeKey();
        SessionRegistry.SessionInfo info = sessionRegistry.get(ck.localCompId(), ck.remoteCompId());
        if (reason != DisconnectReason.ENGINE_SHUTDOWN && reason != DisconnectReason.LIBRARY_DISCONNECT
                && (info == null || info.sessionType() != SessionRegistry.SessionType.DROP_COPY)
                && !sessionByParticipantCompId.containsKey(ck.remoteCompId())) {
            offline.holdDisconnected(session);
        }
    }

    /// Per-session registration shared between `onSessionAcquired` (initial
    /// logon) and `onSessionStart` (sequence-reset while connected). Idempotent
    /// for the same composite key.
    private void registerSession(final Session session) {
        String compositeKey = binding.keyText(session);
        CompositeKey ck = session.compositeKey();
        String senderCompId = ck.localCompId();
        String targetCompId = ck.remoteCompId();

        noteDisplacement(session, compositeKey);

        SessionRegistry.SessionInfo info = sessionRegistry.get(senderCompId, targetCompId);
        if (info == null) {
            LOG.warn("Unknown participant on logon: {}", compositeKey);
            return;
        }

        // Drop-copy sessions are another engine's, whose ids overlap order entry's: they are told by
        // their key, before the dedup by id below, which could skip one (T-0129 slice 4c2m). They need
        // none: the dispatcher rebinds the subscription, with its queue, on a reconnect. The gates apply.
        if (info.sessionType() == SessionRegistry.SessionType.DROP_COPY) {
            registerDropCopy(session, info, compositeKey, senderCompId, targetCompId);
            return;
        }

        // Order-entry: skip re-registration on the sequence-reset re-fire
        // (onSessionStart fires after onSessionAcquired had already registered).
        if (compositeKeyByArtioId.containsKey(session.id())) {
            sessionByParticipantCompId.put(targetCompId, session);
            reattach(session, compositeKey, targetCompId);
            return;
        }
        if (rejectLogonGate(session, compositeKey, senderCompId, targetCompId)) {
            if (offlineSessions != null && !sessionByParticipantCompId.containsKey(targetCompId)) {
                offlineSessions.onRefused(session); // T-0182: until it disconnects, and is held again
            }
            return;
        }
        // T-0148 / ADR-020: the restart-stable participant lookup; T-0182: not of a refused logon.
        sessionByParticipantCompId.put(targetCompId, session);
        registerOrderEntry(session, info, compositeKey, senderCompId, targetCompId);
    }

    /// T-0129 slice 4c1 / T-0155 — displacement detection (moved here
    /// from the SessionExistsHandler, which no longer bridges acquisition
    /// under SOLE_LIBRARY mode). A re-logon for a composite key that
    /// already has a DIFFERENT live session means the old connection is
    /// being displaced: mark it so its impending onDisconnect skips
    /// cancel-on-disconnect (parity with QFJ ForceLogoutIoFilter).
    /// T-0342: not when the session it replaces was registered while its participant was away (a
    /// takeover, T-0269): no connection of the participant's is being displaced, and its next
    /// disconnect cancels and withdraws as usual (Feature 011 Rule DC-2).
    @SuppressWarnings("ReferenceEquality") // Artio Sessions by identity: a re-logon brings a new one for the key
    private void noteDisplacement(final Session session, final String compositeKey) {
        Session existing = sessionFor(compositeKey);
        if (existing != null && existing != session && !registeredAway.contains(compositeKey)) {
            markDisplacement(compositeKey);
            LOG.info("Session displaced by re-logon: {}", compositeKey);
        }
    }

    /// A drop-copy session's logon: through the logon gates, its subscription registered or rebound.
    private void registerDropCopy(final Session session, final SessionRegistry.SessionInfo info,
            final String compositeKey, final String senderCompId, final String targetCompId) {
        if (rejectLogonGate(session, compositeKey, senderCompId, targetCompId)) {
            return;
        }
        if (dropCopyDispatcher != null) {
            dropCopyDispatcher.register(compositeKey, session, info.firmId());
            dropCopySessions.put(compositeKey, session);
            LOG.info("Drop-copy session registered: {} firmId={}", compositeKey, info.firmId());
        } else {
            LOG.warn("Drop-copy session acquired but no DropCopyDispatcher wired: {}", compositeKey);
        }
    }

    /// T-0269: a session taken over offline, now its participant's logon: the same session,
    /// perhaps as a new object.
    @SuppressWarnings("ReferenceEquality") // Artio Sessions by identity: a re-logon brings a new one for the key
    private void reattach(final Session session, final String compositeKey, final String targetCompId) {
        Session registered = sessionByCompositeKey.get(compositeKey);
        Integer intId = intSessionIdByCompositeKey.get(compositeKey);
        Integer takenOverDealer = dealerCompIdToId.get(targetCompId);
        // T-0543: its logon entry, once its participant is connected. T-0513: on a matching cluster
        // the entry is sent once the session's waiting reports are (registerOrderEntry).
        if (sessionReports == null) {
            orderEntrySessions.logon(session.state() != SessionState.DISCONNECTED, intId, targetCompId,
                    session.lastReceivedMsgSeqNum());
        }
        if (registered != null && registered != session && intId != null) {
            sessionByCompositeKey.put(compositeKey, session);
            sessionByIntId.put(intId, session);
            if (takenOverDealer != null) {
                sessionByIntId.put(takenOverDealer, session);
            }
            if (throttle != null) {
                throttle.rebind(intId, new FixThrottleHost(session, intId));
            }
            LOG.info("Session taken over offline is logged on: {}", compositeKey);
        }
        // T-0303: a dealer's session registered while it was away (Artio reattaches the same
        // object, or hands a new one): at its logon it is invited again, once.
        boolean awayNowBack = session.state() != SessionState.DISCONNECTED
                && registeredAway.remove(compositeKey);
        extensionReattached(session, intId, awayNowBack);
        if (awayNowBack && takenOverDealer != null && intId != null) {
            sendRfqSessionCommand(8 /* SESSION_UP */, intId, takenOverDealer, 0, targetCompId);
        }
    }

    /// An order-entry session's first registration: its venue-internal id, participant id,
    /// rate-limit state and, for a session that may quote, its dealer routing.
    private void registerOrderEntry(final Session session, final SessionRegistry.SessionInfo info,
            final String compositeKey, final String senderCompId, final String targetCompId) {
        // Allocate venue-internal intSessionId.
        int intSessionId = allocateSessionId();
        sessionRegistry.bindSessionId(intSessionId, info);

        compositeKeyByArtioId.put(session.id(), compositeKey);
        sessionByCompositeKey.put(compositeKey, session);
        intSessionIdByCompositeKey.put(compositeKey, intSessionId);
        sessionByIntId.put(intSessionId, session);

        // T-0131 — resolve and cache the stable participantId for this
        // session so the hot dispatch path can stamp every outbound
        // MatchingCommand without an allocator lookup per command. The
        // CoD handler stamps the same participantId on its CancelAll,
        // keeping the matching layer's `sessionOrders` index aligned
        // between NEW_ORDER insertion and CoD-driven removal.
        if (participantIdAllocator != null) {
            int participantId = participantIdAllocator.allocateOrGet(targetCompId);
            participantIdByIntSessionId.put(intSessionId, participantId);
        }

        // T-0129 slice 4c2e — per-session rate-limit context. Mirrors the
        // QFJ-side MarketAcceptor.onLogon wiring of `rateLimitContextFactory.
        // create(intSessionId, firmId)`. Without this the translator's
        // OTR / token-bucket checks see a null rateLimitCtx and never reject
        // breach orders.
        if (rateLimitContextFactory != null && throttle != null) {
            SessionRateLimitContext rlCtx = rateLimitContextFactory.create(senderCompId, targetCompId, compositeKey);
            rateLimitCtxByIntSessionId.put(intSessionId, rlCtx);
            throttle.register(intSessionId, new FixThrottleHost(session, intSessionId), rlCtx);
            extensionLoggedOn(session, rlCtx);
        }
        registerDealer(session, info, compositeKey, targetCompId, intSessionId);
        LOG.info("Session logged on: {} intSessionId={}", compositeKey, intSessionId);
        final boolean connected = session.state() != SessionState.DISCONNECTED;
        final long logonNumber = session.lastReceivedMsgSeqNum();
        final SessionReports reports = sessionReports;
        if (reports != null && connected) {
            // T-0513: the logon entry goes to the shards after the reports that wait are sent.
            final long connectionId = session.connectionId();
            reportedConnections.put(session, connectionId);
            reports.loggedOn(targetCompId, connectionId,
                    orderEntrySessions.logonLater(intSessionId, targetCompId, logonNumber));
        } else {
            orderEntrySessions.logon(connected, intSessionId, targetCompId, logonNumber);
        }
    }

    /// T-0376 (Feature 027 Rules TX-1, TX-2): whether the session uses the throttle extension, decided
    /// at its logon by its dialect, and its limits announced if it does.
    private void extensionLoggedOn(final Session session, final SessionRateLimitContext rlCtx) {
        final OeSessionDialects.Dialect dialect = dialects.forSession(session.id());
        if (throttleExtension != null) {
            throttleExtension.loggedOn(session, rlCtx, dialect != null ? dialect.plugin() : null,
                    session.state() != SessionState.DISCONNECTED);
        }
    }

    /// T-0376 (Feature 027 Rule TX-6): an order request released from the throttle's queue, and taken, on a
    /// session with the extension: its answer carries `ThrottleStatus=1`.
    private void markReleased(final Session session, final long messageType, final SessionRateLimitContext ctx) {
        if (ctx.extension() != null && isOrderRequest(messageType) && inboundContext.clOrdId != null) {
            oeSender.releasedRequests().record(session.id(), inboundContext.clOrdId, inboundContext.throttleInst);
        }
    }

    /// T-0376: a session taken over offline (T-0269) uses the throttle extension or not by the dialect of its
    /// participant's Logon, and is told its limits then.
    private void extensionReattached(final Session session, final @Nullable Integer intId, final boolean loggedOn) {
        SessionRateLimitContext rlCtx = loggedOn && intId != null ? rateLimitCtxByIntSessionId.get(intId) : null;
        if (rlCtx != null) {
            extensionLoggedOn(session, rlCtx);
        }
    }

    /// Dealer routing (RFQ). T-0304: every session that may quote has a dealer id, so that a dealer
    /// list changed at runtime can invite it; a requester-only session is never invited.
    private void registerDealer(final Session session, final SessionRegistry.SessionInfo info,
            final String compositeKey, final String targetCompId, final int intSessionId) {
        Integer dealerId = info.rfqRole().mayQuote()
                ? Integer.valueOf(DealerListLoader.dealerIdFor(dealerCompIdToId, targetCompId)) : null;
        // T-0342: any session a spare acquires offline in a takeover (T-0269) is registered away,
        // dealer or not, until its participant logs on.
        boolean away = session.state() == SessionState.DISCONNECTED;
        if (away) {
            registeredAway.add(compositeKey);
        }
        if (dealerId != null) {
            sessionByIntId.put(dealerId, session);
            // T-0303: a dealer logged on is invited to the RFQs opened from now on; not a session a
            // spare acquires offline in a takeover (T-0269), whose participant is away.
            if (!away) {
                sendRfqSessionCommand(8 /* SESSION_UP */, intSessionId, dealerId, 0, targetCompId);
            }
        }
    }

    /// Applies the logon-time admission gates (recovery / planned maintenance /
    /// pending CancelAll). Returns `true` — having already logged the session
    /// out — when the logon must be rejected. Shared by the order-entry and
    /// drop-copy registration paths so both honour the same gates.
    ///
    /// @param session the connecting session
    /// @param compositeKey the human-readable composite-key string for logs
    /// @param senderCompId the acceptor-side (local) CompID
    /// @param targetCompId the client-side (remote) CompID
    /// @return `true` if the logon was rejected (and the session logged out)
    private boolean rejectLogonGate(final Session session, final String compositeKey,
                                    final String senderCompId, final String targetCompId) {
        LogonGates.Cause cause = logonGates.check(senderCompId, targetCompId);
        if (cause == null) {
            return false;
        }
        LOG.warn("Rejecting logon — {}: {}", cause.logText(), compositeKey);
        SessionOutboundWriter.logoutAndDisconnect(session);
        return true;
    }

    // --- SessionHandler ---

    @Override
    public void onSessionStart(final Session session) {
        // Artio invokes this on sequence-reset-via-logon-while-connected
        // (NOT initial session start — that's `onSessionAcquired`). Re-run
        // registerSession in case the reset has effectively given us a
        // fresh session (idempotent if already registered).
        // T-0181: also a Logon reaching a session the library already holds (a spare's, taken over
        // offline): its dialect is the Logon's.
        final String mismatch = binding.onSessionStart(session);
        if (mismatch != null) {
            binding.logout(session, mismatch);
            return;
        }
        registerSession(session);
    }

    @Override
    public Action onDisconnect(final int libraryId, final Session session, final DisconnectReason reason) {
        // T-0456: messages held after a stall came before the disconnect, and are taken first.
        if (receivedSequenceNumbers.tracks(libraryId)) {
            stallHold.release(session.id(), this::takeHeld);
            // T-0469: what is sent on the session no longer waits for the engine to hand it back.
            takeoverGate.released(session.id());
        }
        CompositeKey ck = session.compositeKey();
        String sessionKey = binding.keyText(session);

        // Drop-copy sessions are classified by composite key (they live on a
        // separate Artio engine whose session.id() space overlaps order-entry's,
        // so id-keyed lookup would misclassify on a collision).
        Session trackedDc = dropCopySessions.get(sessionKey);
        if (trackedDc != null) {
            dropCopyDisconnected(trackedDc, session, sessionKey, reason);
            return Action.CONTINUE;
        }

        // T-0181: the key it was registered under (its dialect's BeginString may differ from now's).
        String compositeKey = compositeKeyByArtioId.remove(session.id());
        if (compositeKey == null) {
            // Never-fully-acquired order-entry session; nothing to clean up.
            holdOffline(session, reason);
            return Action.CONTINUE;
        }
        sessionByCompositeKey.remove(compositeKey);
        Integer intSessionId = intSessionIdByCompositeKey.remove(compositeKey);

        if (intSessionId != null) {
            orderEntryDisconnected(intSessionId, compositeKey, ck);
            if (throttleExtension != null) {
                oeSender.releasedRequests().forget(session.id()); // T-0376
            }
        }

        // Remove dealer mapping if present.
        Integer dealerId = dealerCompIdToId.get(ck.remoteCompId());
        if (dealerId != null) {
            sessionByIntId.remove(dealerId);
        }

        // T-0148: drop the participant lookup only if it still points at
        // THIS session — a displacement re-logon has already replaced it.
        final boolean last = sessionByParticipantCompId.remove(ck.remoteCompId(), session);
        final SessionReports reports = sessionReports;
        // T-0513: the connection that the session was registered with: a session that has ended
        // may not say its connection any more.
        final Long reportedConnection = reportedConnections.remove(session);
        if (reports != null && last && reportedConnection != null) {
            reports.loggedOff(ck.remoteCompId(), reportedConnection); // its reports are counted from here on
        }

        if (reason == DisconnectReason.SLOW_CONSUMER) {
            // ADR 045: the engine disconnected a client that did not read its reports, alone. It
            // gets them by resend at its next logon; meanwhile they go to its session held offline.
            long count = SLOW_CONSUMER_DISCONNECTS.incrementAndGet();
            LOG.warn("Slow client disconnected by the engine: {} ({} so far)", compositeKey, count);
        }
        LOG.info("Session disconnected: {} reason={}", compositeKey, reason);
        holdOffline(session, reason);
        return Action.CONTINUE;
    }

    /// A drop-copy session's disconnect. On a transient TCP drop the client auto-reconnects with
    /// preserved sequence numbers, so we RETAIN the subscription and its buffered queue — reports
    /// for trades that occur while it is offline accumulate and flush on reconnect (AC-DC-06). On a
    /// clean logout, shutdown or auth failure we tear it down. T-0129 slice 4c2m.
    @SuppressWarnings("ReferenceEquality") // a late disconnect is told from the live Session by identity
    private void dropCopyDisconnected(final Session trackedDc, final Session session, final String compositeKey,
            final DisconnectReason reason) {
        // Guard against a stale disconnect: when the same composite key has already reconnected on a
        // newer Session (auto-reconnect, or a fresh logon in the next test method sharing this
        // context), a late onDisconnect for the superseded Session must NOT tear down the live
        // subscription. T-0129 slice 4c2m.
        if (trackedDc != session) {
            LOG.info("Ignoring stale drop-copy disconnect ({}) for superseded session: {}",
                    reason, compositeKey);
            return;
        }
        if (dropCopyDispatcher == null) {
            return;
        }
        if (isTransientDisconnect(reason)) {
            dropCopyDispatcher.markDisconnected(compositeKey);
            LOG.info("Drop-copy session retained (transient {}): {}", reason, compositeKey);
        } else {
            dropCopyDispatcher.remove(compositeKey);
            dropCopySessions.remove(compositeKey);
            LOG.info("Drop-copy session unregistered ({}): {}", reason, compositeKey);
        }
    }

    /// A registered order-entry session's disconnect: its venue-internal state released,
    /// cancel-on-disconnect (skipped on authenticated displacement), and its RFQs ended.
    private void orderEntryDisconnected(final int intSessionId, final String compositeKey, final CompositeKey ck) {
        sessionByIntId.remove(intSessionId);
        rateLimitCtxByIntSessionId.remove(intSessionId);
        if (throttle != null) {
            throttle.unregister(intSessionId);
        }
        participantIdByIntSessionId.remove(intSessionId);
        sessionRegistry.unbindSessionId(intSessionId);
        orderEntrySessions.entry(false, intSessionId, ck.remoteCompId(), 0L); // T-0543: before the cancels

        // Cancel-on-disconnect (skipped on authenticated displacement).
        boolean displaced = displacedSessions.remove(compositeKey);
        if (displaced) {
            LOG.info("Skipping cancel-on-disconnect for displaced session {}", compositeKey);
        } else {
            cancelOnDisconnectHandler.onDisconnect(
                    intSessionId, ck.localCompId(), ck.remoteCompId());
        }
        rfqSessionDown(intSessionId, compositeKey, ck, displaced);
    }

    /// T-0303 (Feature 011 Rules DC-1, DC-2): the RFQs the session requested end; as a dealer,
    /// its quotes are withdrawn when its rfq-cancel-on-disconnect is on (not on a displacement:
    /// the participant is back already), and its logon waits until they are (Rule DC-3).
    private void rfqSessionDown(final int intSessionId, final String compositeKey, final CompositeKey ck,
            final boolean displaced) {
        Integer dealerOrNull = dealerCompIdToId.get(ck.remoteCompId());
        int rfqDealer = dealerOrNull != null ? dealerOrNull : 0;
        SessionRegistry.SessionInfo rfqInfo = sessionRegistry.get(ck.localCompId(), ck.remoteCompId());
        boolean removed = removedSessions.remove(compositeKey);
        registeredAway.remove(compositeKey);
        // T-0304: only a dealer that has quoted has quotes to withdraw.
        boolean withdraw = rfqDealer != 0 && quotingDealers.contains(rfqDealer)
                && (removed || (!displaced && (rfqInfo == null || rfqInfo.rfqCancelOnDisconnect())));
        if (withdraw) {
            quotingDealers.remove(rfqDealer);
            logonGates.rfqLogonGate().withdrawing(rfqDealer);
        }
        // T-0363: under the participant, which keeps its CompID across logons, the engine keeps
        // what the disconnect ended for the participant's QuoteStatusRequests.
        if (!sendRfqSessionCommand(7, intSessionId, rfqDealer, withdraw ? 1 : 0, ck.remoteCompId())
                && withdraw) {
            logonGates.rfqLogonGate().withdrawn(rfqDealer);
        }
    }

    /// Whether a drop-copy disconnect is transient (peer expected to
    /// auto-reconnect with preserved sequence numbers) rather than permanent.
    /// Transient drops retain the subscription so buffered reports replay on
    /// reconnect; everything else (clean logout, engine/library shutdown,
    /// auth/config failure) tears it down.
    ///
    /// @param reason Artio's disconnect reason
    /// @return `true` for an abrupt drop the client will reconnect from
    private static boolean isTransientDisconnect(final DisconnectReason reason) {
        return reason == DisconnectReason.REMOTE_DISCONNECT
                || reason == DisconnectReason.FIX_HEARTBEAT_TIMEOUT;
    }

    @Override
    public void onTimeout(final int libraryId, final Session session) {
        // Artio fires this when the library reconnects and the engine had taken the session back.
        // T-0456: during a hold after a stall, that is the engine's announcement, which the library
        // ignores while it reconnects.
        if (receivedSequenceNumbers.tracks(libraryId)) {
            stallHold.takenBack(session.id());
            if (offlineSessions != null && session.state() != SessionState.DISCONNECTED) {
                offlineSessions.letGo(session); // T-0182: a refused logon's, and its disconnect may never come
            }
            // T-0469: what is sent on it waits until the engine hands it back. Not a session the
            // library held offline (T-0237): the engine does not take those back.
            if (session.state() != SessionState.DISCONNECTED) {
                takeoverGate.takenBack(session.id(), System.nanoTime());
            }
        }
    }

    /// T-0456: the order-entry library has connected to its engine, or lost it: a hold after a
    /// stall does not end while it is disconnected ([LibraryStallHold]).
    ///
    /// @param connected whether it is connected
    public void libraryConnected(final boolean connected) {
        stallHold.libraryConnected(connected);
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session session, final boolean slow) {
        if (slow) {
            LOG.warn("Slow consumer: session={}", binding.keyText(session));
        }
    }

    @Override
    public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                             final int libraryId, final Session session, final int sequenceIndex,
                             final long messageType, final long timestampInNs, final long position,
                             final OnMessageInfo messageInfo) {
        boolean replayed = messageInfo != null && messageInfo.status() == MessageStatus.CATCHUP_REPLAY;
        if (!replayed && receivedSequenceNumbers.tracks(libraryId)
                && stallHold.holds(System.nanoTime(), RealTime.millis())) {
            // T-0456: nothing is recorded during the hold, so a replay starts before what is held.
            if (!isSessionLevel(messageType)) {
                stallHold.hold(session, libraryId, sequenceIndex, messageType, buffer, offset, length,
                        session.awaitingResend());
            }
            return Action.CONTINUE;
        }
        // T-0261: Artio hands the session layer's messages (Heartbeat, Logout, ...) to this handler
        // too, after it has dealt with them itself. They are not the venue's to answer: before,
        // each was logged at WARN as unsupported, and on a drop-copy session answered with a 35=j.
        if (!isSessionLevel(messageType)) {
            onApplicationMessage(buffer, offset, length, session, sequenceIndex, messageType, messageInfo,
                    receivedSequenceNumbers.tracks(libraryId));
        }
        // T-0456: recorded once taken, so that the message's own replay check sees what came before it.
        recordReceived(buffer, offset, length, libraryId, session, sequenceIndex, replayed);
        return Action.CONTINUE;
    }

    /// An application message taken: when it arrives, or when a hold after a stall ends (T-0456).
    private void onApplicationMessage(final DirectBuffer buffer, final int offset, final int length,
            final Session session, final int sequenceIndex, final long messageType,
            final @Nullable OnMessageInfo messageInfo, final boolean orderEntryLibrary) {
        String compositeKey = orderEntryKey(session, messageType, orderEntryLibrary);
        if (compositeKey == null) {
            return;
        }
        Integer intSessionId = intSessionIdByCompositeKey.get(compositeKey);
        if (intSessionId == null) {
            return;
        }

        // T-0375 (Feature 027): what the session's queue releases goes ahead of this message.
        final ArtioThrottle.Entry throttled = throttle != null ? throttle.entry(intSessionId) : null;
        if (throttle != null && throttled != null) {
            throttle.beforeArrival(throttled);
        }

        // T-0129 slice 4c2d — pre-scan the inbound for ClOrdID / OrigClOrdID /
        // Symbol / Side so the rejection callback can echo them on a proper
        // ExecutionReport (35=8 ExecType=8) or OrderCancelReject (35=9). The
        // translator's RejectionCallback API only carries (orderId, reason);
        // additional context is fetched from this single-threaded snapshot.
        inboundContext.reset();
        inboundContext.expectedSender = session.compositeKey().remoteCompId();
        try {
            inboundContext.scan(inboundContextParser, buffer, offset, length, messageType);
        } catch (final RuntimeException e) {
            LOG.debug("Inbound context scan failed on session {}", compositeKey, e);
        }
        if (replayNotTaken(session, messageType, messageInfo, compositeKey)) {
            return;
        }
        inboundContext.replayedRepeat = messageInfo != null
                && messageInfo.status() == MessageStatus.CATCHUP_REPLAY
                && ReceivedSequenceNumbers.msgSeqNum(buffer, offset, length)
                <= receivedSequenceNumbers.highestTaken(session.id(), sequenceIndex);
        try {
            gateAndDispatch(buffer, offset, length, session, messageType, intSessionId, compositeKey, throttled);
        } catch (final RuntimeException e) {
            LOG.error("onMessage failure on session {} msgType={}",
                    compositeKey, Long.toHexString(messageType), e);
        }
    }

    /// T-0456: records a message as taken. One that arrives while Artio waits for the client to fill
    /// a gap is not the last taken (those before it are not taken yet), only the highest. A message
    /// replayed by the engine as it hands the session over is (Artio's session numbers are already
    /// past it), when the session is logged on.
    private void recordReceived(final DirectBuffer buffer, final int offset, final int length, final int libraryId,
            final Session session, final int sequenceIndex, final boolean replayed) {
        // A replay to a session that is not logged on is not taken (replayNotTaken).
        if (replayed && session.state() != SessionState.ACTIVE) {
            return;
        }
        int msgSeqNum = ReceivedSequenceNumbers.msgSeqNum(buffer, offset, length);
        if (replayed) {
            receivedSequenceNumbers.receivedReplayed(libraryId, session.id(), sequenceIndex, msgSeqNum);
        } else if (session.awaitingResend()) {
            receivedSequenceNumbers.receivedPastAGap(libraryId, session.id(), sequenceIndex, msgSeqNum);
        } else {
            receivedSequenceNumbers.received(libraryId, session.id(), sequenceIndex, msgSeqNum);
        }
    }

    /// The order-entry composite key of the session an application message came on, registering
    /// the session if the library has not handed it over yet.
    ///
    /// @return the key, or `null` when the message is not order entry's to take (a drop-copy
    ///         session's, refused here, or a session that does not register)
    private @Nullable String orderEntryKey(final Session session, final long messageType,
            final boolean orderEntryLibrary) {
        // T-0129 slice 4c2g — drop-copy sessions accept admin traffic
        // only; reject all application messages with 35=j
        // (BusinessMessageReject). Mirrors the QFJ-side
        // `DropCopyFIXAcceptor` behaviour (AC-DC-01 / AC-DC-03).
        if (dropCopySessions.containsKey(binding.keyText(session))) {
            // T-0182: in drop copy's own dialect; a drop-copy session's id may be an order-entry one's.
            rejects.sendDropCopyBusinessMessageReject(session, messageType,
                    "Order-entry messages not accepted on drop-copy session");
            return null;
        }
        String compositeKey = compositeKeyByArtioId.get(session.id());
        if (compositeKey != null) {
            return compositeKey;
        }
        // T-0129 slice 4c2e — lazy session registration. Artio's library
        // can deliver an inbound application message before the
        // `onSessionAcquired` callback runs (the engine acks the Logon to
        // the client wire-side immediately, then asynchronously hands the
        // session to the library; messages sent by the client between the
        // logon-ack and the library-acquire arrive at `onMessage` with no
        // prior registration). Lazy-registering here closes that race.
        // Drop-copy sessions are excluded — they return early in
        // registerSession without populating compositeKeyByArtioId.
        // T-0181: bound first, as at the acquisition, before the message is checked or decoded; for
        // the order-entry library's sessions only (a drop-copy session's id may be one's).
        final String mismatch = binding.onEarlyMessage(session, orderEntryLibrary);
        if (mismatch != null) {
            binding.logout(session, mismatch);
            return null;
        }
        registerSession(session);
        return compositeKeyByArtioId.get(session.id());
    }

    /// T-0325: a message replayed from the engine's inbound log as the library took the session
    /// (sent between the Logon reply and the hand-over) is taken only on its own logged-on
    /// session. One replayed to a session handed over offline came from a client that has
    /// gone: taken now, cancel-on-disconnect would never cover it; and Artio routes every
    /// offline session's catch-up by one connection id, so it could reach another's session.
    ///
    /// @return whether the message is not taken
    private boolean replayNotTaken(final Session session, final long messageType,
            final @Nullable OnMessageInfo messageInfo, final String compositeKey) {
        if (messageInfo == null || messageInfo.status() != MessageStatus.CATCHUP_REPLAY
                || (session.state() == SessionState.ACTIVE && !inboundContext.senderMismatch)) {
            return false;
        }
        LOG.warn("Replayed message not taken: session {} is {}{}; 35={} ClOrdID={}", compositeKey,
                session.state(), inboundContext.senderMismatch ? ", and the message is another participant's"
                        : "", msgTypeToString(messageType), inboundContext.clOrdId);
        return true;
    }

    /// The venue catalog's gate and the throttle's, then the message's dispatch.
    private void gateAndDispatch(final DirectBuffer buffer, final int offset, final int length,
            final Session session, final long messageType, final int intSessionId, final String compositeKey,
            final ArtioThrottle.@Nullable Entry throttled) {
        // Feature-034 catalog gate (parity with QFJ SessionHandler): an
        // inbound MsgType the venue catalog tracks but does not enable is
        // rejected with 35=j (UnsupportedMessageType) carrying the
        // FeatureRejectText vocabulary, before any dispatch. e.g. a
        // QuoteRequest (35=R) at a venue with QUOTE_MANAGEMENT.RFQ disabled.
        final String msgTypeStr = msgTypeToString(messageType);
        final CatalogValue gated = SessionMsgTypeFeatureMap.lookup(msgTypeStr);
        if (gated != null && !featureSet.supports(gated)) {
            rejects.sendBusinessMessageReject(session, msgTypeStr, FeatureRejectText.forValue(gated));
            return;
        }
        // T-0181: what the session's dialect does not take (Rules NEG-4, DEC-4).
        if (binding.refuses(session, messageType, msgTypeStr, inboundContext, rejects)) {
            return;
        }
        // T-0375 (Feature 027 Rule RL-15): while the session has messages queued, this one waits too.
        final ArtioThrottle t = throttle;
        if (t != null && throttled != null && t.counts(msgTypeStr)) {
            QueuedRequest request = inboundRequest.fix(buffer, offset, length, messageType);
            // T-0376 (Rule TX-5): ThrottleInst is read on a NewOrderSingle or OrderCancelReplaceRequest only.
            int throttleInst = messageType == MSG_TYPE_NEW_ORDER_SINGLE || messageType == MSG_TYPE_ORDER_CANCEL_REPLACE
                    ? inboundContext.throttleInst : SessionRateLimitContext.NO_THROTTLE_INST;
            if (!t.gate(throttled, request, msgTypeStr, throttleInst)) {
                dispatchApplication(buffer, offset, length, session, messageType, intSessionId, compositeKey);
                t.afterMessage(throttled, request, msgTypeStr);
            }
        } else {
            dispatchApplication(buffer, offset, length, session, messageType, intSessionId, compositeKey);
        }
    }

    /// The translation and dispatch of an application message that has passed the session's
    /// gates, for one that has just arrived and one released from the throttle's queue (T-0375).
    private void dispatchApplication(final DirectBuffer buffer, final int offset, final int length,
            final Session session, final long messageType, final int intSessionId, final String compositeKey) {
        // T-0181 (Rule NEG-3): the translator decodes with the session's dialect.
        final OeSessionDialects.Dialect dialect = dialects.forSession(session.id());
        if (dialect == null) { // T-0182: refused since the message was queued
            LOG.warn("Dropped 35={} from {}: no dialect is bound to it", msgTypeToString(messageType), compositeKey);
            return;
        }
        artioFixTranslator.dialect(dialect.plugin());
        orderEntryCore.clientSequence(inboundContext.msgSeqNum); // T-0543: in the entries of what it makes
        CompositeKey ck = session.compositeKey();
        String participantCompId = ck.remoteCompId();
        SessionRegistry.SessionInfo info = sessionRegistry.get(ck.localCompId(), participantCompId);
        int firmId = info != null ? info.firmId() : 0;
        ArtioFixTranslator.RejectionCallback rejectCallback = rejectingCallback(compositeKey, session, messageType);
        SessionRateLimitContext rateLimitCtx = rateLimitCtxByIntSessionId.get(intSessionId);
        if ((inboundContext.possDup || inboundContext.replayedRepeat) && isOrderRequest(messageType)
                && alreadyTaken(compositeKey)) {
            return;
        }
        if (rateLimitCtx != null && rateLimitCtx.releasing()) {
            markReleased(session, messageType, rateLimitCtx);
        }
        if (dispatchOrderRequest(buffer, offset, length, messageType, intSessionId, firmId, participantCompId,
                rateLimitCtx, rejectCallback)) {
            return;
        }
        if (dispatchRfqMessage(buffer, offset, length, session, messageType, intSessionId, firmId,
                participantCompId, rateLimitCtx, rejectCallback)) {
            return;
        }
        dispatchOtherMessage(buffer, offset, length, session, messageType, intSessionId, firmId, compositeKey,
                rejectCallback);
    }

    /// A NewOrderSingle, OrderCancelRequest or OrderCancelReplaceRequest, translated and dispatched
    /// to matching.
    ///
    /// @return whether the message was one of them
    private boolean dispatchOrderRequest(final DirectBuffer buffer, final int offset, final int length,
            final long messageType, final int intSessionId, final int firmId, final String participantCompId,
            final @Nullable SessionRateLimitContext rateLimitCtx,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        MatchingCommand cmd;
        if (messageType == MSG_TYPE_NEW_ORDER_SINGLE) {
            // T-0129 slice 4c2c — orderId encodes sessionId in the upper 16 bits, so that the outbound
            // `ArtioOutboundEventPoller` recovers the session from the event (T-0522: by `SessionIds`).
            long orderId = orderEntryCore.nextOrderId(intSessionId);
            cmd = artioFixTranslator.translateNewOrder(
                    buffer, offset, length, intSessionId, orderId, firmId,
                    participantCompId, /* restingOrderCount */ 0,
                    rateLimitCtx, rejectCallback);
        } else if (messageType == MSG_TYPE_ORDER_CANCEL_REQUEST) {
            cmd = artioFixTranslator.translateCancel(
                    buffer, offset, length, intSessionId, participantCompId, rateLimitCtx, rejectCallback);
        } else if (messageType == MSG_TYPE_ORDER_CANCEL_REPLACE) {
            cmd = artioFixTranslator.translateCancelReplace(
                    buffer, offset, length, intSessionId, firmId,
                    participantCompId, /* restingOrderCount */ 0,
                    rateLimitCtx, rejectCallback);
        } else {
            return false;
        }
        dispatchMatching(cmd, rejectCallback);
        return true;
    }

    /// An RFQ message (QuoteRequest, Quote, QuoteCancel, QuoteResponse, QuoteRequestReject,
    /// QuoteStatusRequest), translated and dispatched to the RFQ engine.
    ///
    /// @return whether the message was one of them
    private boolean dispatchRfqMessage(final DirectBuffer buffer, final int offset, final int length,
            final Session session, final long messageType, final int intSessionId, final int firmId,
            final String participantCompId, final @Nullable SessionRateLimitContext rateLimitCtx,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        if (messageType == MSG_TYPE_QUOTE_REQUEST) {
            RfqCommand cmd = artioFixTranslator.translateQuoteRequest(
                    buffer, offset, length, intSessionId, firmId, participantCompId, rateLimitCtx, rejectCallback);
            // T-0304: the requester's own dealer id, so that it is never invited to its RFQ.
            Integer requesterDealerId = dealerCompIdToId.get(participantCompId);
            if (cmd instanceof MutableRfqCommand request && requesterDealerId != null) {
                request.dealerId(requesterDealerId);
            }
            // T-0355: a list's line refusals go out only once its command is sent.
            artioFixTranslator.rfqLists().afterDispatch(dispatchRfq(cmd, session, "R"), rejectCallback);
        } else if (messageType == MSG_TYPE_QUOTE) {
            int quotingDealer = rfqDealerId(participantCompId, intSessionId);
            RfqCommand cmd = artioFixTranslator.translateQuote(
                    buffer, offset, length, intSessionId, quotingDealer, firmId, rateLimitCtx, rejectCallback);
            if (cmd != null) {
                quoted(quotingDealer);
            }
            dispatchRfq(cmd, session, "S");
        } else if (messageType == MSG_TYPE_QUOTE_CANCEL) {
            RfqCommand cmd = artioFixTranslator.translateQuoteCancel(
                    buffer, offset, length, intSessionId, rfqDealerId(participantCompId, intSessionId),
                    rateLimitCtx, rejectCallback);
            dispatchRfq(cmd, session, "Z");
        } else if (messageType == MSG_TYPE_QUOTE_RESPONSE) {
            // T-0357: a dealer's answer to a counter goes to the engine under its dealer id.
            RfqCommand cmd = artioFixTranslator.translateQuoteResponse(
                    buffer, offset, length, intSessionId, rfqDealerId(participantCompId, intSessionId), firmId,
                    rateLimitCtx, rejectCallback);
            dispatchRfq(cmd, session, "AJ");
        } else {
            return dispatchRfqDealerMessage(buffer, offset, length, session, messageType, intSessionId,
                    participantCompId, rejectCallback);
        }
        return true;
    }

    /// A dealer's QuoteRequestReject (its pass), or a QuoteStatusRequest, translated and dispatched
    /// to the RFQ engine.
    ///
    /// @return whether the message was one of them
    private boolean dispatchRfqDealerMessage(final DirectBuffer buffer, final int offset, final int length,
            final Session session, final long messageType, final int intSessionId, final String participantCompId,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        if (messageType == MSG_TYPE_QUOTE_REQUEST_REJECT) {
            RfqCommand cmd = artioFixTranslator.translateQuoteRequestReject(
                    buffer, offset, length, intSessionId, rfqDealerId(participantCompId, intSessionId),
                    rejectCallback);
            dispatchRfq(cmd, session, "AG");
            return true;
        }
        if (messageType == MSG_TYPE_QUOTE_STATUS_REQUEST) {
            RfqCommand cmd = artioFixTranslator.translateQuoteStatusRequest(
                    buffer, offset, length, intSessionId, rfqDealerId(participantCompId, intSessionId),
                    rejectCallback);
            dispatchRfq(cmd, session, "a");
            return true;
        }
        return false;
    }

    /// SecurityStatusRequest, OrderMassCancelRequest, OrderMassStatusRequest, SecurityListRequest and
    /// SecurityDefinitionRequest; any other application message is refused.
    private void dispatchOtherMessage(final DirectBuffer buffer, final int offset, final int length,
            final Session session, final long messageType, final int intSessionId, final int firmId,
            final String compositeKey, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        if (messageType == MSG_TYPE_SECURITY_STATUS_REQ) {
            handleSecurityStatusRequest(buffer, offset, length, compositeKey);
        } else if (messageType == MSG_TYPE_ORDER_MASS_CANCEL) {
            orderEntryCore.massCancel(artioFixTranslator.translateMassCancelRequest(buffer, offset, length,
                    inboundContext.clOrdId), new OrderEntryOrigin(intSessionId, firmId,
                    session.compositeKey().remoteCompId(), new ArtioSessionSink(session, oeSender)),
                    rejectCallback);
        } else if (messageType == MSG_TYPE_ORDER_MASS_STATUS) {
            queries.massStatus(buffer, offset, length, intSessionId, session);
        } else if (messageType == MSG_TYPE_USER_REQUEST && throttleExtension != null && throttleExtension
                .userRequest(session, rateLimitCtxByIntSessionId.get(intSessionId), buffer, offset, length)) {
            LOG.debug("UserRequest answered on {} (throttle extension)", compositeKey); // T-0376, Rule TX-3
        } else if ((messageType == MSG_TYPE_SECURITY_LIST_REQ || messageType == MSG_TYPE_SECURITY_DEFINITION_REQ)
                && instrumentDiscovery != null) {
            queries.instrumentDiscovery(instrumentDiscovery, messageType, buffer, offset, length, session);
        } else {
            // T-0261: an application message the venue does not handle is refused, as FIX asks
            // (BusinessMessageReject, BusinessRejectReason 3), not passed over in silence.
            final String msgTypeStr = msgTypeToString(messageType);
            LOG.warn("Unsupported MsgType={} on session {}: rejected (35=j)", msgTypeStr, compositeKey);
            rejects.sendBusinessMessageReject(session, msgTypeStr, "Unsupported message type");
        }
    }

    /// T-0456: the last inbound message taken on each order-entry session.
    ///
    /// @return the record, kept for the library's next hand-over of a session
    public ReceivedSequenceNumbers receivedSequenceNumbers() {
        return receivedSequenceNumbers;
    }

    /// T-0456: the order-entry engine has announced a session to the library: during the hold after
    /// a stall, it took the session back, so what was held for it is dropped ([LibraryStallHold]).
    ///
    /// @param sessionId the session's id
    public void sessionAnnounced(final long sessionId) {
        stallHold.takenBack(sessionId);
        // T-0469: the engine announces a session the library holds only once it has taken it back.
        if (compositeKeyByArtioId.containsKey(sessionId)) {
            takeoverGate.takenBack(sessionId, System.nanoTime());
        }
    }

    /// T-0469: the order-entry engine has handed a session to the library, which has registered it:
    /// what the venue sends on it goes ([LibraryTakeoverGate]).
    ///
    /// @param sessionId the session's id
    public void sessionHandedBack(final long sessionId) {
        takeoverGate.handedBack(sessionId);
    }

    /// T-0469: the order-entry engine has answered that it does not know a session the library asked
    /// for (its client disconnected meanwhile): what the venue sends on it no longer waits for it.
    ///
    /// @param sessionId the session's id
    public void sessionNotHandedBack(final long sessionId) {
        takeoverGate.released(sessionId);
    }

    /// T-0469: what the venue's sends on the order-entry sessions wait for, gated by the library's
    /// configuration (`SessionOutboundWriter.gate`).
    ///
    /// @return the gate
    public LibraryTakeoverGate takeoverGate() {
        return takeoverGate;
    }

    /// T-0469: the object registered now for a session: Artio hands a session the engine took back
    /// to the library as a new object. The same one when none is registered, or the one registered is
    /// another library's (drop copy's session ids overlap order entry's).
    Session heldSession(final Session session) {
        String key = compositeKeyByArtioId.get(session.id());
        Session held = key == null ? null : sessionByCompositeKey.get(key);
        return held != null && SessionOutboundWriter.sameLibrary(held, session) ? held : session;
    }

    /// T-0375 (Feature 027): one duty cycle of the message-rate throttle, run by the order-entry
    /// library's poller after each poll: queued messages are released or expire, and the venue's
    /// logouts asked from other threads are made.
    ///
    /// @return the work done
    public int throttleDutyCycle() {
        int work = stallDutyCycle(System.nanoTime(), RealTime.millis());
        ArtioThrottle t = throttle;
        return t != null ? work + t.dutyCycle() : work;
    }

    /// T-0456: the hold's part of the duty cycle: once a hold after a stall has passed, what it held
    /// is taken or dropped ([LibraryStallHold]).
    ///
    /// @param nowNanos the monotonic time
    /// @param nowEpochMs the wall-clock time (the engine's clock for its library timeout; the
    ///        monotonic one stops while the host sleeps)
    /// @return the messages taken or dropped
    int stallDutyCycle(final long nowNanos, final long nowEpochMs) {
        int work = stallHold.dutyCycle(nowNanos, nowEpochMs, this::takeHeld);
        takeoverGate.dutyCycle(nowNanos, nowEpochMs, stallHold.holding());
        return work;
    }

    /// T-0456: takes a message held after a stall, the engine having kept the session.
    private void takeHeld(final LibraryStallHold.Held message) {
        DirectBuffer buffer = message.buffer();
        // The order-entry library's: only its messages are held.
        onApplicationMessage(buffer, 0, buffer.capacity(), message.session(), message.sequenceIndex(),
                message.messageType(), null, true);
        int msgSeqNum = ReceivedSequenceNumbers.msgSeqNum(buffer, 0, buffer.capacity());
        if (message.pastAGap()) {
            receivedSequenceNumbers.receivedPastAGap(message.libraryId(), message.session().id(),
                    message.sequenceIndex(), msgSeqNum);
        } else {
            receivedSequenceNumbers.received(message.libraryId(), message.session().id(), message.sequenceIndex(),
                    msgSeqNum);
        }
    }

    /// A FIX session's side of the throttle ([ArtioThrottle]): it processes released messages and
    /// sends the throttle's replies, on the library's poller thread.
    private final class FixThrottleHost implements ThrottleHost {
        private final Session session;
        private final int intSessionId;

        FixThrottleHost(final Session sessionArg, final int intSessionIdArg) {
            this.session = sessionArg;
            this.intSessionId = intSessionIdArg;
        }

        @Override
        public boolean sendable() {
            // T-0469: the throttle's answers are sent on the poller, which cannot wait for the gate.
            return !stallHold.holding() && !takeoverGate.isTaken(session.id(), System.nanoTime());
        }

        @Override
        public void process(final QueuedRequest request) {
            final DirectBuffer buffer = request.buffer();
            final int offset = request.offset();
            final int length = request.length();
            final long messageType = request.messageType();
            String compositeKey = compositeKeyByArtioId.get(session.id());
            if (compositeKey == null) {
                return;
            }
            scan(request);
            try {
                dispatchApplication(buffer, offset, length, session, messageType, intSessionId, compositeKey);
            } catch (final RuntimeException e) {
                LOG.error("Released message failed on session {} msgType={}", compositeKey,
                        msgTypeToString(messageType), e);
            }
        }

        @Override
        public void reject(final QueuedRequest request, final String text) {
            final long messageType = request.messageType();
            scan(request);
            String msgType = msgTypeToString(messageType);
            LOG.warn("Rate limit: {} 35={} id={} rejected: {}", binding.keyText(session), msgType, refId(messageType),
                    text);
            // Feature 042: the order-entry types' rejects are the core's, as on FIXP
            CompositeKey ck = session.compositeKey();
            SessionRegistry.SessionInfo info = sessionRegistry.get(ck.localCompId(), ck.remoteCompId());
            OrderEntryOrigin origin = new OrderEntryOrigin(intSessionId, info != null ? info.firmId() : 0,
                    ck.remoteCompId(), new ArtioSessionSink(session, oeSender));
            RejectSink rejectSink = rejectingCallback(binding.keyText(session), session, messageType);
            if (messageType == MSG_TYPE_ORDER_MASS_CANCEL) {
                ThrottledMassCancel.reject(dialects.forSession(session.id()), request, inboundContext.clOrdId,
                        orderEntryCore, origin, rejectSink, text);
            } else if (orderEntryCore.rejectThrottled(messageType, inboundContext.clOrdId, inboundContext.origClOrdId,
                    (char) 0, origin, rejectSink, text) == OrderEntryCore.ThrottledReject.NONE) {
                MutableOeRejectView reject = new MutableOeRejectView();
                reject.set(msgType, BUSINESS_REJECT_APPLICATION_NOT_AVAILABLE, refId(messageType), text);
                oeSender.sendBusinessReject(session, reject);
            }
        }

        @Override
        public void reject(final QueuedRequest request, final String text, final int extensionReason) {
            SessionRateLimitContext ctx = rateLimitCtxByIntSessionId.get(intSessionId);
            FixThrottleExtension ext = throttleExtension;
            if (ctx == null || ctx.extension() == null || ext == null) {
                reject(request, text);
                return;
            }
            scan(request); // T-0376 (Rule TX-6): a BusinessMessageReject for every type, 380 = 8, 9 or 10
            long type = request.messageType();
            // 10 for a message that carried ThrottleInst=0, whatever rejected it, unless it disconnects (9)
            int reason = extensionReason == REJECT_THROTTLE_LIMIT_EXCEEDED
                    && (type == MSG_TYPE_NEW_ORDER_SINGLE || type == MSG_TYPE_ORDER_CANCEL_REPLACE)
                    && inboundContext.throttleInst == SessionRateLimitContext.THROTTLE_INST_REJECT
                    ? REJECT_THROTTLED_ON_REQUEST : extensionReason;
            String msgType = msgTypeToString(type);
            LOG.warn("Rate limit: {} 35={} id={} rejected (380={}): {}", binding.keyText(session), msgType,
                    refId(type), reason, text);
            ext.reject(session, msgType, refId(type), inboundContext.msgSeqNum, reason, text);
        }

        @Override
        public void limitsChanged() {
            SessionRateLimitContext ctx = rateLimitCtxByIntSessionId.get(intSessionId);
            if (ctx != null && throttleExtension != null) {
                throttleExtension.limitsChanged(session, ctx);
            }
        }

        @Override
        public void dropped(final QueuedRequest request) {
            scan(request);
            LOG.warn("Rate limit: {} 35={} id={} dropped without reply", binding.keyText(session),
                    msgTypeToString(request.messageType()), refId(request.messageType()));
        }

        @Override
        public void warn(final String text) {
            SessionRateLimitContext ctx = rateLimitCtxByIntSessionId.get(intSessionId);
            if (ctx != null && throttleExtension != null && throttleExtension.warn(session, ctx, text)) {
                return; // T-0376 (Rule TX-7)
            }
            oeSender.sendEncoded(session, ArtioKillSwitchNotifier.buildMessage(TRAD_SES_STATUS_RATE_WARNING,
                    text));
        }

        @Override
        public long logout(final String text) {
            return SessionOutboundWriter.logoutAndDisconnect(session, text);
        }

        private void scan(final QueuedRequest request) {
            inboundContext.reset();
            inboundContext.expectedSender = session.compositeKey().remoteCompId();
            try {
                inboundContext.scan(inboundContextParser, request.buffer(), request.offset(), request.length(),
                        request.messageType());
            } catch (final RuntimeException e) {
                LOG.debug("Inbound context scan failed on session {}", binding.keyText(session), e);
            }
        }

        /// The message's id a throttle reject names: `ClOrdID` (or `QuoteRespID`), `QuoteReqID`
        /// for a `QuoteRequest`, `QuoteID` for a `Quote` or `QuoteCancel`.
        private String refId(final long messageType) {
            String id = messageType == MSG_TYPE_QUOTE_REQUEST ? inboundContext.quoteReqId
                    : messageType == MSG_TYPE_QUOTE || messageType == MSG_TYPE_QUOTE_CANCEL ? inboundContext.quoteId
                    : inboundContext.clOrdId;
            return id != null ? id : "";
        }
    }

    // --- private helpers ---

    private static boolean isOrderRequest(final long messageType) {
        return messageType == MSG_TYPE_NEW_ORDER_SINGLE || messageType == MSG_TYPE_ORDER_CANCEL_REQUEST
                || messageType == MSG_TYPE_ORDER_CANCEL_REPLACE;
    }

    /// An order request sent again (`PossDupFlag=Y`) whose `ClOrdID` this session layer knows is not
    /// taken twice. T-0456: so is one the engine replays as it hands the session over, at or below
    /// the highest message taken: the replay may start before requests already taken.
    ///
    /// @return whether the request was dealt with (and must not be dispatched)
    private boolean alreadyTaken(final String compositeKey) {
        final String clOrdId = inboundContext.clOrdId;
        if (clOrdId == null || !orderContextStore.isClOrdIdUsed(clOrdId)) {
            return false;
        }
        LOG.info("Resent or replayed request ClOrdID={} on {} was already taken: not applied again", clOrdId,
                compositeKey);
        return true;
    }

    /// T-0150 — dispatch with backpressure semantics: on a full shard
    /// queue the failure handler rolls back session-side state and sends
    /// the client-visible reject (ER ExecType=8 for orders,
    /// OrderCancelReject for cancel/replace). Never a silent drop.
    ///
    /// @return true if every target shard accepted the command
    private boolean dispatchMatching(final @Nullable MatchingCommand cmd,
            final @Nullable RejectSink rejectCallback) {
        if (cmd == null) {
            return true;
        }
        // T-0131 — stamp the venue-monotonic participantId before dispatch
        // so the matching layer's `sessionOrders` index uses the same key
        // for both NEW_ORDER insertion and CoD/kill-switch driven removal.
        // No-op when the allocator is absent (Topology A) or the cmd has
        // no associated session (defensive).
        if (participantIdAllocator != null && cmd instanceof ParticipantIdWriter w) {
            Integer participantId = participantIdByIntSessionId.get(cmd.sessionId());
            if (participantId != null) {
                w.setParticipantId(participantId);
            }
        }
        // T-0520: a new order's command goes with its client block.
        if (!artioFixTranslator.blocks().dispatch(sessionDispatcher, cmd)) {
            dispatchFailureHandler.onDispatchFailure(cmd, rejectCallback);
            return false;
        }
        return true;
    }

    /// The configured `TotalAffectedOrders` semantics (T-0041), by which the outbound poller decides
    /// whether to count each order's confirmation.
    MassCancelTotalAffectedSemantics massCancelSemantics() {
        return orderEntryCore.massCancelSemantics();
    }

    /// Sets the answer to a mass cancel that names no known instrument (T-0487), `REJECT` unless set.
    ///
    /// @param answer the answer
    public void setMassCancelUnknownInstrument(final MassCancelUnknownInstrument answer) {
        orderEntryCore.massCancelUnknownInstrument(answer);
    }

    /// T-0041: records one order's cancel under `CONFIRMED`. Called by [ArtioOutboundEventPoller] after
    /// the order's own ExecutionReport has been given to its session's sink.
    ///
    /// @param orderId the cancelled order
    void recordMassCancelConfirmation(final long orderId) {
        orderEntryCore.recordMassCancelConfirmation(orderId);
    }

    /// Decodes the inbound `SecurityStatusRequest (35=e)` bytes and hands
    /// the populated decoder to the registered handler. No-op if no
    /// handler has been wired (slice-3 install pattern).
    private void handleSecurityStatusRequest(final DirectBuffer buffer, final int offset,
                                              final int length, final String compositeKey) {
        ArtioSecurityStatusRequestHandler handler = securityStatusRequestHandler;
        if (handler == null) {
            LOG.debug("35=e received but no handler wired: {}", compositeKey);
            return;
        }
        try {
            securityStatusRequestDecoder.reset();
            securityStatusRequestDecoder.decode(new MutableAsciiBuffer(buffer), offset, length);
            handler.onSecurityStatusRequest(securityStatusRequestDecoder, compositeKey);
        } catch (final RuntimeException e) {
            LOG.warn("Failed to decode 35=e on session {}", compositeKey, e);
        }
    }

    /// T-0303: tells the RFQ engine a session went down (7) or logged on (8); T-0363: of which participant.
    ///
    /// @return whether the engine's queue took the command
    private boolean sendRfqSessionCommand(final int type, final int intSessionId, final int dealerId,
                                          final int side, final String compId) {
        // The RFQ transport is absent when RFQ is disabled (market.rfq.enabled false).
        final @Nullable Transport<RfqCommand, RfqEvent> transport = rfqTransport;
        if (transport == null) {
            return false;
        }
        MutableRfqCommand cmd = new MutableRfqCommand();
        cmd.commandType(type).sessionId(intSessionId).dealerId(dealerId).side(side)
                .participantId(artioFixTranslator.rfqIds().participantId(compId));
        boolean sent = transport.send(cmd);
        if (!sent) {
            LOG.error("RFQ session command dropped (queue full): type={} sessionId={} dealerId={}",
                    type, intSessionId, dealerId);
        }
        return sent;
    }

    /// Sends an RFQ command to the engine; a full queue is answered "venue busy".
    ///
    /// @return whether the command was sent (`false` for none, or a full queue)
    private boolean dispatchRfq(final @Nullable RfqCommand cmd,
            final Session session, final String msgTypeStr) {
        if (cmd == null) {
            return false;
        }
        if (!rfqTransport.send(cmd)) {
            // T-0150: deterministic client-visible outcome — 35=j
            // BusinessMessageReject referencing the inbound MsgType.
            LOG.error("RFQ dispatch FAILED (queue full): msgType={} sessionId={}",
                    msgTypeStr, cmd.sessionId());
            rejects.sendBusinessMessageReject(session, msgTypeStr,
                    MatchingDispatchFailureHandler.VENUE_BUSY_TEXT);
            return false;
        }
        return true;
    }

    /// T-0129 slice 4c2d — RejectionCallback that builds + sends a proper
    /// `ExecutionReport (35=8) ExecType=8 (Rejected)` for order rejects and
    /// `OrderCancelReject (35=9)` for cancel rejects. Echoes the inbound
    /// `ClOrdID`/`OrigClOrdID`/`Symbol`/`Side` snapshotted by
    /// [InboundOrderContext] so tests can correlate the reject by ClOrdID.
    ///
    /// Mirrors the QFJ-side `SessionHandler.sendExecutionReportReject`
    /// + `sendOrderCancelReject` shape.
    private ArtioFixTranslator.RejectionCallback rejectingCallback(
            final String compositeKey, final Session session, final long messageType) {
        return new SessionRejectionCallback(rejects, oeSender, inboundContext, compositeKey, session, messageType);
    }

    /// T-0304: the dealer has quoted.
    /// @param dealerId the dealer's id
    void quoted(final int dealerId) {
        quotingDealers.add(dealerId);
    }

    /// T-0301: the id the RFQ engine knows a dealer by: its dealer id, under which it is invited and
    /// its reports are routed, else its session id. T-0304: every session whose RFQ role may quote
    /// has a dealer id, assigned at its first logon if no dealer list named it at start-up.
    private int rfqDealerId(final String participantCompId, final int intSessionId) {
        Integer dealerId = dealerCompIdToId.get(participantCompId);
        return dealerId != null ? dealerId : intSessionId;
    }

    /// T-0219 — Supplies the exposure tracker hook, so a cancel/replace that cannot be queued
    /// for matching also gives back the exposure its pre-trade check added. Wired after
    /// construction by the composition root.
    ///
    /// @param exposureReleaseHandler the exposure release handler, or `null` if none is tracked
    public void setExposureReleaseHandler(final @Nullable ExposureReleaseHandler exposureReleaseHandler) {
        this.dispatchFailureHandler =
                new MatchingDispatchFailureHandler(this.orderContextStore, exposureReleaseHandler);
    }

    /// Allocates a new venue-internal intSessionId, skipping any in
    /// the active map or held by pending CancelAll.
    int allocateSessionId() {
        while (true) {
            int local = sessionIdCounter.getAndIncrement() & 0xFFFF;
            if (local == 0) {
                continue;
            }
            // T-0522 (ADR 057, section 2): on a matching cluster the session carries the producer.
            int candidate = sessionIds.session(local);
            if (sessionByIntId.containsKey(candidate) || otherProtocolSessionIds.contains(candidate)) {
                continue;
            }
            if (pendingCancelAllRegistry.containsSessionId(candidate)) {
                continue;
            }
            return candidate;
        }
    }

    /// Builds the string projection `"<BeginString>:SENDER->TARGET"` from
    /// an Artio session's CompositeKey. Matches the F-037 SBE control
    /// plane convention (T-0122) so [ArtioSecurityStatusBroadcaster] and
    /// the membership-service entitlements string-key consumers work
    /// unchanged. T-0181 (Rule NEG-6): the `BeginString` is the session's,
    /// which the dialect binding makes its dialect's.
    ///
    /// @param session the Artio session whose CompositeKey is projected
    /// @return the string projection, `"FIX.4.4:SENDER->TARGET"` for a FIX 4.4 session
    public static String compositeKey(final Session session) {
        CompositeKey ck = session.compositeKey();
        return OeSessionBinding.keyText(session.beginString(), ck.localCompId(), ck.remoteCompId());
    }

    /// T-0261: whether `messageType` is a FIX session-level message (Heartbeat, TestRequest,
    /// ResendRequest, Reject, SequenceReset, Logout, Logon), which Artio handles.
    ///
    /// @param messageType Artio's packed message type
    /// @return `true` for a session-level message
    static boolean isSessionLevel(final long messageType) {
        return messageType == MSG_TYPE_HEARTBEAT || messageType == MSG_TYPE_TEST_REQUEST
                || messageType == MSG_TYPE_RESEND_REQUEST || messageType == MSG_TYPE_SESSION_REJECT
                || messageType == MSG_TYPE_SEQUENCE_RESET || messageType == MSG_TYPE_LOGOUT
                || messageType == MSG_TYPE_LOGON;
    }

    /// Reconstructs the FIX `MsgType` string from the long-encoded form
    /// Artio passes through: single-byte types (`'D'`) round-trip via the
    /// low byte, two-byte types (`'AF'` = `'A' | ('F' << 8)`) via both.
    static String msgTypeToString(final long messageType) {
        char first = (char) (messageType & 0xFF);
        if (messageType <= 0xFFL) {
            return String.valueOf(first);
        }
        char second = (char) ((messageType >> 8) & 0xFF);
        return new String(new char[] { first, second });
    }

    /// ADR 045: how many clients the engine has disconnected for not reading their reports
    /// (`market.artio.engine.slow-consumer.*`).
    ///
    /// @return the count
    public static long slowConsumerDisconnects() {
        return SLOW_CONSUMER_DISCONNECTS.get();
    }
}
