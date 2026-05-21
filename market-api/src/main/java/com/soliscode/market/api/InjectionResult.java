package com.soliscode.market.api;

/// Result returned by SequencerInjectionPort.inject().
///
/// @param sequenceNumber the sequence number assigned to the injected frame
/// @param status injection status: 0=OK, 1=Error, 2=NotLeader
public record InjectionResult(long sequenceNumber, int status) {
    public static final int STATUS_OK = 0;
    public static final int STATUS_ERROR = 1;
    public static final int STATUS_NOT_LEADER = 2;
}
