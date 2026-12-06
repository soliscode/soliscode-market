/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.BreachLimit;

/// T-0587 (ADR 059, section 4) — where the admin command `BREACH_RELEASE` goes in a session process:
/// the decider ([BreachDecider]) where this process decides breach levels; on a matching cluster
/// (T-0588) a release queued for shard 0 and the deciding replica; else [#NOT_DECIDER], which refuses
/// it.
@FunctionalInterface
public interface BreachReleases {

    /// The text of a release refused by a process that does not decide breach levels.
    String NOT_DECIDER_TEXT = "BREACH_RELEASE is served by a session process (a gateway): this process neither "
            + "decides breach levels nor sends releases to the deciding replica";

    /// A process that does not decide breach levels: every release is refused.
    BreachReleases NOT_DECIDER = (firm, limit) -> new Outcome(false, NOT_DECIDER_TEXT);

    /// What a release did.
    ///
    /// @param served whether the decider served it, or (T-0588, `queued`) it was queued for the decider
    /// @param text what it did, or why it was refused
    /// @param queued T-0588 (ADR 060, section 4): the release goes to a decider elsewhere (a matching
    ///        cluster's deciding replica, through shard 0): `served` says whether it was queued, and
    ///        nothing here says what it did
    record Outcome(boolean served, String text, boolean queued) {

        /// An outcome of a decider in this process.
        ///
        /// @param servedArg whether the decider served it
        /// @param textArg what it did, or why it was refused
        public Outcome(final boolean servedArg, final String textArg) {
            this(servedArg, textArg, false);
        }
    }

    /// Clears every `operator` level of a firm and limit (and a state held under another list), then
    /// evaluates the firm again and sends its new state.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @return what was done
    Outcome release(int firm, BreachLimit limit);
}
