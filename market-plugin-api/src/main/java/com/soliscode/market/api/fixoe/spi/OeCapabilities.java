/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.util.Objects;
import java.util.Set;

/// Declares which order-entry application message types a dialect plugin supports
/// (F-040 Rule CAP-1). The platform routes/rejects by capability rather than by
/// trial decode — an inbound message type the bound dialect does not support is
/// rejected cleanly (Rule DEC-4 / CAP-2) instead of being mis-decoded.
///
/// MsgType keys are the FIX `MsgType (35)` string values (e.g. `D`, `F`, `G`,
/// `q` inbound; `8`, `9`, `j` outbound).
///
/// @param inboundMsgTypes  the inbound application MsgTypes this plugin decodes
/// @param outboundMsgTypes the outbound application MsgTypes this plugin encodes
/// @param throttleExtension whether this plugin has the FIX throttle extension
///        ([OeFixFormatPlugin#throttleExtension()], Rule CAP-3)
public record OeCapabilities(Set<String> inboundMsgTypes, Set<String> outboundMsgTypes,
        boolean throttleExtension) {

    /// Compact constructor — defensively copies to immutable sets.
    public OeCapabilities {
        Objects.requireNonNull(inboundMsgTypes, "inboundMsgTypes");
        Objects.requireNonNull(outboundMsgTypes, "outboundMsgTypes");
        inboundMsgTypes = Set.copyOf(inboundMsgTypes);
        outboundMsgTypes = Set.copyOf(outboundMsgTypes);
    }

    /// Returns whether this plugin decodes the given inbound application MsgType.
    ///
    /// @param msgType FIX `MsgType (35)` string
    /// @return whether this plugin decodes the given inbound application MsgType
    public boolean supportsInbound(final String msgType) {
        return inboundMsgTypes.contains(msgType);
    }

    /// Returns whether this plugin encodes the given outbound application MsgType.
    ///
    /// @param msgType FIX `MsgType (35)` string
    /// @return whether this plugin encodes the given outbound application MsgType
    public boolean supportsOutbound(final String msgType) {
        return outboundMsgTypes.contains(msgType);
    }
}
