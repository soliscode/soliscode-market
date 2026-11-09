package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.ParticipantIdWriter;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelReportEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.market.session.artiogen.decoder.OrderMassStatusRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityDefinitionRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityListRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityStatusRequestDecoder;
import com.soliscode.market.session.features.SessionMsgTypeFeatureMap;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.MutableOeRejectView;
import com.soliscode.market.session.fixoe.OeOutboundSender;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.MessageStatus;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.AsciiBuffer;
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
    private static final int BUSINESS_REJECT_UNSUPPORTED_MESSAGE_TYPE = 3;
    private static final int BUSINESS_REJECT_CONDITIONALLY_REQUIRED_FIELD_MISSING = 5;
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
    private final ArtioExecutionReportBuilder execReportBuilder;
    private final PendingCancelAllRegistry pendingCancelAllRegistry;
    /// T-0303 (Feature 011 Rule DC-3): dealers whose RFQ quotes are being withdrawn.
    private volatile RfqLogonGate rfqLogonGate = new RfqLogonGate();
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

    // --- T-0041 mass-cancel TotalAffectedOrders semantics ---
    private final MassCancelTotalAffectedSemantics massCancelSemantics;
    private final int massCancelConfirmationTimeoutSeconds;
    private final @Nullable ScheduledExecutorService massCancelTimeoutExecutor;
    /// In-flight `CONFIRMED` mass-cancels awaiting per-order ER=4
    /// confirmations. Registered on the inbound (library) thread,
    /// drained from the outbound poller thread + timeout scheduler.
    private final PendingMassCancelRegistry pendingMassCancelRegistry =
            new PendingMassCancelRegistry();
    /// ClOrdID of an in-flight mass-cancel → the requester's intSessionId,
    /// so the deferred 35=r can resolve its session at emit time (the
    /// shared registry does not carry the session).
    private final ConcurrentHashMap<String, Integer> massCancelRequesterSessionId =
            new ConcurrentHashMap<>();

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

    // --- Lifecycle gates ---

    private final AtomicBoolean recoveryComplete;
    private volatile boolean quiescenceWaiting;
    /// T-0236 (F-009 Rule P-20): while this holds, good-till-date orders that were overdue at
    /// recovery are still being expired, and logons are refused.
    private volatile BooleanSupplier overdueExpiryPending = () -> false;

    // --- Per-session state ---

    /// Venue-internal monotonic int id; rolls over at 0xFFFF.
    private final AtomicInteger sessionIdCounter = new AtomicInteger(1);

    /// Long Artio Session.id() → string projection ("FIX.4.4:SENDER->TARGET").
    private final ConcurrentHashMap<Long, String> compositeKeyByArtioId = new ConcurrentHashMap<>();

    /// String projection → live Session reference.
    private final ConcurrentHashMap<String, Session> sessionByCompositeKey = new ConcurrentHashMap<>();

    /// String projection → venue-internal intSessionId.
    private final ConcurrentHashMap<String, Integer> intSessionIdByCompositeKey = new ConcurrentHashMap<>();

    /// Reverse map for RFQ + admin lookups.
    private final ConcurrentHashMap<Integer, Session> sessionByIntId = new ConcurrentHashMap<>();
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
    private final SecurityListRequestDecoder securityListRequestDecoder = new SecurityListRequestDecoder();
    private final SecurityDefinitionRequestDecoder securityDefinitionRequestDecoder =
            new SecurityDefinitionRequestDecoder();

    /// Reusable decoder for inbound `OrderMassStatusRequest (35=AF)`.
    private final OrderMassStatusRequestDecoder massStatusRequestDecoder = new OrderMassStatusRequestDecoder();

    /// Reusable inbound-tag scanner — extracts ClOrdID / OrigClOrdID /
    /// Symbol / Side from inbound order messages so the rejection callback
    /// can echo them on the reject ER. Single-threaded (library poll thread).
    private final InboundOrderContext inboundContext = new InboundOrderContext();
    /// T-0269: a spare that took over: the replaced process's orders it has no context for.
    private volatile @Nullable OrphanOrders orphans;
    /// T-0269: sets a resumed session's sequence numbers when it is acquired, before its Logon is
    /// answered (a spare's sessions continue the replaced process's numbers).
    private volatile Consumer<Session> resumption = session -> { };
    /// T-0237: the sessions held offline, and the daily sequence resets; none until wired.
    private volatile @Nullable OfflineSessions offlineSessions;
    private volatile SequenceResets sequenceResets = new SequenceResets();
    private final OtfParser inboundContextParser = new OtfParser(inboundContext, new LongDictionary());

    /// F-040: encodes (through the order-entry dialect plugin), frames and sends the
    /// ExecutionReport / OrderCancelReject / BusinessMessageReject messages this class emits.
    private final OeOutboundSender oeSender;

    /// Reusable view for the order-status reports of a mass status request (library poll thread).
    private final MutableOeExecReportView statusReportView = new MutableOeExecReportView();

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
    /// @param topologyA                      `true` for Topology A (recovery is always complete)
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
            final boolean topologyA,
            final Map<String, Integer> dealerCompIdToIdArg,
            final MassCancelTotalAffectedSemantics massCancelSemanticsArg,
            final int massCancelConfirmationTimeoutSecondsArg,
            final @Nullable ScheduledExecutorService massCancelTimeoutExecutorArg,
            final @Nullable ParticipantIdAllocator participantIdAllocatorArg,
            final OeOutboundSender oeSenderArg) {
        this.oeSender = oeSenderArg;
        this.sessionRegistry = sessionRegistryArg;
        this.instrumentService = instrumentServiceArg;
        this.orderContextStore = orderContextStoreArg;
        this.dispatchFailureHandler = new MatchingDispatchFailureHandler(this.orderContextStore);
        this.sessionDispatcher = sessionDispatcherArg;
        this.rfqTransport = rfqTransportArg;
        this.dropCopyDispatcher = dropCopyDispatcherArg;
        this.cancelOnDisconnectHandler = cancelOnDisconnectHandlerArg;
        this.artioFixTranslator = artioFixTranslatorArg;
        this.execReportBuilder = execReportBuilderArg;
        this.pendingCancelAllRegistry = pendingCancelAllRegistryArg;
        this.orderIdSource = new OrderIdSource(orderIdAllocatorArg);
        this.featureSet = featureSetArg;
        this.perSessionTransports = perSessionTransportsArg;
        this.defaultTransport = defaultTransportArg;
        this.rateLimitContextFactory = rateLimitContextFactoryArg;
        this.dealerCompIdToId = dealerCompIdToIdArg;
        this.recoveryComplete = new AtomicBoolean(topologyA);
        this.massCancelSemantics = massCancelSemanticsArg;
        this.massCancelConfirmationTimeoutSeconds = massCancelConfirmationTimeoutSecondsArg;
        this.massCancelTimeoutExecutor = massCancelTimeoutExecutorArg;
        this.participantIdAllocator = participantIdAllocatorArg;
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
        return recoveryComplete.get();
    }

    /// T-0269 (ADR 043): a spare taking over: the replaced process's orders it has no context for,
    /// taken from their participants' resends.
    ///
    /// @param orphansArg the kept orders
    public void setOrphanOrders(final OrphanOrders orphansArg) {
        this.orphans = orphansArg;
    }

    /// T-0269 (ADR 043): what sets the sequence numbers of each session acquired, before its Logon
    /// is answered: a spare continues the numbers of the process it replaced.
    ///
    /// @param resumptionArg the hook
    public void setSessionResumption(final Consumer<Session> resumptionArg) {
        this.resumption = resumptionArg;
    }

    /// T-0269 (ADR 043): registers a session a spare takes over while its participant is not
    /// connected (an offline Artio session): the participant's reports are routed to it, and Artio
    /// keeps them for the participant's resend request. The logon gates do not apply: they are for
    /// the participant's own logon, which re-registers the session.
    ///
    /// @param session the offline session
    public void registerTakenOverSession(final Session session) {
        registerSession(session, false);
    }

    /// Sets the recovery-complete flag. Called by event-log catch-up
    /// in Topology B/C.
    public void setRecoveryComplete() {
        recoveryComplete.set(true);
        LOG.info("Recovery complete — accepting new logons");
    }

    /// T-0236 (F-009 Rule P-20): sets the condition under which logons are refused because
    /// good-till-date orders that were overdue at recovery have not been expired yet. Set before
    /// [#setRecoveryComplete], so that there is no moment at which a logon is taken while such
    /// an order is still open.
    ///
    /// @param pending `true` while logons must be held
    public void setOverdueExpiryHold(final BooleanSupplier pending) {
        this.overdueExpiryPending = pending;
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
        LOG.info("orderId counter raised above {} (producer epoch)", floor);
    }

    /// Enables / disables the quiescence gate that blocks new logons
    /// during a planned handoff.
    ///
    /// @param waiting `true` to refuse new logons
    public void setQuiescenceWaiting(final boolean waiting) {
        this.quiescenceWaiting = waiting;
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
        return sessionByCompositeKey.containsKey(
                "FIX.4.4:" + senderCompId + "->" + targetCompId);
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
        String compositeKey = "FIX.4.4:" + senderCompId + "->" + targetCompId;
        Session session = sessionByCompositeKey.get(compositeKey);
        if (session == null) {
            return false;
        }
        markDisplacement(compositeKey);
        // T-0303: a removed session is not coming back: its RFQ quotes are withdrawn, unlike on a
        // re-logon displacement.
        removedSessions.add(compositeKey);
        LOG.info("Disconnecting session {} reason='{}'", compositeKey, reason);
        SessionOutboundWriter.logoutAndDisconnect(session);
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
        // T-0129 slice 4c2c — session-registration logic moved here from
        // onSessionStart. Artio's `onSessionStart` is the sequence-reset
        // callback (invoked when a client resets via Logon while still
        // connected); `onSessionAcquired` is the post-logon, pre-message
        // entry point — the actual analog of QFJ's `onLogon`.
        LOG.debug("onSessionAcquired: id={} {}", session.id(), compositeKey(session));
        resumption.accept(session);
        // T-0237: a session held offline for its participant's reports is not a logon. A session a
        // spare takes over offline (T-0269) is registered, as before: its logon finds it registered.
        final OfflineSessions offline = offlineSessions;
        if (offline != null && offline.onAcquired(session)) {
            return this;
        }
        final boolean logon = session.state() != SessionState.DISCONNECTED;
        if (offline != null && logon) {
            sequenceResets.loggedOn(session.compositeKey().remoteCompId());
        }
        registerSession(session);
        // The held session is released only once the logon is registered: a report routed
        // meanwhile finds the participant's session in one or the other (the same object, reattached).
        if (offline != null && logon) {
            offline.onLoggedOn(session);
        }
        return this;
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

    /// T-0303: the RFQ logon gate shared with the RFQ response poller (Feature 011 Rule DC-3).
    ///
    /// @param gate the gate
    public void setRfqLogonGate(final RfqLogonGate gate) {
        this.rfqLogonGate = gate;
    }

    /// T-0237: the order-entry sessions logged on.
    ///
    /// @return the sessions
    public Collection<Session> loggedOnSessions() {
        return List.copyOf(sessionByCompositeKey.values());
    }

    /// T-0237: holds the session of a participant who has disconnected, unless the venue is
    /// stopping or the participant is logged on again on another connection.
    private void holdOffline(final Session session, final DisconnectReason reason) {
        final OfflineSessions offline = offlineSessions;
        if (offline == null || reason == DisconnectReason.ENGINE_SHUTDOWN
                || reason == DisconnectReason.LIBRARY_DISCONNECT
                || sessionByParticipantCompId.containsKey(session.compositeKey().remoteCompId())) {
            return;
        }
        offline.hold(session.id());
    }

    /// Per-session registration shared between `onSessionAcquired` (initial
    /// logon) and `onSessionStart` (sequence-reset while connected). Idempotent
    /// for the same composite key.
    private void registerSession(final Session session) {
        registerSession(session, true);
    }

    @SuppressWarnings("ReferenceEquality") // Artio Sessions by identity: a re-logon brings a new one for the key
    private void registerSession(final Session session, final boolean gates) {
        String compositeKey = compositeKey(session);
        CompositeKey ck = session.compositeKey();
        String senderCompId = ck.localCompId();
        String targetCompId = ck.remoteCompId();

        // T-0129 slice 4c1 / T-0155 — displacement detection (moved here
        // from the SessionExistsHandler, which no longer bridges acquisition
        // under SOLE_LIBRARY mode). A re-logon for a composite key that
        // already has a DIFFERENT live session means the old connection is
        // being displaced: mark it so its impending onDisconnect skips
        // cancel-on-disconnect (parity with QFJ ForceLogoutIoFilter).
        // T-0342: not when the session it replaces was registered while its participant was away (a
        // takeover, T-0269): no connection of the participant's is being displaced, and its next
        // disconnect cancels and withdraws as usual (Feature 011 Rule DC-2).
        Session existing = sessionFor(compositeKey);
        if (existing != null && existing != session && !registeredAway.contains(compositeKey)) {
            markDisplacement(compositeKey);
            LOG.info("Session displaced by re-logon: {}", compositeKey);
        }
        // T-0148 / ADR-020: maintain the restart-stable participant lookup.
        sessionByParticipantCompId.put(targetCompId, session);

        SessionRegistry.SessionInfo info = sessionRegistry.get(senderCompId, targetCompId);
        if (info == null) {
            LOG.warn("Unknown participant on logon: {}", compositeKey);
            return;
        }

        // Drop-copy sessions live on a separate Artio engine whose
        // session.id() space overlaps order-entry's. Classify by composite
        // key and handle them BEFORE the order-entry session.id() dedup below
        // — an id collision with a live OE session would otherwise silently
        // skip DC registration (T-0129 slice 4c2m). No dedup is needed here:
        // the dispatcher rebinds the subscription on reconnect (preserving its
        // buffered queue). The logon gates still apply.
        if (info.sessionType() == SessionRegistry.SessionType.DROP_COPY) {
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
            return;
        }

        // Order-entry: skip re-registration on the sequence-reset re-fire
        // (onSessionStart fires after onSessionAcquired had already registered).
        if (compositeKeyByArtioId.containsKey(session.id())) {
            // T-0269: a session taken over offline, now its participant's logon: the same session,
            // perhaps as a new object.
            Session registered = sessionByCompositeKey.get(compositeKey);
            Integer intId = intSessionIdByCompositeKey.get(compositeKey);
            Integer takenOverDealer = dealerCompIdToId.get(targetCompId);
            if (registered != null && registered != session && intId != null) {
                sessionByCompositeKey.put(compositeKey, session);
                sessionByIntId.put(intId, session);
                if (takenOverDealer != null) {
                    sessionByIntId.put(takenOverDealer, session);
                }
                LOG.info("Session taken over offline is logged on: {}", compositeKey);
            }
            // T-0303: a dealer's session registered while it was away (Artio reattaches the same
            // object, or hands a new one): at its logon it is invited again, once.
            boolean awayNowBack = session.state() != SessionState.DISCONNECTED
                    && registeredAway.remove(compositeKey);
            if (awayNowBack && takenOverDealer != null && intId != null) {
                sendRfqSessionCommand(8 /* SESSION_UP */, intId, takenOverDealer, 0, targetCompId);
            }
            return;
        }
        if (gates && rejectLogonGate(session, compositeKey, senderCompId, targetCompId)) {
            return;
        }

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
        if (rateLimitContextFactory != null) {
            rateLimitCtxByIntSessionId.put(intSessionId,
                    rateLimitContextFactory.create(intSessionId, info.firmId()));
        }

        // Dealer routing (RFQ). T-0304: every session that may quote has a dealer id, so that a dealer
        // list changed at runtime can invite it; a requester-only session is never invited.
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

        LOG.info("Session logged on: {} intSessionId={}", compositeKey, intSessionId);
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
        if (!recoveryComplete.get()) {
            LOG.warn("Rejecting logon — recovery not complete: {}", compositeKey);
            SessionOutboundWriter.logoutAndDisconnect(session);
            return true;
        }
        if (overdueExpiryPending.getAsBoolean()) {
            LOG.warn("Rejecting logon — overdue good-till-date orders are being expired: {}", compositeKey);
            SessionOutboundWriter.logoutAndDisconnect(session);
            return true;
        }
        if (quiescenceWaiting) {
            LOG.warn("Rejecting logon — planned maintenance: {}", compositeKey);
            SessionOutboundWriter.logoutAndDisconnect(session);
            return true;
        }
        if (pendingCancelAllRegistry.contains(senderCompId, targetCompId)) {
            LOG.warn("Rejecting logon — pending CancelAll: {}", compositeKey);
            SessionOutboundWriter.logoutAndDisconnect(session);
            return true;
        }
        // T-0303 (Feature 011 Rule DC-3): a dealer whose quotes are still being withdrawn waits.
        Integer gatedDealer = dealerCompIdToId.get(targetCompId);
        if (gatedDealer != null && rfqLogonGate.isPending(gatedDealer)) {
            LOG.warn("Rejecting logon — RFQ quotes being withdrawn: {}", compositeKey);
            SessionOutboundWriter.logoutAndDisconnect(session);
            return true;
        }
        return false;
    }

    // --- SessionHandler ---

    @Override
    public void onSessionStart(final Session session) {
        // Artio invokes this on sequence-reset-via-logon-while-connected
        // (NOT initial session start — that's `onSessionAcquired`). Re-run
        // registerSession in case the reset has effectively given us a
        // fresh session (idempotent if already registered).
        registerSession(session);
    }

    @SuppressWarnings("ReferenceEquality") // a late disconnect is told from the live Session by identity
    @Override
    public Action onDisconnect(final int libraryId, final Session session, final DisconnectReason reason) {
        CompositeKey ck = session.compositeKey();
        String compositeKey = "FIX.4.4:" + ck.localCompId() + "->" + ck.remoteCompId();

        // Drop-copy sessions are classified by composite key (they live on a
        // separate Artio engine whose session.id() space overlaps order-entry's,
        // so id-keyed lookup would misclassify on a collision). On a transient
        // TCP drop the client auto-reconnects with preserved sequence numbers,
        // so we RETAIN the subscription and its buffered queue — reports for
        // trades that occur while it is offline accumulate and flush on
        // reconnect (AC-DC-06). On a clean logout, shutdown or auth failure we
        // tear it down. T-0129 slice 4c2m.
        Session trackedDc = dropCopySessions.get(compositeKey);
        if (trackedDc != null) {
            // Guard against a stale disconnect: when the same composite key has already reconnected on a
            // newer Session (auto-reconnect, or a fresh logon in the next test method sharing this
            // context), a late onDisconnect for the superseded Session must NOT tear down the live
            // subscription. T-0129 slice 4c2m.
            if (trackedDc != session) {
                LOG.info("Ignoring stale drop-copy disconnect ({}) for superseded session: {}",
                        reason, compositeKey);
                return Action.CONTINUE;
            }
            if (dropCopyDispatcher != null) {
                if (isTransientDisconnect(reason)) {
                    dropCopyDispatcher.markDisconnected(compositeKey);
                    LOG.info("Drop-copy session retained (transient {}): {}", reason, compositeKey);
                } else {
                    dropCopyDispatcher.remove(compositeKey);
                    dropCopySessions.remove(compositeKey);
                    LOG.info("Drop-copy session unregistered ({}): {}", reason, compositeKey);
                }
            }
            return Action.CONTINUE;
        }

        if (compositeKeyByArtioId.remove(session.id()) == null) {
            // Never-fully-acquired order-entry session; nothing to clean up.
            holdOffline(session, reason);
            return Action.CONTINUE;
        }
        sessionByCompositeKey.remove(compositeKey);
        Integer intSessionId = intSessionIdByCompositeKey.remove(compositeKey);

        if (intSessionId != null) {
            sessionByIntId.remove(intSessionId);
            rateLimitCtxByIntSessionId.remove(intSessionId);
            participantIdByIntSessionId.remove(intSessionId);
            sessionRegistry.unbindSessionId(intSessionId);

            // Cancel-on-disconnect (skipped on authenticated displacement).
            boolean displaced = displacedSessions.remove(compositeKey);
            if (displaced) {
                LOG.info("Skipping cancel-on-disconnect for displaced session {}", compositeKey);
            } else {
                cancelOnDisconnectHandler.onDisconnect(
                        intSessionId, ck.localCompId(), ck.remoteCompId());
            }
            // T-0303 (Feature 011 Rules DC-1, DC-2): the RFQs the session requested end; as a dealer,
            // its quotes are withdrawn when its rfq-cancel-on-disconnect is on (not on a displacement:
            // the participant is back already), and its logon waits until they are (Rule DC-3).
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
                rfqLogonGate.withdrawing(rfqDealer);
            }
            // T-0363: under the participant, which keeps its CompID across logons, the engine keeps
            // what the disconnect ended for the participant's QuoteStatusRequests.
            if (!sendRfqSessionCommand(7, intSessionId, rfqDealer, withdraw ? 1 : 0, ck.remoteCompId())
                    && withdraw) {
                rfqLogonGate.withdrawn(rfqDealer);
            }
        }

        // Remove dealer mapping if present.
        Integer dealerId = dealerCompIdToId.get(ck.remoteCompId());
        if (dealerId != null) {
            sessionByIntId.remove(dealerId);
        }

        // T-0148: drop the participant lookup only if it still points at
        // THIS session — a displacement re-logon has already replaced it.
        sessionByParticipantCompId.remove(ck.remoteCompId(), session);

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
        // No-op for now — Artio's session-level timeout handling fires this; the
        // venue's own monotonic heartbeat-budget enforcement is at a different layer.
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session session, final boolean slow) {
        if (slow) {
            LOG.warn("Slow consumer: session={}", compositeKey(session));
        }
    }

    @Override
    public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                             final int libraryId, final Session session, final int sequenceIndex,
                             final long messageType, final long timestampInNs, final long position,
                             final OnMessageInfo messageInfo) {
        // T-0261: Artio hands the session layer's messages (Heartbeat, Logout, ...) to this handler
        // too, after it has dealt with them itself. They are not the venue's to answer: before,
        // each was logged at WARN as unsupported, and on a drop-copy session answered with a 35=j.
        if (isSessionLevel(messageType)) {
            return Action.CONTINUE;
        }
        // T-0129 slice 4c2g — drop-copy sessions accept admin traffic
        // only; reject all application messages with 35=j
        // (BusinessMessageReject). Mirrors the QFJ-side
        // `DropCopyFIXAcceptor` behaviour (AC-DC-01 / AC-DC-03).
        CompositeKey dcCk = session.compositeKey();
        String dcCompositeKey = "FIX.4.4:" + dcCk.localCompId() + "->" + dcCk.remoteCompId();
        if (dropCopySessions.containsKey(dcCompositeKey)) {
            sendBusinessMessageReject(session, messageType,
                    "Order-entry messages not accepted on drop-copy session");
            return Action.CONTINUE;
        }
        String compositeKey = compositeKeyByArtioId.get(session.id());
        if (compositeKey == null) {
            // T-0129 slice 4c2e — lazy session registration. Artio's library
            // can deliver an inbound application message before the
            // `onSessionAcquired` callback runs (the engine acks the Logon to
            // the client wire-side immediately, then asynchronously hands the
            // session to the library; messages sent by the client between the
            // logon-ack and the library-acquire arrive at `onMessage` with no
            // prior registration). Lazy-registering here closes that race.
            // Drop-copy sessions are excluded — they return early in
            // registerSession without populating compositeKeyByArtioId.
            registerSession(session);
            compositeKey = compositeKeyByArtioId.get(session.id());
            if (compositeKey == null) {
                return Action.CONTINUE;
            }
        }
        Integer intSessionId = intSessionIdByCompositeKey.get(compositeKey);
        if (intSessionId == null) {
            return Action.CONTINUE;
        }

        CompositeKey ck = session.compositeKey();
        String senderCompId = ck.localCompId();
        String participantCompId = ck.remoteCompId();
        SessionRegistry.SessionInfo info = sessionRegistry.get(senderCompId, participantCompId);
        int firmId = info != null ? info.firmId() : 0;

        // T-0129 slice 4c2d — pre-scan the inbound for ClOrdID / OrigClOrdID /
        // Symbol / Side so the rejection callback can echo them on a proper
        // ExecutionReport (35=8 ExecType=8) or OrderCancelReject (35=9). The
        // translator's RejectionCallback API only carries (orderId, reason);
        // additional context is fetched from this single-threaded snapshot.
        inboundContext.reset();
        inboundContext.expectedSender = participantCompId;
        try {
            inboundContextParser.onMessage(buffer, offset, length);
        } catch (final RuntimeException e) {
            LOG.debug("Inbound context scan failed on session {}", compositeKey, e);
        }
        if (messageInfo != null && messageInfo.status() == MessageStatus.CATCHUP_REPLAY
                && (session.state() != SessionState.ACTIVE || inboundContext.senderMismatch)) {
            // T-0325: a message replayed from the engine's inbound log as the library took the session
            // (sent between the Logon reply and the hand-over) is taken only on its own logged-on
            // session. One replayed to a session handed over offline came from a client that has
            // gone: taken now, cancel-on-disconnect would never cover it; and Artio routes every
            // offline session's catch-up by one connection id, so it could reach another's session.
            LOG.warn("Replayed message not taken: session {} is {}{}; 35={} ClOrdID={}", compositeKey,
                    session.state(), inboundContext.senderMismatch ? ", and the message is another participant's"
                            : "", msgTypeToString(messageType), inboundContext.clOrdId);
            return Action.CONTINUE;
        }
        ArtioFixTranslator.RejectionCallback rejectCallback = rejectingCallback(compositeKey, session, messageType);
        SessionRateLimitContext rateLimitCtx = rateLimitCtxByIntSessionId.get(intSessionId);

        try {
            // Feature-034 catalog gate (parity with QFJ SessionHandler): an
            // inbound MsgType the venue catalog tracks but does not enable is
            // rejected with 35=j (UnsupportedMessageType) carrying the
            // FeatureRejectText vocabulary, before any dispatch. e.g. a
            // QuoteRequest (35=R) at a venue with QUOTE_MANAGEMENT.RFQ disabled.
            final String msgTypeStr = msgTypeToString(messageType);
            final CatalogValue gated = SessionMsgTypeFeatureMap.lookup(msgTypeStr);
            if (gated != null && !featureSet.supports(gated)) {
                sendBusinessMessageReject(session, msgTypeStr, FeatureRejectText.forValue(gated));
                return Action.CONTINUE;
            }
            if (inboundContext.possDup && isOrderRequest(messageType)
                    && takenOverResend(messageType, buffer, offset, length, intSessionId, firmId, participantCompId,
                            rateLimitCtx, rejectCallback, compositeKey)) {
                return Action.CONTINUE;
            }
            if (messageType == MSG_TYPE_NEW_ORDER_SINGLE) {
                // T-0129 slice 4c2c — orderId must encode sessionId in the
                // upper 16 bits so the outbound `ArtioOutboundEventPoller`
                // (mirrors the QFJ SessionResponsePoller fallback) can
                // recover sessionId from the event via
                // `(int)(orderId >>> 48)`. Without the encoding the poller
                // sees sessionId=0 and the ER never routes back to the
                // originating session.
                long counter = orderIdSource.next();
                long orderId = ((long) intSessionId << 48) | (counter & 0x0000_FFFF_FFFF_FFFFL);
                MatchingCommand cmd = artioFixTranslator.translateNewOrder(
                        buffer, offset, length, intSessionId, orderId, firmId,
                        participantCompId, /* restingOrderCount */ 0,
                        rateLimitCtx, rejectCallback);
                dispatchMatching(cmd, rejectCallback);
            } else if (messageType == MSG_TYPE_ORDER_CANCEL_REQUEST) {
                MatchingCommand cmd = artioFixTranslator.translateCancel(
                        buffer, offset, length, intSessionId, rejectCallback);
                dispatchMatching(cmd, rejectCallback);
            } else if (messageType == MSG_TYPE_ORDER_CANCEL_REPLACE) {
                MatchingCommand cmd = artioFixTranslator.translateCancelReplace(
                        buffer, offset, length, intSessionId, firmId,
                        participantCompId, /* restingOrderCount */ 0,
                        rateLimitCtx, rejectCallback);
                dispatchMatching(cmd, rejectCallback);
            } else if (messageType == MSG_TYPE_QUOTE_REQUEST) {
                RfqCommand cmd = artioFixTranslator.translateQuoteRequest(
                        buffer, offset, length, intSessionId, firmId, participantCompId, rejectCallback);
                // T-0304: the requester's own dealer id, so that it is never invited to its RFQ.
                Integer requesterDealerId = dealerCompIdToId.get(participantCompId);
                if (cmd instanceof MutableRfqCommand request && requesterDealerId != null) {
                    request.dealerId(requesterDealerId);
                }
                dispatchRfq(cmd, session, "R");
            } else if (messageType == MSG_TYPE_QUOTE) {
                int quotingDealer = rfqDealerId(participantCompId, intSessionId);
                RfqCommand cmd = artioFixTranslator.translateQuote(
                        buffer, offset, length, intSessionId, quotingDealer, firmId, rejectCallback);
                if (cmd != null) {
                    quoted(quotingDealer);
                }
                dispatchRfq(cmd, session, "S");
            } else if (messageType == MSG_TYPE_QUOTE_CANCEL) {
                RfqCommand cmd = artioFixTranslator.translateQuoteCancel(
                        buffer, offset, length, intSessionId, rfqDealerId(participantCompId, intSessionId),
                        rejectCallback);
                dispatchRfq(cmd, session, "Z");
            } else if (messageType == MSG_TYPE_QUOTE_RESPONSE) {
                RfqCommand cmd = artioFixTranslator.translateQuoteResponse(
                        buffer, offset, length, intSessionId, firmId, rejectCallback);
                dispatchRfq(cmd, session, "AJ");
            } else if (messageType == MSG_TYPE_QUOTE_REQUEST_REJECT) {
                RfqCommand cmd = artioFixTranslator.translateQuoteRequestReject(
                        buffer, offset, length, intSessionId, rfqDealerId(participantCompId, intSessionId),
                        rejectCallback);
                dispatchRfq(cmd, session, "AG");
            } else if (messageType == MSG_TYPE_QUOTE_STATUS_REQUEST) {
                RfqCommand cmd = artioFixTranslator.translateQuoteStatusRequest(
                        buffer, offset, length, intSessionId, rfqDealerId(participantCompId, intSessionId),
                        rejectCallback);
                dispatchRfq(cmd, session, "a");
            } else if (messageType == MSG_TYPE_SECURITY_STATUS_REQ) {
                handleSecurityStatusRequest(buffer, offset, length, compositeKey);
            } else if (messageType == MSG_TYPE_ORDER_MASS_CANCEL) {
                handleMassCancel(buffer, offset, length, intSessionId, session, rejectCallback);
            } else if (messageType == MSG_TYPE_ORDER_MASS_STATUS) {
                handleMassStatus(buffer, offset, length, intSessionId, session);
            } else if ((messageType == MSG_TYPE_SECURITY_LIST_REQ || messageType == MSG_TYPE_SECURITY_DEFINITION_REQ)
                    && instrumentDiscovery != null) {
                handleInstrumentDiscovery(messageType, buffer, offset, length, session);
            } else {
                // T-0261: an application message the venue does not handle is refused, as FIX asks
                // (BusinessMessageReject, BusinessRejectReason 3), not passed over in silence.
                LOG.warn("Unsupported MsgType={} on session {}: rejected (35=j)", msgTypeStr, compositeKey);
                sendBusinessMessageReject(session, msgTypeStr, "Unsupported message type");
            }
        } catch (final RuntimeException e) {
            LOG.error("onMessage failure on session {} msgType={}",
                    compositeKey, Long.toHexString(messageType), e);
        }
        return Action.CONTINUE;
    }

    // --- private helpers ---

    private static boolean isOrderRequest(final long messageType) {
        return messageType == MSG_TYPE_NEW_ORDER_SINGLE || messageType == MSG_TYPE_ORDER_CANCEL_REQUEST
                || messageType == MSG_TYPE_ORDER_CANCEL_REPLACE;
    }

    /// T-0269 (ADR 043): an order request sent again (`PossDupFlag=Y`) that was already taken. A
    /// session that resumed asks for what it holds no record of; the participant sends it again,
    /// and a request this session layer has (its `ClOrdID` is known), or the matching cluster has
    /// applied, is not taken twice. An order of the replaced process the spare has no context for
    /// ([OrphanOrders]) is taken from its resend: its context is the resend, its id the one it had,
    /// and it is not sent to the matching cluster again.
    ///
    /// @return whether the request was dealt with (and must not be dispatched)
    private boolean takenOverResend(final long messageType, final DirectBuffer buffer, final int offset,
            final int length, final int intSessionId, final int firmId, final String participantCompId,
            final @Nullable SessionRateLimitContext rateLimitCtx,
            final ArtioFixTranslator.RejectionCallback rejectCallback, final String compositeKey) {
        final String clOrdId = inboundContext.clOrdId;
        if (clOrdId == null) {
            return false;
        }
        final OrphanOrders kept = orphans;
        if (orderContextStore.isClOrdIdUsed(clOrdId) || (kept != null && kept.wasApplied(clOrdId))) {
            LOG.info("Resent request ClOrdID={} on {} was already taken: not applied again", clOrdId, compositeKey);
            return true;
        }
        if (kept == null || messageType != MSG_TYPE_NEW_ORDER_SINGLE) {
            return false;
        }
        final long orderId = kept.find(participantCompId, clOrdId);
        if (orderId < 0L) {
            return false;
        }
        MatchingCommand cmd = artioFixTranslator.translateNewOrder(buffer, offset, length, intSessionId, orderId,
                firmId, participantCompId, /* restingOrderCount */ 0, rateLimitCtx, rejectCallback);
        if (cmd == null) {
            LOG.error("Order {} ClOrdID={} of the replaced process could not be taken from its resend", orderId,
                    clOrdId);
        }
        kept.claim(orderId);
        return true;
    }

    private boolean dispatchMatching(final @Nullable MatchingCommand cmd) {
        return dispatchMatching(cmd, null);
    }

    /// T-0150 — dispatch with backpressure semantics: on a full shard
    /// queue the failure handler rolls back session-side state and sends
    /// the client-visible reject (ER ExecType=8 for orders,
    /// OrderCancelReject for cancel/replace). Never a silent drop.
    ///
    /// @return true if every target shard accepted the command
    private boolean dispatchMatching(final @Nullable MatchingCommand cmd,
            final ArtioFixTranslator.@Nullable RejectionCallback rejectCallback) {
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
        // T-0129 slice 4b — drop the broken per-session transport lookup that
        // was placeholdered in slice 3 (it dereferenced a random entry from
        // compositeKeyByArtioId and the result was never consulted anyway).
        // Per-session transports are a Topology B/C optimisation deferred to
        // T-0131 — sessionDispatcher's shard mapping is the live routing path.
        if (!sessionDispatcher.dispatch(cmd)) {
            dispatchFailureHandler.onDispatchFailure(cmd, rejectCallback);
            return false;
        }
        return true;
    }

    /// T-0129 slice 4c1 — Dispatches an `OrderMassCancelRequest (35=q)`
    /// to the matching layer. Per-instrument scope (`MassCancelRequestType=1`)
    /// enumerates open orders for this session matching the symbol and
    /// dispatches a Cancel command per order. `CancelAll` scope (`=7`)
    /// dispatches across every open order owned by this session.
    ///
    /// Dispatches per-order Cancel commands to the matching engine and
    /// emits an `OrderMassCancelReport (35=r)` summary back to the
    /// requester (T-0129 slice 4c2i, T-0041 semantics).
    ///
    /// Under `DISPATCHED` (the default) the 35=r is emitted IMMEDIATELY,
    /// before the per-order Cancels are dispatched — guaranteeing it
    /// reaches the wire ahead of any per-order `ExecType=4` report that
    /// races back from the matching engine on the outbound poller
    /// thread. Under `CONFIRMED` the 35=r is deferred: a pending entry
    /// is registered and the summary is emitted by
    /// [#recordMassCancelConfirmation] once every dispatched Cancel has
    /// confirmed (or by the scheduled timeout fallback).
    private void handleMassCancel(final DirectBuffer buffer, final int offset,
                                   final int length, final int intSessionId,
                                   final Session session,
                                   final ArtioFixTranslator.RejectionCallback rejectCallback) {
        var descriptor = artioFixTranslator.translateMassCancelRequest(
                buffer, offset, length, rejectCallback);
        if (descriptor == null) {
            return;
        }
        char scope = descriptor.massCancelRequestType();

        // Collect the (instrumentId, orderId) of every open order this
        // mass-cancel targets, before dispatching anything.
        final List<long[]> matched = new ArrayList<>();
        final String symbol;
        if (scope == '7') {
            // CancelAll — every open order owned by this session.
            symbol = null;
            // T-0148 / ADR-020: include recovered orders (pre-restart
            // sessionId) via the participant's restart-stable CompID.
            orderContextStore.enumerateOpenOrders(intSessionId,
                    session.compositeKey().remoteCompId(), ctx ->
                    matched.add(new long[] { ctx.instrumentId(), ctx.orderId() }));
        } else if (scope == '1') {
            // CancelOrdersForASecurity — restrict by symbol/instrumentId.
            Integer instrumentIdBox = descriptor.instrumentId();
            if (instrumentIdBox == null) {
                LOG.warn("MassCancel scope=1 with unknown symbol: {}", descriptor.symbol());
                return;
            }
            final int instrumentId = instrumentIdBox;
            symbol = descriptor.symbol();
            final String filterSymbol = symbol;
            orderContextStore.enumerateOpenOrders(intSessionId, ctx -> {
                if (filterSymbol != null && filterSymbol.equals(ctx.symbol())) {
                    matched.add(new long[] { instrumentId, ctx.orderId() });
                }
            });
        } else {
            LOG.warn("MassCancel scope={} not supported", scope);
            return;
        }

        final String clOrdId = descriptor.clOrdId();

        // CONFIRMED: register the pending mass-cancel and schedule the
        // timeout BEFORE dispatching, so a fast per-order ER=4 cannot
        // race ahead of the registration. The deferred 35=r is emitted
        // from recordMassCancelConfirmation (or the timeout task).
        if (massCancelSemantics == MassCancelTotalAffectedSemantics.CONFIRMED
                && !matched.isEmpty()) {
            registerPendingMassCancel(clOrdId, intSessionId, scope, symbol, matched);
            dispatchMassCancels(intSessionId, matched);
            return;
        }

        // DISPATCHED (and CONFIRMED-with-nothing-to-cancel): emit the
        // 35=r FIRST, then dispatch — guaranteeing the summary precedes
        // the per-order ER=4 reports on the wire.
        sendMassCancelReport(session, clOrdId, scope, matched.size(), symbol);
        dispatchMassCancels(intSessionId, matched);
    }

    /// Dispatches a Cancel command for each `(instrumentId, orderId)`
    /// entry in `matched`.
    private void dispatchMassCancels(final int intSessionId, final List<long[]> matched) {
        int failed = 0;
        for (final long[] entry : matched) {
            MatchingCommand cancelCmd = artioFixTranslator.buildCancel(
                    intSessionId, (int) entry[0], entry[1]);
            if (!dispatchMatching(cancelCmd)) {
                failed++;
            }
        }
        if (failed > 0) {
            // T-0150: never silent. The affected orders remain live; under
            // CONFIRMED semantics the registered pending entry completes
            // via its timeout fallback (the failed orders never confirm).
            LOG.error("Mass-cancel dispatch FAILED for {} of {} orders (queue full), sessionId={}",
                    failed, matched.size(), intSessionId);
        }
    }

    /// Builds and sends an `OrderMassCancelReport (35=r)` summary.
    private void sendMassCancelReport(final Session session, final String clOrdId,
                                       final char scope, final int totalAffected,
                                       final @Nullable String symbol) {
        sendMassCancelReport(session, clOrdId, scope, totalAffected, symbol, null);
    }

    /// Builds and sends an `OrderMassCancelReport (35=r)` summary, with an
    /// optional `Text (58)` note used by the `CONFIRMED` timeout fallback.
    private void sendMassCancelReport(final Session session, final String clOrdId,
                                       final char scope, final int totalAffected,
                                       final @Nullable String symbol,
                                       final @Nullable String text) {
        OrderMassCancelReportEncoder enc = new OrderMassCancelReportEncoder();
        // OrderID (37) is required by FIX 4.4 even on the report; emit "NONE"
        // per common venue practice (matches the QFJ-side builder).
        enc.orderID("NONE");
        enc.clOrdID(clOrdId);
        enc.massCancelRequestType(scope);
        enc.massCancelResponse(scope);
        enc.totalAffectedOrders(totalAffected);
        if (symbol != null) {
            enc.instrument().symbol(symbol);
        }
        if (text != null) {
            enc.text(text);
        }
        enc.transactTime(currentUtcTimestamp().getBytes(StandardCharsets.US_ASCII));
        // T-0152: all sends serialize through SessionOutboundWriter.
        final long pos = SessionOutboundWriter.send(session, enc);
        if (pos < 0L) {
            LOG.warn("Backpressure sending OrderMassCancelReport rc={} session={}",
                    pos, session.compositeKey());
        }
    }

    /// The configured `TotalAffectedOrders` semantics (T-0041). The
    /// outbound poller consults this to decide whether to drive
    /// per-order confirmation accounting.
    MassCancelTotalAffectedSemantics massCancelSemantics() {
        return massCancelSemantics;
    }

    /// T-0041 — registers an in-flight `CONFIRMED` mass-cancel keyed by
    /// the inbound 35=q ClOrdID and schedules the timeout fallback. The
    /// deferred 35=r is emitted by [#recordMassCancelConfirmation] on the
    /// last expected ER=4, or by the timeout task — whichever fires
    /// first (the per-entry `emitted` guard makes it exactly-once).
    private void registerPendingMassCancel(final String clOrdId, final int intSessionId,
                                            final char scope, final @Nullable String symbol,
                                            final List<long[]> matched) {
        final List<Long> orderIds = new ArrayList<>(matched.size());
        for (final long[] entry : matched) {
            orderIds.add(entry[1]);
        }
        massCancelRequesterSessionId.put(clOrdId, intSessionId);
        PendingMassCancelRegistry.PendingEntry entry = pendingMassCancelRegistry.register(
                clOrdId, scope, symbol, orderIds, orderIds.size());
        ScheduledExecutorService exec = massCancelTimeoutExecutor;
        if (exec != null) {
            entry.timeoutFuture = exec.schedule(
                    () -> emitDeferredMassCancelReport(clOrdId, /* timedOut */ true),
                    massCancelConfirmationTimeoutSeconds, TimeUnit.SECONDS);
        }
    }

    /// T-0041 — records confirmation of one per-order Cancel (ER=4) under
    /// `CONFIRMED` semantics and, once every expected confirmation has
    /// arrived, emits the deferred 35=r summary. Called by
    /// [ArtioOutboundEventPoller] AFTER the per-order ExecutionReport has
    /// been written to the wire, so the summary follows its triggering
    /// ER. No-op under `DISPATCHED` or for orderIds not owned by a
    /// pending mass-cancel.
    void recordMassCancelConfirmation(final long orderId) {
        if (massCancelSemantics != MassCancelTotalAffectedSemantics.CONFIRMED) {
            return;
        }
        PendingMassCancelRegistry.PendingEntry entry =
                pendingMassCancelRegistry.recordConfirmation(orderId);
        if (entry != null && entry.confirmedCount >= entry.expectedCount) {
            emitDeferredMassCancelReport(entry.clOrdId, /* timedOut */ false);
        }
    }

    /// T-0041 — emits the deferred 35=r for `clOrdId` exactly once,
    /// resolving the requester's live session from the stored
    /// intSessionId. `timedOut` adds a `Text (58)` note warning the count
    /// may be partial.
    private void emitDeferredMassCancelReport(final String clOrdId, final boolean timedOut) {
        PendingMassCancelRegistry.PendingEntry entry = pendingMassCancelRegistry.get(clOrdId);
        if (entry == null) {
            return;
        }
        if (!entry.emitted.compareAndSet(false, true)) {
            return;
        }
        if (!timedOut && entry.timeoutFuture != null) {
            entry.timeoutFuture.cancel(false);
        }
        Integer sid = massCancelRequesterSessionId.get(clOrdId);
        Session session = sid != null ? sessionByIntId.get(sid) : null;
        if (session != null) {
            String text = timedOut
                    ? "TotalAffectedOrders may be incomplete (timeout after "
                            + massCancelConfirmationTimeoutSeconds + "s)"
                    : null;
            sendMassCancelReport(session, entry.clOrdId, entry.massCancelResponse,
                    entry.confirmedCount, entry.symbol, text);
        }
        pendingMassCancelRegistry.clear(clOrdId);
        massCancelRequesterSessionId.remove(clOrdId);
    }

    /// T-0129 slice 4c1 — Handles `OrderMassStatusRequest (35=AF)`.
    /// Streams an `ExecutionReport ExecType=I (OrderStatus)` per
    /// non-terminal order owned by this session. Honors the optional
    /// `Symbol (55)` filter. No 35=8 end-of-stream marker is emitted
    /// (FIX 4.4 §6.5b doesn't require one).
    private void handleMassStatus(final DirectBuffer buffer, final int offset,
                                   final int length, final int intSessionId,
                                   final Session session) {
        massStatusRequestDecoder.reset();
        massStatusRequestDecoder.decode(new MutableAsciiBuffer(buffer), offset, length);
        final String massStatusReqId = massStatusRequestDecoder.massStatusReqIDAsString();
        // Instrument is optional on 35=AF — decoder leaves symbolLength==0 when absent.
        final @Nullable String symbolFilter = massStatusRequestDecoder.symbolLength() > 0
                ? massStatusRequestDecoder.symbolAsString() : null;

        orderContextStore.enumerateOpenOrders(intSessionId, ctx -> {
            if (symbolFilter != null && !symbolFilter.equals(ctx.symbol())) {
                return;
            }
            execReportBuilder.fillOrderStatus(ctx, massStatusReqId, statusReportView);
            // T-0152: all sends serialize through SessionOutboundWriter (inside the sender).
            final long pos = oeSender.sendExecutionReport(session, statusReportView);
            if (pos < 0L) {
                LOG.warn("Artio backpressure on MassStatus ER rc={} session={}", pos, session.compositeKey());
            }
        });
    }

    /// Feature 041: answers a `SecurityListRequest (35=x)` with a `SecurityList (35=y)`, or a
    /// `SecurityDefinitionRequest (35=c)` with a `SecurityDefinition (35=d)`. T-0343: a SecurityList
    /// may be several fragments, sent in order; a fragment not sent ends the answer. A request that
    /// cannot be answered is logged, not thrown to the library poller.
    private void handleInstrumentDiscovery(final long messageType, final DirectBuffer buffer, final int offset,
                                           final int length, final Session session) {
        InstrumentDiscovery discovery = instrumentDiscovery;
        if (discovery == null) {
            return;
        }
        try {
            List<? extends Encoder> answer;
            if (messageType == MSG_TYPE_SECURITY_LIST_REQ) {
                securityListRequestDecoder.reset();
                securityListRequestDecoder.decode(new MutableAsciiBuffer(buffer), offset, length);
                answer = discovery.securityList(securityListRequestDecoder);
            } else {
                securityDefinitionRequestDecoder.reset();
                securityDefinitionRequestDecoder.decode(new MutableAsciiBuffer(buffer), offset, length);
                answer = List.of(discovery.securityDefinition(securityDefinitionRequestDecoder));
            }
            for (int i = 0; i < answer.size(); i++) {
                long pos = SessionOutboundWriter.send(session, answer.get(i));
                if (pos < 0L) {
                    LOG.warn("Instrument discovery reply not sent rc={} session={} message={} of {}", pos,
                            session.compositeKey(), i + 1, answer.size());
                    return;
                }
            }
        } catch (final RuntimeException e) {
            LOG.warn("Instrument discovery request not answered: session={}", session.compositeKey(), e);
        }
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

    private void dispatchRfq(final @Nullable RfqCommand cmd,
            final Session session, final String msgTypeStr) {
        if (cmd == null) {
            return;
        }
        if (!rfqTransport.send(cmd)) {
            // T-0150: deterministic client-visible outcome — 35=j
            // BusinessMessageReject referencing the inbound MsgType.
            LOG.error("RFQ dispatch FAILED (queue full): msgType={} sessionId={}",
                    msgTypeStr, cmd.sessionId());
            sendBusinessMessageReject(session, msgTypeStr,
                    MatchingDispatchFailureHandler.VENUE_BUSY_TEXT);
        }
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
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                LOG.warn("Order rejected session={} orderId={} reason={}",
                        compositeKey, orderId, reason);
                sendOrderReject(session, orderId, 0, reason, inboundContext);
            }

            @Override
            public void rejectOrderWithReason(final long orderId, final int ordRejReason,
                                               final String reason) {
                LOG.warn("Order rejected session={} orderId={} ordRejReason={} reason={}",
                        compositeKey, orderId, ordRejReason, reason);
                sendOrderReject(session, orderId, ordRejReason, reason, inboundContext);
            }

            @Override
            public void rejectQuote(final String quoteReqId, final @Nullable String quoteId, final int quoteStatus,
                                    final String reason) {
                LOG.warn("Quote rejected session={} quoteReqId={} quoteId={} status={} reason={}",
                        compositeKey, quoteReqId, quoteId, quoteStatus, reason);
                sendQuoteReject(session, quoteReqId, quoteId, inboundContext.symbol, quoteStatus, reason);
            }

            @Override
            public void rejectQuoteRequest(final String quoteReqId, final String symbol, final int reason,
                                           final String text) {
                LOG.warn("QuoteRequest refused session={} quoteReqId={} reason={} text={}",
                        compositeKey, quoteReqId, reason, text);
                QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
                enc.quoteReqID(quoteReqId);
                enc.quoteRequestRejectReason(reason);
                // NoRelatedSym, with the Instrument, is required on a FIX 4.4 QuoteRequestReject.
                enc.relatedSymGroup(1).instrument().symbol(symbol.isEmpty() ? RfqIds.NO_SYMBOL : symbol);
                enc.text(text);
                final long pos = SessionOutboundWriter.send(session, enc);
                if (pos < 0L) {
                    LOG.warn("Backpressure sending QuoteRequestReject rc={} session={}", pos, session.compositeKey());
                }
            }

            @Override
            public void rejectQuoteStatusRequest(final String quoteStatusReqId, final @Nullable String quoteId,
                                                 final int quoteStatus, final String reason) {
                final long pos = SessionOutboundWriter.send(session, RfqStatusRefusals.statusRefused(
                        quoteStatusReqId, quoteId, inboundContext.symbol, quoteStatus, reason));
                if (pos < 0L) {
                    LOG.warn("Backpressure sending QuoteStatusReport rc={} session={}", pos, session.compositeKey());
                }
            }

            @Override
            public void rejectBusiness(final int businessRejectReason, final String refId, final String reason) {
                LOG.warn("RFQ message refused session={} msgType={} reason={} refId={} text={}",
                        compositeKey, msgTypeToString(messageType), businessRejectReason, refId, reason);
                MutableOeRejectView reject = new MutableOeRejectView();
                reject.set(msgTypeToString(messageType), businessRejectReason, refId, reason);
                final long pos = oeSender.sendBusinessReject(session, reject);
                if (pos < 0L) {
                    LOG.warn("Backpressure sending BusinessMessageReject rc={} session={}",
                            pos, session.compositeKey());
                }
            }

            @Override
            public void rejectCancel(final String reason) {
                rejectCancel(OeCodes.CXL_REJ_OTHER, null, reason);
            }

            @Override
            public void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
                                     final String reason) {
                LOG.warn("Cancel rejected session={} cxlRejReason={} reason={}",
                        compositeKey, cxlRejReason, reason);
                sendCancelReject(session, messageType, cxlRejReason, order, reason, inboundContext);
            }
        };
    }

    /// Builds + sends `ExecutionReport ExecType=8 (Rejected)` echoing the inbound order's identifying
    /// fields (a QuoteResponse's QuoteRespID as ClOrdID, T-0308). Allocates a new encoder per call
    /// (reject path is off the hot path; allocation cost is acceptable).
    private void sendOrderReject(final Session session, final long orderId,
                                 final int ordRejReason, final String reason,
                                 final InboundOrderContext ctx) {
        try {
            // A fresh view per reject: rejects come from more than one thread and are off the
            // hot path (the pre-plugin code allocated an encoder here).
            MutableOeExecReportView er = new MutableOeExecReportView();
            er.orderId(orderId);
            er.execId("0");
            er.execType(OeExecType.REJECTED);
            er.ordStatus(OeOrdStatus.REJECTED);
            if (ctx.clOrdId != null) {
                er.clOrdId(ctx.clOrdId);
            }
            if (ctx.symbol != null) {
                er.symbol(ctx.symbol);
            }
            // Side is required on an ExecutionReport: echo the request's side when it is a
            // side digit, else default to Buy so a reject for a side-less inbound (e.g. a
            // QuoteRequest mis-sent to the order-entry port) still reaches the participant.
            er.side(ctx.side >= '1' && ctx.side <= '9' ? ctx.side - '0' : OeCodes.SIDE_BUY);
            if (reason != null && !reason.isEmpty()) {
                er.text(reason);
            }
            // OrdRejReason (103) is always emitted on a reject ER: 0 is the FIX "Broker /
            // Exchange option" generic reason, the correct code when the session-side check
            // carries only a Text reason.
            er.ordRejReason(ordRejReason);
            final long pos = oeSender.sendExecutionReport(session, er);
            if (pos < 0L) {
                LOG.warn("Artio backpressure on reject ER rc={} session={}",
                        pos, session.compositeKey());
            }
        } catch (final RuntimeException e) {
            LOG.error("Failed to send order reject session={} orderId={}",
                    session.compositeKey(), orderId, e);
        }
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

    /// T-0288: sends `QuoteStatusReport (35=AI)` for a refused `Quote (35=S)` or `QuoteCancel`
    /// ([RfqStatusRefusals#quoteRefused]).
    private void sendQuoteReject(final Session session, final String quoteReqId, final @Nullable String quoteId,
                                 final @Nullable String symbol, final int quoteStatus, final String reason) {
        try {
            final long pos = SessionOutboundWriter.send(session,
                    RfqStatusRefusals.quoteRefused(quoteReqId, quoteId, symbol, quoteStatus, reason));
            if (pos < 0L) {
                LOG.warn("Artio backpressure on quote reject rc={} session={}", pos, session.compositeKey());
            }
        } catch (final RuntimeException e) {
            LOG.error("Failed to send quote reject session={} quoteReqId={}", session.compositeKey(), quoteReqId, e);
        }
    }

    /// Builds + sends `OrderCancelReject (35=9)` for a rejected cancel or cancel/replace
    /// request (T-0214): `CxlRejResponseTo` from the rejected message's type, the translator's
    /// reason code, and the targeted order's id and status when it was resolved
    /// ([CancelRejects]).
    ///
    /// `ClOrdID` and `OrigClOrdID` are both required on a 35=9. A cancel or cancel/replace
    /// request that lacks either is answered with a `BusinessMessageReject (35=j)`,
    /// `BusinessRejectReason = 5` (conditionally required field missing), naming the missing
    /// field. For any other message type rejected through this path (mass cancel, RFQ) with
    /// an id missing, nothing is sent, as before.
    private void sendCancelReject(final Session session, final long messageType, final int cxlRejReason,
                                  final @Nullable MutableOrderContext order, final String reason,
                                  final InboundOrderContext ctx) {
        try {
            final boolean cancelReplace = messageType == MSG_TYPE_ORDER_CANCEL_REPLACE;
            final String clOrdId = ctx.clOrdId;
            final String origClOrdId = ctx.origClOrdId;
            final String missing = CancelRejects.missingId(clOrdId, origClOrdId);
            if (missing != null || clOrdId == null || origClOrdId == null) {
                if (cancelReplace || messageType == MSG_TYPE_ORDER_CANCEL_REQUEST) {
                    sendBusinessMessageReject(session, msgTypeToString(messageType),
                            BUSINESS_REJECT_CONDITIONALLY_REQUIRED_FIELD_MISSING,
                            missing + " is required; request rejected: " + reason);
                } else {
                    LOG.error("Cannot send cancel reject without ClOrdID and OrigClOrdID session={} reason={}",
                            session.compositeKey(), reason);
                }
                return;
            }
            // A fresh view per reject: rejects come from more than one thread, off the hot path.
            MutableOeCancelRejectView ocr = new MutableOeCancelRejectView();
            CancelRejects.fill(ocr, cancelReplace, cxlRejReason, order, clOrdId, origClOrdId, reason);
            final long pos = oeSender.sendOrderCancelReject(session, ocr);
            if (pos < 0L) {
                LOG.warn("Artio backpressure on cancel reject rc={} session={}",
                        pos, session.compositeKey());
            }
        } catch (final RuntimeException e) {
            LOG.error("Failed to send cancel reject session={}", session.compositeKey(), e);
        }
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
            int candidate = sessionIdCounter.getAndIncrement() & 0xFFFF;
            if (candidate == 0) {
                continue;
            }
            if (sessionByIntId.containsKey(candidate)) {
                continue;
            }
            if (pendingCancelAllRegistry.containsSessionId(candidate)) {
                continue;
            }
            return candidate;
        }
    }

    /// Builds the string projection `"FIX.4.4:SENDER->TARGET"` from
    /// an Artio session's CompositeKey. Matches the F-037 SBE control
    /// plane convention (T-0122) so [ArtioSecurityStatusBroadcaster] and
    /// the membership-service entitlements string-key consumers work
    /// unchanged.
    ///
    /// @param session the Artio session whose CompositeKey is projected
    /// @return the string projection `"FIX.4.4:SENDER->TARGET"`
    public static String compositeKey(final Session session) {
        CompositeKey ck = session.compositeKey();
        return "FIX.4.4:" + ck.localCompId() + "->" + ck.remoteCompId();
    }

    /// Reusable [OtfMessageAcceptor] that snapshots the inbound order
    /// message's ClOrdID / OrigClOrdID / Symbol / Side. Used by
    /// [#rejectingCallback] to echo these on the synthesized reject ER /
    /// OrderCancelReject. Single-threaded (library poll thread).
    private static final class InboundOrderContext implements OtfMessageAcceptor {
        static final int TAG_CL_ORD_ID = 11;
        static final int TAG_ORIG_CL_ORD_ID = 41;
        static final int TAG_SIDE = 54;
        static final int TAG_SYMBOL = 55;
        static final int TAG_POSS_DUP_FLAG = 43;
        static final int TAG_SENDER_COMP_ID = 49;

        @Nullable String clOrdId;
        /// T-0325: the participant the message should come from, and whether its SenderCompID is
        /// another (compared in place, without a copy).
        @Nullable String expectedSender;
        boolean senderMismatch;
        boolean possDup;
        @Nullable String origClOrdId;
        @Nullable String symbol;
        int side;

        void reset() {
            clOrdId = null;
            origClOrdId = null;
            symbol = null;
            side = 0;
            possDup = false;
            expectedSender = null;
            senderMismatch = false;
        }

        @Override
        public MessageControl onNext() { return MessageControl.CONTINUE; }

        @Override
        public MessageControl onComplete() { return MessageControl.CONTINUE; }

        @Override
        public boolean onError(final ValidationError error, final long messageType,
                                final int tagNumber, final AsciiFieldFlyweight field) {
            return false;
        }

        @Override
        public MessageControl onGroupHeader(final int tag, final int numInGroup) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_CL_ORD_ID, ArtioFixDecoders.TAG_QUOTE_RESP_ID -> clOrdId = readString(buffer, offset, length);
                case TAG_ORIG_CL_ORD_ID -> origClOrdId = readString(buffer, offset, length);
                case TAG_SYMBOL -> symbol = readString(buffer, offset, length);
                case TAG_POSS_DUP_FLAG -> possDup = length > 0 && buffer.getByte(offset) == 'Y';
                case TAG_SENDER_COMP_ID -> senderMismatch = !isExpectedSender(buffer, offset, length);
                case TAG_SIDE -> {
                    if (length > 0) {
                        side = buffer.getByte(offset);
                    }
                }
                default -> { /* ignored */ }
            }
            return MessageControl.CONTINUE;
        }

        private boolean isExpectedSender(final AsciiBuffer buf, final int offset, final int length) {
            String expected = expectedSender;
            if (expected == null) {
                return true;
            }
            if (expected.length() != length) {
                return false;
            }
            for (int i = 0; i < length; i++) {
                if (buf.getByte(offset + i) != expected.charAt(i)) {
                    return false;
                }
            }
            return true;
        }

        private static String readString(final AsciiBuffer buf, final int offset, final int length) {
            byte[] copy = new byte[length];
            buf.getBytes(copy, offset, length);
            return new String(copy, StandardCharsets.US_ASCII);
        }
    }

    /// Sends a `BusinessMessageReject (35=j)` on the given session.
    /// T-0129 slice 4c2g — used when an application message arrives on
    /// a drop-copy session. RefMsgType (372) carries the rejected
    /// message type (single ASCII char form, e.g. "D" for
    /// NewOrderSingle); BusinessRejectReason (380) = 3
    /// (UNSUPPORTED_MESSAGE_TYPE).
    private void sendBusinessMessageReject(final Session session, final long messageType,
                                            final String reason) {
        sendBusinessMessageReject(session, msgTypeToString(messageType), reason);
    }

    /// Sends a `BusinessMessageReject (35=j)` echoing `refMsgType` (372)
    /// with `BusinessRejectReason (380) = 3 (UnsupportedMessageType)`.
    private void sendBusinessMessageReject(final Session session, final String refMsgType,
                                            final String reason) {
        sendBusinessMessageReject(session, refMsgType, BUSINESS_REJECT_UNSUPPORTED_MESSAGE_TYPE, reason);
    }

    /// Sends a `BusinessMessageReject (35=j)` echoing `refMsgType` (372) with the given
    /// `BusinessRejectReason (380)`.
    private void sendBusinessMessageReject(final Session session, final String refMsgType,
                                            final int businessRejectReason, final String reason) {
        MutableOeRejectView reject = new MutableOeRejectView();
        reject.set(refMsgType, businessRejectReason, reason);
        final long pos = oeSender.sendBusinessReject(session, reject);
        if (pos < 0L) {
            LOG.warn("Backpressure sending BusinessMessageReject rc={} session={}",
                    pos, session.compositeKey());
        }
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
    private static String msgTypeToString(final long messageType) {
        char first = (char) (messageType & 0xFF);
        if (messageType <= 0xFFL) {
            return String.valueOf(first);
        }
        char second = (char) ((messageType >> 8) & 0xFF);
        return new String(new char[] { first, second });
    }

    /// Current wall-clock as FIX UTC timestamp ASCII
    /// (`YYYYMMDD-HH:mm:ss.SSS`).
    private String currentUtcTimestamp() {
        LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(venueClock.millis()), ZoneOffset.UTC);
        return String.format("%04d%02d%02d-%02d:%02d:%02d.%03d",
                ldt.getYear(), ldt.getMonthValue(), ldt.getDayOfMonth(),
                ldt.getHour(), ldt.getMinute(), ldt.getSecond(),
                ldt.getNano() / 1_000_000);
    }

    /// ADR 045: how many clients the engine has disconnected for not reading their reports
    /// (`market.artio.engine.slow-consumer.*`).
    ///
    /// @return the count
    public static long slowConsumerDisconnects() {
        return SLOW_CONSUMER_DISCONNECTS.get();
    }
}
