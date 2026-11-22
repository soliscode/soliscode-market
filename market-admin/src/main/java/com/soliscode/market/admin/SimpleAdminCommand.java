/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.Principal;

/// Mutable builder / value object for AdminCommand instances created by the admin layer.
///
/// Used by AdminRestController and AdminFIXHandler to construct commands before routing.
public class SimpleAdminCommand implements AdminCommand {

    private int commandType;
    private int sessionId;
    private int instrumentId;
    private int firmId;
    private int accountId;
    private long parameter;
    private long correlationId;
    private String configKey = "";
    private long fillId;
    private long correctedPrice;
    private long correctedQty;
    private @Nullable Principal principal;
    private String reason = "";

    /// Creates an empty command for builder-style construction.
    public SimpleAdminCommand() {}

    /// Creates a command with the given type, instrument, and correlation ID.
    ///
    /// @param commandTypeArg the admin command type wire value
    /// @param instrumentIdArg the target instrument ID, or -1 if not applicable
    /// @param correlationIdArg the correlation ID for request-response tracking
    public SimpleAdminCommand(final int commandTypeArg, final int instrumentIdArg, final long correlationIdArg) {
        this.commandType = commandTypeArg;
        this.instrumentId = instrumentIdArg;
        this.correlationId = correlationIdArg;
    }

    /// {@inheritDoc}
    @Override public int commandType()      { return commandType; }
    /// {@inheritDoc}
    @Override public int sessionId()        { return sessionId; }
    /// {@inheritDoc}
    @Override public int instrumentId()     { return instrumentId; }
    /// {@inheritDoc}
    @Override public int firmId()           { return firmId; }
    /// {@inheritDoc}
    @Override public int accountId()        { return accountId; }
    /// {@inheritDoc}
    @Override public long parameter()       { return parameter; }
    /// {@inheritDoc}
    @Override public long correlationId()   { return correlationId; }
    /// {@inheritDoc}
    @Override public String configKey()     { return configKey; }
    /// {@inheritDoc}
    @Override public long fillId()          { return fillId; }
    /// {@inheritDoc}
    @Override public long correctedPrice()  { return correctedPrice; }
    /// {@inheritDoc}
    @Override public long correctedQty()    { return correctedQty; }
    /// {@inheritDoc}
    @Override public @Nullable Principal principal() { return principal; }
    /// {@inheritDoc}
    @Override public String reason()        { return reason; }

    /// Sets the command type.
    ///
    /// @param commandTypeArg the admin command type wire value
    /// @return this instance for chaining
    public SimpleAdminCommand withCommandType(final int commandTypeArg) {
        this.commandType = commandTypeArg; return this;
    }
    /// Sets the session ID.
    ///
    /// @param sessionIdArg the target session ID
    /// @return this instance for chaining
    public SimpleAdminCommand withSessionId(final int sessionIdArg) {
        this.sessionId = sessionIdArg; return this;
    }
    /// Sets the instrument ID.
    ///
    /// @param instrumentIdArg the target instrument ID
    /// @return this instance for chaining
    public SimpleAdminCommand withInstrumentId(final int instrumentIdArg) {
        this.instrumentId = instrumentIdArg; return this;
    }
    /// Sets the firm ID.
    ///
    /// @param firmIdArg the target firm ID
    /// @return this instance for chaining
    public SimpleAdminCommand withFirmId(final int firmIdArg) {
        this.firmId = firmIdArg; return this;
    }
    /// Sets the account ID.
    ///
    /// @param accountIdArg the target account ID
    /// @return this instance for chaining
    public SimpleAdminCommand withAccountId(final int accountIdArg) {
        this.accountId = accountIdArg; return this;
    }
    /// Sets the parameter value.
    ///
    /// @param parameterArg the command parameter
    /// @return this instance for chaining
    public SimpleAdminCommand withParameter(final long parameterArg) {
        this.parameter = parameterArg; return this;
    }
    /// Sets the correlation ID.
    ///
    /// @param correlationIdArg the correlation ID
    /// @return this instance for chaining
    public SimpleAdminCommand withCorrelationId(final long correlationIdArg) {
        this.correlationId = correlationIdArg; return this;
    }
    /// Sets the configuration key for UPDATE_CONFIG commands.
    ///
    /// @param configKeyArg the configuration key
    /// @return this instance for chaining
    public SimpleAdminCommand withConfigKey(final String configKeyArg) {
        this.configKey = configKeyArg != null ? configKeyArg : ""; return this;
    }
    /// Sets the fill ID for BUST_TRADE / CORRECT_TRADE commands.
    ///
    /// @param fillIdArg the fill identity from the original execution report's TradeReportID
    /// @return this instance for chaining
    public SimpleAdminCommand withFillId(final long fillIdArg) {
        this.fillId = fillIdArg; return this;
    }
    /// Sets the corrected price for CORRECT_TRADE commands.
    ///
    /// @param correctedPriceArg the new price (fixed-point × 10,000); 0 means unchanged
    /// @return this instance for chaining
    public SimpleAdminCommand withCorrectedPrice(final long correctedPriceArg) {
        this.correctedPrice = correctedPriceArg; return this;
    }
    /// Sets the corrected quantity for CORRECT_TRADE commands.
    ///
    /// @param correctedQtyArg the new quantity; 0 means unchanged
    /// @return this instance for chaining
    public SimpleAdminCommand withCorrectedQty(final long correctedQtyArg) {
        this.correctedQty = correctedQtyArg; return this;
    }

    /// T-0192: sets the actor who issued the command, for the audit record.
    ///
    /// @param principalArg the principal, or `null` if unknown
    /// @return this command
    public SimpleAdminCommand withPrincipal(final @Nullable Principal principalArg) {
        this.principal = principalArg;
        return this;
    }

    /// T-0192: sets the operator's reason, for the audit record.
    ///
    /// @param reasonArg the reason; `null` is stored as empty
    /// @return this command
    public SimpleAdminCommand withReason(final @Nullable String reasonArg) {
        this.reason = reasonArg == null ? "" : reasonArg;
        return this;
    }
}
