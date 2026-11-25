/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import uk.co.real_logic.artio.builder.AbstractLogonEncoder;
import uk.co.real_logic.artio.builder.AbstractLogoutEncoder;
import uk.co.real_logic.artio.fixt.builder.LogonEncoder;
import uk.co.real_logic.artio.session.SessionCustomisationStrategy;

/// T-0034 / ADR-034 — stamps `DefaultApplVerID (1137)` on the **acceptor's**
/// FIXT.1.1 Logon reply.
///
/// FIXT.1.1 requires `DefaultApplVerID` on every Logon, including the acceptor's
/// reply to an inbound client Logon. Artio's gateway builds that reply with the
/// FIXT [LogonEncoder] but does not populate `DefaultApplVerID` itself
/// (`LogonEncoder.encode` then fails with `Missing Field: DefaultApplVerID`),
/// so the venue must supply it via the engine's
/// [SessionCustomisationStrategy]. The MD library is given the same strategy
/// (T-0455): a session the library holds writes its own Logons, such as the
/// reply to a `ResetSeqNumFlag (141) = Y` Logon, with the library's strategy,
/// not the engine's. This strategy sets the venue's negotiated
/// application version on FIXT reply Logons only; FIX 4.4 reply Logons use a
/// different (non-FIXT) encoder and are left untouched.
///
/// **Single-dialect scope.** The value is the venue's single FIXT application
/// version (e.g. `9` for FIX 5.0 SP2), resolved at boot from the loaded FIXT
/// plugins. A venue running multiple FIXT dialects with *different* `ApplVerID`s
/// on one MD acceptor is out of ADR-034 scope (the acceptor reply can carry only
/// one default); `MdFixConfiguration` logs a warning and picks one
/// deterministically in that case.
public final class MdFixtLogonCustomisationStrategy implements SessionCustomisationStrategy {

    private static final Logger LOG =
            LoggerFactory.getLogger(MdFixtLogonCustomisationStrategy.class);

    private final String defaultApplVerId;

    /// Creates the strategy.
    ///
    /// @param defaultApplVerIdArg the FIX `ApplVerID` value to stamp on FIXT
    ///                            reply Logons (e.g. `"9"`)
    public MdFixtLogonCustomisationStrategy(final String defaultApplVerIdArg) {
        this.defaultApplVerId = Objects.requireNonNull(defaultApplVerIdArg, "defaultApplVerId");
    }

    @Override
    public void configureLogon(final AbstractLogonEncoder logon, final long sessionId) {
        if (logon instanceof LogonEncoder fixtLogon && !fixtLogon.hasDefaultApplVerID()) {
            fixtLogon.defaultApplVerID(defaultApplVerId);
            LOG.debug("Stamped DefaultApplVerID={} on FIXT.1.1 acceptor Logon reply: sessionId={}",
                    defaultApplVerId, sessionId);
        }
    }

    @Override
    public void configureLogout(final AbstractLogoutEncoder logout, final long sessionId) {
        // No customisation required for Logout.
    }
}
