/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;

/// T-0311 (RQ-11, Feature 011 design "Dealer selection"): the rules on which dealer firms a request may
/// ask, as [RfqProcessor] applies them when an RFQ opens. Stateless.
final class DealerChoice {

    private DealerChoice() {
    }

    /// T-0313: the Text of a refusal for want of dealers under `ANONYMOUS`.
    static String tooFewForAnonymity(final int firms, final int min) {
        return "Too few dealers for an anonymous request: " + firms + " can be asked, at least " + min
            + " are needed";
    }

    /// T-0311: whether the requester may name the firm: a dealer firm, not the requester's own, and
    /// allowed by the requester's relationships.
    static boolean mayAsk(final int firm, final int requesterFirm, final DealerPolicy policy) {
        return firm != DealerPolicy.NO_FIRM && firm != requesterFirm && policy.isDealerFirm(firm)
            && policy.mayAsk(requesterFirm, firm);
    }

    /// T-0311: whether the firm has a dealer on the instrument's list.
    static boolean hasListedDealer(final int firm, final int[] dealers, final DealerPolicy policy) {
        for (final int dealer : dealers) {
            if (policy.firmOf(dealer) == firm) {
                return true;
            }
        }
        return false;
    }

    /// T-0311: whether the request names the firm.
    static boolean isNamed(final RfqCommand command, final int firm) {
        if (firm == DealerPolicy.NO_FIRM) {
            return false;
        }
        for (int i = 0; i < command.namedDealerCount(); i++) {
            if (command.namedDealer(i) == firm) {
                return true;
            }
        }
        return false;
    }
}
