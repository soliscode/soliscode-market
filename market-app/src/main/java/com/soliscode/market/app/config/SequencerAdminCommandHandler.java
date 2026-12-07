/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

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
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.AuctionUncrossDeadlineCalculator;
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
///
/// T-0250 (Feature 016 Rule PH-9): with the venue's schedule ([#setSchedule]), lifting a halt or a
/// suspension (resume, resume-via-auction, unsuspend) puts each instrument into the state its
/// schedule gives for the moment: `CONTINUOUS` in its session (resume-via-auction: the auction, as
/// before), the closing auction call from its pre-close to its closing uncross, `CLOSED` outside
/// its trading hours. An instrument that is not halted or suspended is resumed as before.
public final class SequencerAdminCommandHandler implements AdminCommandHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SequencerAdminCommandHandler.class);
    private static final Duration DEFAULT_APPLY_TIMEOUT = Duration.ofSeconds(2);
    /// `minQuantity` of a resume to the scheduled state; the matching layer's `ScheduleReconcile.RESUME`.
    private static final long RESUME_MARKER = 4L;

    private final AdminCommandProcessor adminCommandProcessor;
    private final SessionTradingStateCache sessionTradingStateCache;
    private final List<Integer> instrumentIds;
    private final Transport<MatchingCommand, MatchingEvent> matchingTransport;
    /// T-0523: the gateway's venue command sender, on a matching cluster.
    private volatile @Nullable VenueCommandSender venueCommands;
    private final Duration applyTimeout;
    private @Nullable TradingSessions sessions;
    private @Nullable VenueClock venueClock;
    private @Nullable AuctionUncrossDeadlineCalculator deadlineCalculator;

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

    /// T-0250 — gives the handler the venue's schedule, so that a resume goes to the state it gives
    /// for the moment. Without it a resume goes to `CONTINUOUS`.
    ///
    /// @param sessionsArg the schedules and the trading calendar
    /// @param venueClockArg the venue clock
    public void setSchedule(final TradingSessions sessionsArg, final VenueClock venueClockArg) {
        this.sessions = sessionsArg;
        this.venueClock = venueClockArg;
        this.deadlineCalculator = new AuctionUncrossDeadlineCalculator(sessionsArg.zone(), venueClockArg);
    }

    @Override
    public AdminResponse handle(final AdminCommand command) {
        int type = command.commandType();
        TradingState target = targetState(type);
        if (target != null && isResume(type) && sessions != null) {
            return resumeToSchedule(command, target);
        }
        if (target != null) {
            long token = sessionTradingStateCache.nextTransitionToken();
            MutableMatchingCommand transition = new MutableMatchingCommand()
                    .commandType(CommandType.STATE_TRANSITION.wireValue())
                    .instrumentId(command.instrumentId())
                    .quantity(target.wireValue())
                    .displayQuantity(AuctionSubPhase.NONE.wireValue() + 1L)
                    .stopPrice(token);
            if (!sendVenueWide(transition)) {
                return queueFull(command, "STATE_TRANSITION");
            }
            List<Integer> refused = applyToSessionCache(command.instrumentId(), target, token);
            if (!refused.isEmpty()) {
                // T-0244: the matching layer refused the transition (the table does not allow it
                // from the state the instrument is in, or the book could not be uncrossed) and
                // announced the state the instrument stays in.
                StringBuilder message = new StringBuilder("not moved to ").append(target).append(':');
                for (final int id : refused) {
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

    private static boolean isResume(final int commandType) {
        return commandType == AdminCommandType.RESUME_INSTRUMENT.wireValue()
                || commandType == AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue()
                || commandType == AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue();
    }

    /// T-0250 — a resume of each instrument (one, or all for −1) to the state its schedule gives
    /// now. An instrument that is not halted or suspended gets `resumeTarget` as before.
    private AdminResponse resumeToSchedule(final AdminCommand command, final TradingState resumeTarget) {
        TradingSessions schedule = sessions;
        VenueClock clock = venueClock;
        AuctionUncrossDeadlineCalculator deadlines = deadlineCalculator;
        if (schedule == null || clock == null || deadlines == null) {
            throw new IllegalStateException("resumeToSchedule without a schedule");
        }
        Instant now = clock.instant();
        List<Integer> ids = command.instrumentId() == -1 ? instrumentIds : List.of(command.instrumentId());
        long token = sessionTradingStateCache.nextTransitionToken();
        List<TradingState> targets = new ArrayList<>();
        for (final int id : ids) {
            TradingState target = sendResume(id, schedule.stateAt(id, now), resumeTarget, token, deadlines);
            if (target == null) {
                return queueFull(command, "STATE_TRANSITION");
            }
            targets.add(target);
        }
        StringBuilder refused = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            int id = ids.get(i);
            TradingState target = targets.get(i);
            if (!applyToSessionCache(id, target, token).isEmpty()) {
                refused.append(" instrument ").append(id).append(" stays ")
                        .append(sessionTradingStateCache.getState(id));
            }
        }
        if (refused.length() > 0) {
            return new SimpleAdminResponse(AdminResponseStatus.INVALID_STATE.wireValue(),
                    command.correlationId(), 0L, "not resumed:" + refused);
        }
        return SimpleAdminResponse.ok(command.correlationId(), 0L);
    }

    /// Sequences the resume of one instrument ([#resumeToSchedule]).
    ///
    /// @return the state it resumes to, or `null` when the matching inbound queue is full
    private @Nullable TradingState sendResume(final int id, final TradingSessions.ScheduledState scheduled,
            final TradingState resumeTarget, final long token, final AuctionUncrossDeadlineCalculator deadlines) {
        TradingState held = sessionTradingStateCache.getState(id);
        boolean stopped = held == TradingState.HALTED || held == TradingState.SUSPENDED;
        // In its session, a resume (and a resume via an auction) goes where it always went.
        boolean asBefore = !stopped || scheduled.state() == TradingState.CONTINUOUS;
        TradingState target = asBefore ? resumeTarget : scheduled.state();
        AuctionSubPhase subPhase = asBefore ? AuctionSubPhase.NONE : scheduled.subPhase();
        LocalTime uncross = scheduled.closingUncross();
        long deadlineNanos = asBefore || uncross == null ? 0L : deadlines.nextClosingUncrossNanos(uncross);
        MutableMatchingCommand transition = new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(id)
                .quantity(target.wireValue())
                .displayQuantity(subPhase.wireValue() + 1L)
                .price(deadlineNanos)
                .minQuantity(asBefore ? 0L : RESUME_MARKER)
                .stopPrice(token);
        if (!matchingTransport.send(transition)) {
            return null;
        }
        LOG.info("Admin resume of instrument {} ({}): to {} ({})", id, held, target, subPhase);
        return target;
    }

    /// T-0523 (ADR 061, sections 1 and 5): on a matching cluster a kill switch, its release and a
    /// venue-wide state change go through the gateway's venue command sender (an id, applied once in each
    /// shard, taken up by the gateway's next instance); every other command, and every command off a
    /// cluster, as before.
    ///
    /// @param venueCommandsArg the sender, or `null` for none
    public void setVenueCommands(final @Nullable VenueCommandSender venueCommandsArg) {
        this.venueCommands = venueCommandsArg;
    }

    private boolean sendVenueWide(final MutableMatchingCommand command) {
        VenueCommandSender venue = venueCommands;
        if (venue != null && venue.onCluster()
                && VenueCommandIds.isVenueCommand(command.commandType(), command.instrumentId())) {
            return venue.send(command) > 0L;
        }
        return matchingTransport.send(command);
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
        if (!sendVenueWide(kill)) {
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
        for (final int id : ids) {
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
