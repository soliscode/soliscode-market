package com.soliscode.market.session;

import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;

/// Background thread that drains matching engine responses from the shared
/// event queue and dispatches them to the correct `SessionHandler`.
///
/// For disconnected sessions with pending CancelAll, the poller clears
/// the pending registry as cancellation events arrive, unblocking reconnection.
public class SessionResponsePoller implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(SessionResponsePoller.class);

    private final Map<Integer, SessionHandler> activeSessions;
    private final Transport<MatchingCommand, MatchingEvent> sharedTransport;
    private final PendingCancelAllRegistry pendingCancelAllRegistry;
    /// Single-threaded coordinator that pairs aggressor + passive fill events
    /// across `SessionHandler` boundaries for drop-copy fan-out. Nullable
    /// — when drop copy is disabled the coordinator is omitted entirely.
    private final TradePairingCoordinator tradePairingCoordinator;
    /// Releases open-order exposure on terminal events. Nullable — when risk
    /// beans are absent (should not happen after Phase B.1 but kept defensive).
    private final ExposureReleaseHandler exposureReleaseHandler;
    /// Updates PositionStore and DailyVolumeStore on every fill. Nullable.
    private final PositionFillHandler positionFillHandler;
    /// Cache that mirrors per-instrument [TradingState] /
    /// [AuctionSubPhase] / auction-uncross deadline observed by the
    /// session layer. Updated from PHASE_CHANGE events emitted by the
    /// matching layer (Feature 035 / TD-20). May be null in tests.
    private final @Nullable SessionTradingStateCache sessionTradingStateCache;
    /// Order-context store consulted by the cross-process restart
    /// fallback in `routeToSession`. When a `MatchingEvent` carries
    /// an orderId whose encoded sessionId no longer resolves to an
    /// active handler (e.g. the participant reconnected after a
    /// process restart and was assigned a fresh sessionId), the
    /// poller looks up the surviving `MutableOrderContext` here to
    /// recover the participant's `senderCompID`. Nullable — older
    /// callers and unit tests omit it; when null the fallback is
    /// skipped. See ADR 020.
    private final @Nullable OrderContextStore orderContextStore;
    /// Session registry consulted by the cross-process restart
    /// fallback to map the recovered `senderCompID` back to the
    /// live integer `sessionId` allocated at the participant's
    /// fresh logon. Nullable for the same reason as
    /// `orderContextStore`. See ADR 020.
    private final @Nullable SessionRegistry sessionRegistry;
    private volatile boolean running = true;
    private volatile boolean paused;
    private @Nullable Thread thread;

    /// Creates a response poller for the given shared transport.
    ///
    /// @param activeSessionsArg maps sessionId to handler
    /// @param sharedTransportArg the shared event transport to drain
    /// @param pendingCancelAllRegistryArg pending CancelAll registry
    /// @param tradePairingCoordinatorArg drop-copy pairing coordinator
    /// @param exposureReleaseHandlerArg exposure release handler
    /// @param positionFillHandlerArg position fill handler
    public SessionResponsePoller(
            final Map<Integer, SessionHandler> activeSessionsArg,
            final Transport<MatchingCommand, MatchingEvent> sharedTransportArg,
            final PendingCancelAllRegistry pendingCancelAllRegistryArg,
            final TradePairingCoordinator tradePairingCoordinatorArg,
            final ExposureReleaseHandler exposureReleaseHandlerArg,
            final PositionFillHandler positionFillHandlerArg) {
        this(activeSessionsArg, sharedTransportArg, pendingCancelAllRegistryArg,
                tradePairingCoordinatorArg, exposureReleaseHandlerArg, positionFillHandlerArg,
                null, null, null);
    }

    /// Feature 035 constructor variant accepting the
    /// [SessionTradingStateCache] so PHASE_CHANGE events from the
    /// matching layer keep the session-side cache in sync. Pre-existing
    /// constructors delegate here with `sessionTradingStateCache=null`.
    ///
    /// @param activeSessionsArg maps sessionId to handler
    /// @param sharedTransportArg the shared event transport to drain
    /// @param pendingCancelAllRegistryArg pending CancelAll registry
    /// @param tradePairingCoordinatorArg drop-copy pairing coordinator
    /// @param exposureReleaseHandlerArg exposure release handler
    /// @param positionFillHandlerArg position fill handler
    /// @param sessionTradingStateCacheArg session-side phase cache (null
    ///        disables PHASE_CHANGE consumption)
    public SessionResponsePoller(
            final Map<Integer, SessionHandler> activeSessionsArg,
            final Transport<MatchingCommand, MatchingEvent> sharedTransportArg,
            final PendingCancelAllRegistry pendingCancelAllRegistryArg,
            final TradePairingCoordinator tradePairingCoordinatorArg,
            final ExposureReleaseHandler exposureReleaseHandlerArg,
            final PositionFillHandler positionFillHandlerArg,
            final @Nullable SessionTradingStateCache sessionTradingStateCacheArg) {
        this(activeSessionsArg, sharedTransportArg, pendingCancelAllRegistryArg,
                tradePairingCoordinatorArg, exposureReleaseHandlerArg, positionFillHandlerArg,
                sessionTradingStateCacheArg, null, null);
    }

    /// ADR 020 constructor — accepts the `OrderContextStore` and
    /// `SessionRegistry` references the cross-process restart
    /// fallback needs in `routeToSession`. Pre-existing constructors
    /// delegate here with both null, so callers that do not want the
    /// fallback (older Spring profiles, unit tests) preserve the
    /// original behaviour. When either reference is null at runtime
    /// the fallback is skipped.
    ///
    /// @param activeSessionsArg maps sessionId to handler
    /// @param sharedTransportArg the shared event transport to drain
    /// @param pendingCancelAllRegistryArg pending CancelAll registry
    /// @param tradePairingCoordinatorArg drop-copy pairing coordinator
    /// @param exposureReleaseHandlerArg exposure release handler
    /// @param positionFillHandlerArg position fill handler
    /// @param sessionTradingStateCacheArg session-side phase cache
    /// @param orderContextStoreArg order-context store for the
    ///        senderCompID-keyed fallback (null disables fallback)
    /// @param sessionRegistryArg session registry for participant→
    ///        sessionId resolution (null disables fallback)
    public SessionResponsePoller(
            final Map<Integer, SessionHandler> activeSessionsArg,
            final Transport<MatchingCommand, MatchingEvent> sharedTransportArg,
            final PendingCancelAllRegistry pendingCancelAllRegistryArg,
            final TradePairingCoordinator tradePairingCoordinatorArg,
            final ExposureReleaseHandler exposureReleaseHandlerArg,
            final PositionFillHandler positionFillHandlerArg,
            final @Nullable SessionTradingStateCache sessionTradingStateCacheArg,
            final @Nullable OrderContextStore orderContextStoreArg,
            final @Nullable SessionRegistry sessionRegistryArg) {
        this.activeSessions = activeSessionsArg;
        this.sharedTransport = sharedTransportArg;
        this.pendingCancelAllRegistry = pendingCancelAllRegistryArg;
        this.tradePairingCoordinator = tradePairingCoordinatorArg;
        this.exposureReleaseHandler = exposureReleaseHandlerArg;
        this.positionFillHandler = positionFillHandlerArg;
        this.sessionTradingStateCache = sessionTradingStateCacheArg;
        this.orderContextStore = orderContextStoreArg;
        this.sessionRegistry = sessionRegistryArg;
    }

    /// Starts the background poller thread.
    public void start() {
        thread = new Thread(this, "session-response-poller");
        thread.setDaemon(true);
        thread.start();
        log.info("SessionResponsePoller started");
    }

    /// Stops the poller thread and waits for termination.
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        log.info("SessionResponsePoller stopped");
    }

    /// Pauses event processing. The poller thread spins idle
    /// until `resume()` is called. Used by `TestResetService`
    /// to safely clear state without racing with event delivery.
    public void pause() {
        paused = true;
    }

    /// Resumes event processing after a `pause()`.
    public void resume() {
        paused = false;
    }

    @Override
    public void run() {
        while (running) {
            try {
                if (paused) {
                    Thread.onSpinWait();
                    continue;
                }
                MatchingEvent event = sharedTransport.poll();
                if (event != null) {
                    routeToSession(event);
                } else {
                    Thread.onSpinWait();
                }
            } catch (Exception e) {
                log.warn(
                        "Error processing event in poller", e);
            }
        }
    }

    // Package-private for direct unit-test access to the routing
    // logic without spinning up the poller thread.
    void routeToSession(final MatchingEvent event) {
        // Feature 035 / TD-20 — PHASE_CHANGE events arrive on the same
        // shared transport. Decode and update the session-side cache,
        // then short-circuit (no per-session ExecutionReport routing).
        if (event.eventType() == EventType.PHASE_CHANGE.wireValue()) {
            handlePhaseChange(event);
            return;
        }
        int sessionId = (int) (event.orderId() >>> 48);
        SessionHandler handler = activeSessions.get(sessionId);
        if (handler == null && orderContextStore != null && sessionRegistry != null) {
            // ADR 020 — cross-process restart fallback. The orderId
            // upper bits encoded the sessionId allocated to the
            // participant when the order was first submitted; after a
            // process restart the participant logs back in under a
            // fresh sessionId. Recover the participant's stable
            // identity (senderCompID) from the surviving
            // OrderContext, then resolve the live sessionId.
            handler = resolveLiveHandler(event.orderId());
        }
        if (handler != null) {
            handler.processExecReport(event);
        } else if (event.execType() == ExecType.CANCELLED.wireValue()) {
            // Session already disconnected. If this is a CancelAll response,
            // clear the pending gate so the session can reconnect.
            pendingCancelAllRegistry.decrementBySessionId(sessionId);
        }
        // Drop-copy pairing — runs after session-handler routing so the primary
        // ExecutionReport reaches the originating client first. The coordinator
        // pairs both legs of cross-session fills, which the per-SessionHandler
        // pairing in older revisions could not do (each handler only saw one
        // leg). The poller is single-threaded so the coordinator's pending-pair
        // state is safe without synchronization. See
        // {@link TradePairingCoordinator} class javadoc for details.
        if (tradePairingCoordinator != null) {
            tradePairingCoordinator.onEvent(event);
        }
        // Exposure release — runs after session-handler routing so the
        // ExecutionReport is sent before the tracker state changes. The
        // handler is single-threaded (same poller thread) so no locking.
        if (exposureReleaseHandler != null) {
            exposureReleaseHandler.onEvent(event);
        }
        // Position + daily volume tracking — fires on every fill (partial
        // and full), not just terminal events.
        if (positionFillHandler != null) {
            positionFillHandler.onEvent(event);
        }
    }

    /// ADR 020 fallback — resolves the live `SessionHandler` for an
    /// orderId whose encoded sessionId no longer maps to an active
    /// session. Returns `null` when the order is not a known
    /// restart-survivor (no `OrderContext`), the context predates
    /// senderCompID-keyed ownership (no `senderCompID` field), or
    /// the participant has not yet reconnected (`sessionIdForCompId`
    /// returns `-1`).
    ///
    /// Allocation-free: uses existing `HashMap`/`Int2ObjectHashMap`
    /// `get` calls and a single `String` reference comparison.
    /// Called only on the slow path (encoded sessionId did not
    /// resolve), so the steady-state hot path is unaffected.
    private @Nullable SessionHandler resolveLiveHandler(final long orderId) {
        OrderContextStore store = orderContextStore;
        SessionRegistry registry = sessionRegistry;
        if (store == null || registry == null) {
            return null;
        }
        MutableOrderContext ctx = store.findByOrderId(orderId);
        if (ctx == null) {
            return null;
        }
        String compId = ctx.senderCompID();
        if (compId == null) {
            return null;
        }
        int liveSessionId = registry.sessionIdForCompId(compId);
        if (liveSessionId < 0) {
            return null;
        }
        return activeSessions.get(liveSessionId);
    }

    /// Decodes a PHASE_CHANGE event and forwards it to the session
    /// trading-state cache. Encoded by
    /// `InstrumentProcessor.emitPhaseChange`:
    ///   - `orderId` low 32 bits = `instrumentId`
    ///   - `execType` = [TradingState] ordinal
    ///   - `fillPrice` = [AuctionSubPhase] ordinal
    ///   - `fillQuantity` = `auctionUncrossDeadlineNanos`
    ///   - `executionTimestampNs` = transition wall-clock nanos
    private void handlePhaseChange(final MatchingEvent event) {
        if (sessionTradingStateCache == null) {
            return;
        }
        int instrumentId = (int) (event.orderId() & 0xFFFF_FFFFL);
        int stateOrdinal = event.execType();
        int subPhaseOrdinal = (int) event.fillPrice();
        long deadlineNanos = event.fillQuantity();
        long transitionNanos = event.executionTimestampNs();
        TradingState state = TradingState.fromWireValue(stateOrdinal);
        if (state == null) {
            log.warn("PHASE_CHANGE event with invalid TradingState wire value {}", stateOrdinal);
            return;
        }
        AuctionSubPhase subPhase = AuctionSubPhase.fromWireValue(subPhaseOrdinal);
        if (subPhase == null) {
            log.warn("PHASE_CHANGE event with invalid AuctionSubPhase wire value {}", subPhaseOrdinal);
            return;
        }
        sessionTradingStateCache.updateFromPhaseChange(
                instrumentId, state, subPhase, deadlineNanos, transitionNanos);
    }
}
