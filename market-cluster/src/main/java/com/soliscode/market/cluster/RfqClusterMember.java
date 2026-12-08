/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

/// T-0614 (ADR 066, section 7): a member of RFQ's cluster: the shard's member ([ShardMember]) running the
/// [RfqClusteredService], with its recorder. RFQ's output recording is never pruned or trimmed (ADR 066,
/// section 3), and the recorder fills a gap with a detached copy of the service.
public final class RfqClusterMember extends ShardMember<RfqClusteredService> {

    /// RFQ's recording: gaps filled, no pruning, no retention.
    static final ShardMember.Recording RECORDING = new ShardMember.Recording(true, 0L, OutputRecording.TERM_LENGTH,
            ShardMember.Recording.LOG_TERM_LENGTH, 0L);

    private RfqClusterMember(final Spec spec, final RfqClusteredService service) {
        super(spec, service, RECORDING);
    }

    /// Launches a member and starts its recorder.
    ///
    /// @param spec how it runs
    /// @param service its service
    /// @return the member
    public static RfqClusterMember launch(final Spec spec, final RfqClusteredService service) {
        RfqClusterMember member = new RfqClusterMember(spec, service);
        member.start();
        return member;
    }
}
