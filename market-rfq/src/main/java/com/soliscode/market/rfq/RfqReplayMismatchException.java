/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.io.Serial;

/// ADR 065 (T-0310, section 5): a start refused: the replay of the RFQ command log does not match the RFQ
/// event journal (an event differs, or the journal holds events past the replay's end). The journal is not
/// changed; the operator can move the RFQ directories away.
public final class RfqReplayMismatchException extends IllegalStateException {

    @Serial
    private static final long serialVersionUID = 1L;

    /// Creates the refusal.
    ///
    /// @param message what differs: the command and the event
    public RfqReplayMismatchException(final String message) {
        super(message);
    }
}
