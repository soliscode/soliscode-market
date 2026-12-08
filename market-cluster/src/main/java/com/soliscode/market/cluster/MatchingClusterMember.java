/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.jspecify.annotations.Nullable;

/// ADR 041 — one member of a shard's matching cluster ([ShardMember]) running the
/// [MatchingClusteredService]. T-0616: matching's entry point: its [Recording] names the venue
/// factory of the second service that fills a gap in the output recording, which [#launch] gives the
/// service.
///
/// Thread safety: [#close] may be called from any thread, and more than once.
public final class MatchingClusterMember extends ShardMember<MatchingClusteredService> {

    /// T-0533: how a member records its output.
    ///
    /// @param replicaFactory builds the second venue that fills a gap in the recording, as the
    ///        member's own venue was built and sharing nothing with it; `null` if there is none (a
    ///        gap is then not filled, and the recorder reports it)
    /// @param pruneIntervalNanos how often the member prunes its log, never past the snapshot that
    ///        the recording needs; 0 for never
    /// @param termLength the term length of the recording's stream ([OutputRecording#TERM_LENGTH]);
    ///        half of it is how far the service can be ahead of the archive before an offer fails
    /// @param logTermLength the term length of the cluster's log ([#LOG_TERM_LENGTH]). A smaller one
    ///        is also the length of the archive's segment files, so that a test can prune a short log
    /// @param outputRetentionNanos T-0524 (ADR 063, section 5): how long the output recording is kept; 0 for ever
    public record Recording(MatchingVenue.@Nullable Factory replicaFactory, long pruneIntervalNanos,
            int termLength, int logTermLength, long outputRetentionNanos) {

        /// The term length of the cluster's log.
        public static final int LOG_TERM_LENGTH = ShardMember.Recording.LOG_TERM_LENGTH;

        /// No second venue and no pruning.
        public static final Recording NONE = new Recording(null, 0L, OutputRecording.TERM_LENGTH, LOG_TERM_LENGTH, 0L);

        /// A recording with the stream's usual term length.
        ///
        /// @param factory builds the second venue, or `null`
        /// @param pruneNanos how often the member prunes its log; 0 for never
        /// @return the settings
        public static Recording of(final MatchingVenue.@Nullable Factory factory, final long pruneNanos) {
            return of(factory, pruneNanos, 0L);
        }

        /// T-0524: a recording with the stream's usual term length and a retention of the output.
        ///
        /// @param factory builds the second venue, or `null`
        /// @param pruneNanos how often the member prunes its log; 0 for never
        /// @param retentionNanos how long the output recording is kept; 0 for ever
        /// @return the settings
        public static Recording of(final MatchingVenue.@Nullable Factory factory, final long pruneNanos,
                final long retentionNanos) {
            return new Recording(factory, pruneNanos, OutputRecording.TERM_LENGTH, LOG_TERM_LENGTH, retentionNanos);
        }

        /// T-0616: the shard's settings: a gap is filled if there is a factory.
        ///
        /// @return the settings
        ShardMember.Recording toShard() {
            return new ShardMember.Recording(replicaFactory != null, pruneIntervalNanos, termLength, logTermLength,
                    outputRetentionNanos);
        }
    }

    private MatchingClusterMember(final Spec spec, final MatchingClusteredService service,
            final Recording recording) {
        super(spec, service, recording.toShard());
    }

    /// Starts a member whose output recording has no second venue to fill a gap with, and whose log
    /// is not pruned.
    ///
    /// @param spec how it runs
    /// @param service its service
    /// @return the running member
    public static MatchingClusterMember launch(final Spec spec, final MatchingClusteredService service) {
        return launch(spec, service, Recording.NONE);
    }

    /// Starts a member.
    ///
    /// @param spec how it runs
    /// @param service its service
    /// @param recording how it records its output (T-0533)
    /// @return the running member
    public static MatchingClusterMember launch(final Spec spec, final MatchingClusteredService service,
            final Recording recording) {
        service.replicaFactory(recording.replicaFactory());
        MatchingClusterMember member = new MatchingClusterMember(spec, service, recording);
        member.start();
        return member;
    }
}
