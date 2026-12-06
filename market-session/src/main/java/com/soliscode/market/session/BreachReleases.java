/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.BreachLimit;

/// T-0587 (ADR 059, section 4) — where the admin command `BREACH_RELEASE` goes in a session process:
/// the decider ([BreachDecider]) where this process decides breach levels, else [#NOT_DECIDER], which
/// refuses it with a text that names the decider.
@FunctionalInterface
public interface BreachReleases {

    /// The text of a release refused by a process that does not decide breach levels.
    String NOT_DECIDER_TEXT = "BREACH_RELEASE is served by the deciding gateway, gateway 1: this gateway does not "
            + "decide breach levels";

    /// A process that does not decide breach levels: every release is refused.
    BreachReleases NOT_DECIDER = (firm, limit) -> new Outcome(false, NOT_DECIDER_TEXT);

    /// What a release did.
    ///
    /// @param served whether the decider served it
    /// @param text what it did, or why it was refused
    record Outcome(boolean served, String text) {
    }

    /// Clears every `operator` level of a firm and limit (and a state held under another list), then
    /// evaluates the firm again and sends its new state.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @return what was done
    Outcome release(int firm, BreachLimit limit);
}
