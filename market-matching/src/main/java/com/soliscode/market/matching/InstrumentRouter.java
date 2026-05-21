package com.soliscode.market.matching;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;

/// Routes sequenced commands to the owning `InstrumentProcessor` or
/// `AdminCommandProcessor`.
///
/// Strips the sequence header from a sequenced command frame and routes the payload
/// to the appropriate handler based on frame type and commandType field.
///
/// Dispatch rules (in order):
///
///   - AdminCommand frames (templateId=7) -> `AdminCommandProcessor` (singleton)
///   - CANCEL_ALL (4), KILL_SWITCH_* (6,7,8) -> fan out to all `InstrumentProcessor`s
///   - StateTransition (5) -> specific processor or all when instrumentId == -1
///   - Otherwise -> `processors[instrumentId % poolSize]`
///
///
///
/// Thread safety: NOT thread-safe. Called from one matching thread per shard.
public final class InstrumentRouter {

    private final InstrumentProcessor[] processors;
    private final AdminCommandProcessor adminCommandProcessor;
    private final int poolSize;

    /// Creates a router for dispatching commands to processors.
    ///
    /// @param processorsArg the instrument processors (indexed by shard)
    /// @param adminCommandProcessorArg the admin command handler
    public InstrumentRouter(final InstrumentProcessor[] processorsArg,
                            final AdminCommandProcessor adminCommandProcessorArg) {
        this.processors = processorsArg;
        this.adminCommandProcessor = adminCommandProcessorArg;
        this.poolSize = processorsArg.length;
    }

    /// Routes a sequenced matching command.
    ///
    /// @param seqNo the assigned sequence number
    /// @param command the decoded command
    public void route(final long seqNo, final MatchingCommand command) {
        int commandType = command.commandType();

        // Fan-out commands
        if (commandType == CommandType.CANCEL_ALL.wireValue()
                || commandType == CommandType.CANCEL_ALL_DAY.wireValue()
                || commandType == CommandType.KILL_SWITCH_SESSION.wireValue()
                || commandType == CommandType.KILL_SWITCH_FIRM.wireValue()
                || commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()
                || commandType == CommandType.RESET.wireValue()) {
            for (InstrumentProcessor processor : processors) {
                if (processor != null) {
                    processor.processCommand(seqNo, command);
                }
            }
            return;
        }

        // StateTransition — specific or all
        if (commandType == CommandType.STATE_TRANSITION.wireValue()) {
            int instrumentId = command.instrumentId();
            if (instrumentId == -1) {
                for (InstrumentProcessor processor : processors) {
                    if (processor != null) {
                        processor.processCommand(seqNo, command);
                    }
                }
            } else {
                int idx = instrumentId % poolSize;
                if (processors[idx] != null) {
                    processors[idx].processCommand(seqNo, command);
                }
            }
            return;
        }

        // Normal per-instrument routing
        int instrumentId = command.instrumentId();
        int idx = Math.abs(instrumentId % poolSize);
        if (processors[idx] != null) {
            processors[idx].processCommand(seqNo, command);
        }
    }

    /// Routes a sequenced admin command.
    ///
    /// @param seqNo the assigned sequence number
    /// @param command the decoded admin command
    public void routeAdmin(final long seqNo, final AdminCommand command) {
        adminCommandProcessor.onCommand(seqNo, command);
    }

    /// Enables or disables recovery mode on all processors.
    /// Called by `MatchingRecoveryCoordinator` around log replay so that
    /// event-log writes (which must run on the matching thread) are skipped
    /// while replay executes on the Spring initialization thread.
    ///
    /// @param enabled `true` before replay; `false` after replay completes
    public void setRecoveryMode(final boolean enabled) {
        for (InstrumentProcessor processor : processors) {
            if (processor != null) {
                processor.setRecoveryMode(enabled);
            }
        }
    }
}
