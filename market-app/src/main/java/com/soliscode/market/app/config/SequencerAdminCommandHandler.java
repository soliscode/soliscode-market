package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.admin.SimpleAdminResponse;
import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandHandler;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// The "sequencer" admin target (T-0190): turns the admin commands that change matching state into
/// **sequenced matching commands**, so they are applied on the matching thread, written to the
/// command log (and so replayed on recovery), and reported on the event log:
///
/// - instrument halt / resume / resume-auction / suspend / unsuspend / trigger-intraday-auction →
///   `STATE_TRANSITION` for the instrument (−1 = all), which emits `PHASE_CHANGE`;
/// - kill switch session / firm / account → `KILL_SWITCH_*`, which cancels the target's orders on
///   every instrument and emits `KILL_SWITCH_ACK`;
/// - unblock (`UNBLOCK_TARGET`, after the session layer has lifted the block) →
///   `KILL_SWITCH_RELEASE`, acknowledged the same way.
///
/// Before T-0190 these were applied directly on the caller's (HTTP) thread through
/// `AdminCommandProcessor` — touching matching state off the matching thread, leaving no command-log
/// or event-log record, and (per-shard state, #202) dropping halts of most instruments.
///
/// The session trading-state cache is updated before `handle` returns, so pre-trade checks gate
/// the next order at once. The cache also follows the matching layer's `PHASE_CHANGE` stream, so a
/// plain synchronous write could be overwritten by a stale, still-queued `PHASE_CHANGE` (e.g. a
/// halt's arriving after the resume was mirrored). Instead each transition carries a token that the
/// matching layer echoes on its `PHASE_CHANGE`; the handler waits until the feed has applied it —
/// and so every earlier one. Without a feed in this JVM, or if the wait times out, the target state
/// is written directly as before.
/// Other sequencer commands (bust / correct / config update) keep the `AdminCommandProcessor` path.
public final class SequencerAdminCommandHandler implements AdminCommandHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SequencerAdminCommandHandler.class);
    private static final Duration DEFAULT_APPLY_TIMEOUT = Duration.ofSeconds(2);

    private final AdminCommandProcessor adminCommandProcessor;
    private final SessionTradingStateCache sessionTradingStateCache;
    private final List<Integer> instrumentIds;
    private final Transport<MatchingCommand, MatchingEvent> matchingTransport;
    private final Duration applyTimeout;
    /// Transition tokens; seeded from the clock so they keep increasing across restarts of this
    /// handler while the session cache lives on.
    private final AtomicLong nextToken = new AtomicLong(RealTime.millis() * 1_000L);

    /// Creates the handler.
    ///
    /// @param adminCommandProcessorArg applies the admin commands that are not sequenced
    /// @param sessionTradingStateCacheArg the session-layer trading state, mirrored synchronously
    /// @param instrumentIdsArg the configured instruments (for "all instruments" commands)
    /// @param matchingTransportArg the session-side matching transport commands are sequenced on
    public SequencerAdminCommandHandler(final AdminCommandProcessor adminCommandProcessorArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final List<Integer> instrumentIdsArg,
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg) {
        this(adminCommandProcessorArg, sessionTradingStateCacheArg, instrumentIdsArg, matchingTransportArg,
                DEFAULT_APPLY_TIMEOUT);
    }

    /// Creates the handler with an explicit wait for the matching layer to apply a transition.
    ///
    /// @param adminCommandProcessorArg applies the admin commands that are not sequenced
    /// @param sessionTradingStateCacheArg the session-layer trading state
    /// @param instrumentIdsArg the configured instruments (for "all instruments" commands)
    /// @param matchingTransportArg the session-side matching transport commands are sequenced on
    /// @param applyTimeoutArg how long to wait for a transition's `PHASE_CHANGE`
    SequencerAdminCommandHandler(final AdminCommandProcessor adminCommandProcessorArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final List<Integer> instrumentIdsArg,
            final Transport<MatchingCommand, MatchingEvent> matchingTransportArg,
            final Duration applyTimeoutArg) {
        this.adminCommandProcessor = adminCommandProcessorArg;
        this.sessionTradingStateCache = sessionTradingStateCacheArg;
        this.instrumentIds = List.copyOf(instrumentIdsArg);
        this.matchingTransport = matchingTransportArg;
        this.applyTimeout = applyTimeoutArg;
    }

    @Override
    public AdminResponse handle(final AdminCommand command) {
        int type = command.commandType();
        TradingState target = targetState(type);
        if (target != null) {
            long token = nextToken.incrementAndGet();
            MutableMatchingCommand transition = new MutableMatchingCommand()
                    .commandType(CommandType.STATE_TRANSITION.wireValue())
                    .instrumentId(command.instrumentId())
                    .quantity(target.wireValue())
                    .displayQuantity(AuctionSubPhase.NONE.wireValue() + 1L)
                    .stopPrice(token);
            if (!matchingTransport.send(transition)) {
                return queueFull(command, "STATE_TRANSITION");
            }
            List<Integer> refused = applyToSessionCache(command.instrumentId(), target, token);
            if (!refused.isEmpty()) {
                // T-0244: the matching layer refused the transition (the table does not allow it
                // from the state the instrument is in, or the book could not be uncrossed) and
                // announced the state the instrument stays in.
                StringBuilder message = new StringBuilder("not moved to ").append(target).append(':');
                for (int id : refused) {
                    message.append(" instrument ").append(id).append(" stays ")
                            .append(sessionTradingStateCache.getState(id));
                }
                return new SimpleAdminResponse(AdminResponseStatus.INVALID_STATE.wireValue(),
                        command.correlationId(), 0L, message.toString());
            }
            return SimpleAdminResponse.ok(command.correlationId(), 0L);
        }
        KillSwitchScope killScope = KillSwitchScope.ofKillSwitch(type);
        if (killScope != null) {
            // The matching command types differ from the admin ones (admin 7/8/9, matching 6/7/8).
            int matchingType = switch (killScope) {
                case SESSION -> CommandType.KILL_SWITCH_SESSION.wireValue();
                case FIRM -> CommandType.KILL_SWITCH_FIRM.wireValue();
                case ACCOUNT -> CommandType.KILL_SWITCH_ACCOUNT.wireValue();
            };
            return sequence(command, matchingType, killScope, 0L, "KILL_SWITCH");
        }
        if (type == AdminCommandType.UNBLOCK_TARGET.wireValue()) {
            KillSwitchScope scope = KillSwitchScope.fromWireValue(command.parameter());
            if (scope == null) {
                return SimpleAdminResponse.badRequest(command.correlationId(),
                        "UNBLOCK_TARGET without a kill-switch scope");
            }
            return sequence(command, CommandType.KILL_SWITCH_RELEASE.wireValue(), scope,
                    scope.wireValue(), "KILL_SWITCH_RELEASE");
        }
        adminCommandProcessor.onCommand(0L, command);
        return SimpleAdminResponse.ok(command.correlationId(), 0L);
    }

    private AdminResponse sequence(final AdminCommand command, final int commandType,
            final KillSwitchScope scope, final long quantity, final String label) {
        MutableMatchingCommand kill = new MutableMatchingCommand()
                .commandType(commandType)
                .instrumentId(-1)
                .quantity(quantity);
        switch (scope) {
            case SESSION -> kill.sessionId(command.sessionId());
            case FIRM -> kill.firmId(command.firmId());
            case ACCOUNT -> kill.accountId(command.accountId());
        }
        if (!matchingTransport.send(kill)) {
            return queueFull(command, label);
        }
        return SimpleAdminResponse.ok(command.correlationId(), 0L);
    }

    /// Waits for the matching layer's answer to a transition and returns the instruments for
    /// which it was refused: those the matching layer announced, under the transition's token,
    /// in another state than the target.
    private List<Integer> applyToSessionCache(final int instrumentId, final TradingState target,
            final long token) {
        List<Integer> ids = instrumentId == -1 ? instrumentIds : List.of(instrumentId);
        List<Integer> refused = new ArrayList<>();
        boolean fed = sessionTradingStateCache.hasPhaseChangeFeed();
        for (int id : ids) {
            if (fed && sessionTradingStateCache.awaitTransitionToken(id, token, applyTimeout)) {
                // The matching layer's PHASE_CHANGE is in the cache.
                if (sessionTradingStateCache.getState(id) != target) {
                    refused.add(id);
                }
                continue;
            }
            if (fed) {
                LOG.warn("PHASE_CHANGE for admin transition of instrument {} to {} not seen within {};"
                        + " writing the session cache directly", id, target, applyTimeout);
            }
            sessionTradingStateCache.setState(id, target);
        }
        return refused;
    }

    private static AdminResponse queueFull(final AdminCommand command, final String label) {
        LOG.error("Admin {} not sequenced: matching inbound queue full (commandType={}, correlationId={})",
                label, command.commandType(), command.correlationId());
        return SimpleAdminResponse.error(command.correlationId(), "Matching inbound queue full");
    }

    /// The trading state an instrument admin command moves to; `null` for other commands.
    ///
    /// @param commandType an `AdminCommandType` wire value
    /// @return the target state, or `null`
    static @Nullable TradingState targetState(final int commandType) {
        if (commandType == AdminCommandType.HALT_INSTRUMENT.wireValue()) {
            return TradingState.HALTED;
        } else if (commandType == AdminCommandType.RESUME_INSTRUMENT.wireValue()
                || commandType == AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue()) {
            return TradingState.CONTINUOUS;
        } else if (commandType == AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue()) {
            return TradingState.OPENING_AUCTION;
        } else if (commandType == AdminCommandType.SUSPEND_INSTRUMENT.wireValue()) {
            return TradingState.SUSPENDED;
        } else if (commandType == AdminCommandType.TRIGGER_INTRADAY_AUCTION.wireValue()) {
            return TradingState.INTRADAY_AUCTION;
        }
        return null;
    }
}
