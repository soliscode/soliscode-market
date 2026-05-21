package com.soliscode.market.api;

import java.nio.ByteBuffer;

/// Used by market-eod to inject EOD_CUT marker frames into the sequencer log. Feature 029.
///
/// The sequencer is the sole writer of the command log. This port provides a narrow
/// escape hatch for the EOD controller to inject a pre-formed frame without going through
/// the standard session-layer command path.
///
/// Thread safety: implementations must be thread-safe. The EOD controller calls
/// `inject()` from the EOD thread; the sequencer processes the frame on its own
/// thread. Implementations use a hand-off queue or direct Chronicle Queue appender.
public interface SequencerInjectionPort {

    /// Injects a pre-formed command frame into the sequencer log.
    ///
    /// The frame must be a valid SBE-encoded `MatchingCommand` (templateId=1)
    /// with `commandType=9` (EOD_CUT). The sequencer assigns a sequence number
    /// and appends the frame to the durable log before returning.
    ///
    /// @param frame the pre-formed command frame; position must be at the start of the payload
    ///
    /// @return the injection result containing the assigned sequence number and status
    InjectionResult inject(ByteBuffer frame);
}
