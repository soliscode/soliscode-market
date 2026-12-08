/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.cluster.ClientBlockReader;
import com.soliscode.market.cluster.MatchingEventReader;
import com.soliscode.market.cluster.MemberRecordings;
import com.soliscode.market.cluster.OutputRecordingException;
import com.soliscode.market.cluster.OutputRecordingReader;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import io.aeron.exceptions.AeronException;

/// T-0539 (ADR 055, section 2) — reads one shard for a replica, from a member that is not the
/// shard's leader.
///
/// **The rule:** the member with the highest id that is not the leader, whose archive answers, and
/// whose recording holds the replica's place. Every replica has the same rule, so they read the
/// same follower and leave the other one unloaded. The rule is applied when the reader has no
/// member, when its member becomes the leader or stops answering, and again every ten seconds, so
/// that a reader which left the rule's member goes back to it.
///
/// A member that cannot serve the reader is passed by. If none can, the reader waits and says why;
/// it never reads the leader of a shard with several members. An error of the recording itself
/// (another log, a place ahead of a fork, a refused entry) is thrown: the replica stops.
///
/// Thread safety: none; the replica's applying thread.
final class ShardReader implements AutoCloseable {

    /// Why a reader is not reading.
    enum Waiting {
        /// It is reading.
        NO,
        /// The shard's leader is not known yet.
        NO_LEADER,
        /// No member that is not the leader answers, names its log's recording and holds the place.
        NO_MEMBER,
        /// The member that is read has not recorded the replica's place yet: its recording ends
        /// before it. The reader has found nothing to apply, and has verified nothing.
        PLACE_AHEAD
    }

    private static final Logger LOG = LoggerFactory.getLogger(ShardReader.class);
    private static final long RULE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long PASS_OVER_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long ARCHIVE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int MAX_HELD = 4096;
    private static final int STREAMS_PER_SHARD = 4;
    private static final int FIRST_STREAM = 4220;
    private static final int NONE = -1;
    private static final int RESPONSE_STREAM = 4400;
    private static final int MAX_MEMBERS = 16;
    /// T-0599: the entry given with each record of a reader that does not read the log.
    private static final ClientBlockReader.Entry NO_ENTRY = new ClientBlockReader.Entry(0, 0, 0, 0L, 0, null);

    private final int shard;
    private final ShardSource source;
    private final Aeron aeron;
    private final String replayChannel;
    private final String responseChannel;
    private final long logReadIntervalNanos;
    private final IntSupplier leader;
    private final Supplier<@Nullable Place> place;
    private final OutputRecordingReader.BlockHandler handler;
    private final Listener listener;
    /// T-0599: whether the log is read for each record's client block.
    private final boolean blocks;
    /// T-0524: a consumer's rules (ADR 063, section 1), or the replica's.
    private final Rules rules;

    private @Nullable AeronArchive archive;
    private @Nullable OutputRecordingReader reader;
    private int member = NONE;
    private long nextRuleNanos;
    private long nextChooseNanos;
    private Waiting waiting = Waiting.NO_LEADER;
    private String waitingFor = "the shard's leader is not known yet";
    private long moves;
    private long endWhenOpened = NONE;
    private boolean placeAhead;
    private boolean placeFound;
    private @Nullable Place failedAt;
    private int failures;
    private String lastFailure = "";
    private long lastNow;
    /// For each member, until when it is passed over: its replay failed, though its archive answers.
    private final long[] passedOverUntil;
    private boolean caughtUp;
    private boolean opened;
    private int behind;
    private long behindFirst;
    private @Nullable Place behindPlace;
    private boolean everyMemberBehind;

    /// Told what the reader finds when it opens a recording.
    interface Listener {

        /// A reader with no place opened a recording.
        ///
        /// @param shard the shard
        /// @param firstRecordNumber the number of the recording's first record, 0 if it holds none
        void startedAt(int shard, long firstRecordNumber);
    }

    /// Creates the reader. It opens nothing until [#doWork].
    ///
    /// @param shardArg the shard
    /// @param sourceArg where the shard's members are
    /// @param aeronArg the replica's Aeron client
    /// @param settings the replica's settings
    /// @param leaderArg the shard's leader, or [LeaderWatch#UNKNOWN]
    /// @param placeArg the place of the last record applied in the shard, or `null`
    /// @param handlerArg applies the records
    /// @param listenerArg told where a reader with no place started
    ShardReader(final int shardArg, final ShardSource sourceArg, final Aeron aeronArg,
            final ReplicaSettings settings, final IntSupplier leaderArg, final Supplier<@Nullable Place> placeArg,
            final OutputRecordingReader.BlockHandler handlerArg, final Listener listenerArg) {
        this(shardArg, sourceArg, aeronArg, new Endpoints(settings.replayEndpoint(), settings.archiveResponseEndpoint(),
                settings.logReadInterval(), true), leaderArg, placeArg, handlerArg, listenerArg);
    }

    /// Creates a reader with its endpoints. It opens nothing until [#doWork].
    ///
    /// @param shardArg the shard
    /// @param sourceArg where the shard's members are
    /// @param aeronArg the reader's Aeron client
    /// @param endpoints its endpoints, and whether it reads blocks
    /// @param leaderArg the shard's leader, or [LeaderWatch#UNKNOWN]
    /// @param placeArg the place of the last record applied in the shard, or `null`
    /// @param handlerArg applies the records
    /// @param listenerArg told where a reader with no place started
    ShardReader(final int shardArg, final ShardSource sourceArg, final Aeron aeronArg, final Endpoints endpoints,
            final IntSupplier leaderArg, final Supplier<@Nullable Place> placeArg,
            final OutputRecordingReader.BlockHandler handlerArg, final Listener listenerArg) {
        this(shardArg, sourceArg, aeronArg, endpoints, Rules.REPLICA, leaderArg, placeArg, handlerArg, listenerArg);
    }

    /// T-0524: creates a reader with a consumer's rules. It opens nothing until [#doWork].
    ///
    /// @param shardArg the shard
    /// @param sourceArg where the shard's members are
    /// @param aeronArg the reader's Aeron client
    /// @param endpoints its endpoints, and whether it reads blocks
    /// @param rulesArg the consumer's rules
    /// @param leaderArg the shard's leader, or [LeaderWatch#UNKNOWN]
    /// @param placeArg the place of the last record given in the shard, or `null` before the first
    /// @param handlerArg applies the records
    /// @param listenerArg told where a reader with no place started
    ShardReader(final int shardArg, final ShardSource sourceArg, final Aeron aeronArg, final Endpoints endpoints,
            final Rules rulesArg, final IntSupplier leaderArg, final Supplier<@Nullable Place> placeArg,
            final OutputRecordingReader.BlockHandler handlerArg, final Listener listenerArg) {
        this.rules = rulesArg;
        this.shard = shardArg;
        this.source = sourceArg;
        this.aeron = aeronArg;
        this.replayChannel = "aeron:udp?endpoint=" + endpoints.replayEndpoint();
        this.responseChannel = "aeron:udp?endpoint=" + endpoints.archiveResponseEndpoint();
        this.logReadIntervalNanos = endpoints.logReadInterval().toNanos();
        this.blocks = endpoints.blocks();
        this.leader = leaderArg;
        this.place = placeArg;
        this.handler = handlerArg;
        this.listener = listenerArg;
        this.passedOverUntil = new long[sourceArg.members()];
    }

    /// T-0599 (ADR 062, section 2): where a reader's replays and answers come, and whether it reads the log for
    /// each record's client block.
    ///
    /// @param replayEndpoint where the members' archives send replays: a host and a port
    /// @param archiveResponseEndpoint where the archives answer
    /// @param logReadInterval the least time between two reads of the log
    /// @param blocks whether each record comes with its entry from the log; without, the entry is empty and the
    ///        log is not read
    record Endpoints(String replayEndpoint, String archiveResponseEndpoint, java.time.Duration logReadInterval,
            boolean blocks) {
    }

    /// T-0524 (ADR 063, section 1): a consumer's rules for its reader.
    ///
    /// @param startPlaces the place to start after in a log, by the log's first incarnation, while nothing has
    ///        been given yet; `null` to take the place supplier's alone
    /// @param stopWhenBehind whether the reader stops when every member that is not the leader answers and starts
    ///        after the place (R8), in place of waiting
    /// @param takeUpAt the forks, by the incarnation they start, at which the reader takes up in place of stopping
    /// @param takeUp told when it takes up at one
    record Rules(@Nullable StartPlaces startPlaces, boolean stopWhenBehind, java.util.function.LongPredicate takeUpAt,
            com.soliscode.market.cluster.OutputRecordingScan.ForkTakeUp takeUp) {

        /// The replica's: its own place, waiting when behind, no fork taken up at.
        static final Rules REPLICA = new Rules(null, false, incarnation -> false, (reached, fork, boundary) -> { });
    }

    /// T-0524: the place a consumer saved for a shard in a log.
    @FunctionalInterface
    interface StartPlaces {

        /// The place to start after.
        ///
        /// @param firstIncarnation the log's first incarnation, from its recording's alias
        /// @return the place, or `null` to start at the recording's first record
        @Nullable Place place(long firstIncarnation);
    }

    /// Reads what has arrived, and applies the rule when it is due.
    ///
    /// @param now the time, in nanoseconds
    /// @return how much work was done; 0 lets the caller idle
    /// @throws RuntimeException if the recording cannot be read on: the replica stops
    int doWork(final long now) {
        lastNow = now;
        int led = source.members() == 1 ? NONE : leader.getAsInt();
        if (led == LeaderWatch.UNKNOWN && source.members() > 1) {
            return withoutLeader(now);
        }
        if (reader != null && member == led) {
            LOG.info("Shard {}: member {} is now the leader; the replica moves", shard, member);
            closeMember();
        }
        if (reader == null) {
            return chooseWhenDue(now, led);
        }
        if (now - nextRuleNanos > 0) {
            nextRuleNanos = now + RULE_INTERVAL_NANOS;
            choose(led, member); // moves only to a member above the one being read
        }
        return poll(now);
    }

    /// The shard's leader is not known: a reader that is open reads on, and none is opened.
    private int withoutLeader(final long now) {
        if (reader == null) {
            wait(Waiting.NO_LEADER, "the shard's leader is not known yet");
        }
        return poll(now);
    }

    /// With no member being read: applies the rule, at most once a second.
    private int chooseWhenDue(final long now, final int led) {
        if (now - nextChooseNanos < 0) {
            return 0;
        }
        nextChooseNanos = now + RETRY_NANOS;
        choose(led, NONE);
        nextRuleNanos = now + RULE_INTERVAL_NANOS;
        return reader == null ? 0 : 1;
    }

    private int poll(final long now) {
        OutputRecordingReader open = reader;
        if (open == null) {
            return 0;
        }
        try {
            int work = open.poll();
            boolean atEnd = open.replayPosition() >= endWhenOpened;
            // Not caught up while the reader still looks for its place: a recording that ends before
            // the place is read to its end without the place having been found or checked.
            placeAhead = atEnd && open.scan().seeking();
            placeFound |= open.replayPosition() >= 0L && !open.scan().seeking();
            if (atEnd && !placeAhead && open.held() == 0) {
                // A member that was opened after the failures has been read to its end as it was,
                // its log too: it serves. On a quiet shard no record would come to say so.
                failures = 0;
                caughtUp = true;
            }
            return work;
        } catch (final RuntimeException e) {
            if (!memberGone(e)) {
                throw e;
            }
            LOG.info("Shard {}: member {} no longer serves the replica ({}); it moves", shard, member,
                    e.getMessage());
            failedWithoutProgress(String.valueOf(e.getMessage()));
            passOver(member, now);
            closeMember();
            nextChooseNanos = now + RETRY_NANOS;
            return 1;
        }
    }

    /// Counts the failures of members at one place. A cause that is not a member's (the replica's
    /// own replay endpoint, a request that every archive refuses) repeats on every follower: the
    /// reader would then move round them for ever, with a reader open most of the time.
    private void failedWithoutProgress(final String failure) {
        Place at = place.get();
        failures = Objects.equals(at, failedAt) ? failures + 1 : 1;
        failedAt = at;
        lastFailure = failure;
    }

    /// Whether every follower has failed at the place where the reader still is.
    private boolean stalled() {
        return failures >= Math.max(1, source.members() - 1) && Objects.equals(place.get(), failedAt);
    }

    /// Whether a failure of a poll is the member's (it stopped answering, its archive ended a
    /// replay, its recording no longer holds the place): the reader then moves, and reads on after
    /// the last record that was applied. Anything that the recordings themselves say (a refused
    /// entry, another log, a place ahead of a fork, a broken recording) or that the records cannot
    /// take is not: it stops the replica.
    static boolean memberGone(final RuntimeException e) {
        if (e instanceof OutputRecordingException refused) {
            return refused.reason() == OutputRecordingException.Reason.UNAVAILABLE
                    || refused.reason() == OutputRecordingException.Reason.BEHIND;
        }
        // An archive that does not answer in time, or refuses a request because it is closing; and
        // the readers' own timeouts of a replay, which are plain IllegalStateExceptions.
        return e instanceof AeronException || e.getClass() == IllegalStateException.class;
    }

    /// Applies the rule: surveys the members in the rule's order, down to the one being read, and
    /// moves to the first that can serve the reader. With no member being read, every member that
    /// is not the leader is a candidate.
    private void choose(final int led, final int current) {
        Place after = place.get();
        List<String> passedBy = new ArrayList<>();
        behind = 0;
        behindFirst = Long.MAX_VALUE;
        Candidate chosen = firstThatServes(led, current, after, passedBy);
        if (chosen != null) {
            open(chosen, chosen.after);
        } else if (current == NONE) {
            everyMemberBehind = behind > 0 && behind == passedBy.size();
            if (everyMemberBehind && rules.stopWhenBehind() && behindPlace != null) {
                throw new OutputRecordingException(OutputRecordingException.Reason.BEHIND, "shard " + shard
                        + ": every member that is not the leader starts after the reader's place: "
                        + com.soliscode.market.cluster.OutputRecordingScan.behindBy(behindPlace, behindFirst));
            }
            wait(Waiting.NO_MEMBER, "no member that is not the leader can serve the replica: " + passedBy);
        }
    }

    /// The first member, in the rule's order, that can serve the reader. A reader with no place
    /// prefers a recording that starts at the log's first record, and takes a later one only if no
    /// member has that.
    private @Nullable Candidate firstThatServes(final int led, final int current, final @Nullable Place after,
            final List<String> passedBy) {
        Candidate late = null;
        try {
            for (int id = source.members() - 1; id >= 0 && id != current; id--) {
                Candidate candidate = id == led || passedOver(id, passedBy) ? null
                        : survey(id, after, current != NONE, passedBy);
                if (candidate == null) {
                    continue;
                }
                if (candidate.after != null || candidate.survey.firstRecordNumber() <= 1L) {
                    CloseHelper.quietClose(late == null ? null : late.archive);
                    return candidate;
                }
                if (late == null) {
                    late = candidate;
                } else {
                    CloseHelper.quietClose(candidate.archive);
                }
            }
        } catch (final RuntimeException e) {
            CloseHelper.quietClose(late == null ? null : late.archive);
            throw e;
        }
        return late;
    }

    /// A member whose replay failed is passed over for a while, so that the next follower is tried:
    /// its archive may answer a survey and still not serve a replay.
    private void passOver(final int id, final long now) {
        // Only where another follower can be tried: a shard of one or two members has none.
        if (id >= 0 && source.members() > 2) {
            passedOverUntil[id] = now + PASS_OVER_NANOS;
        }
    }

    private boolean passedOver(final int id, final List<String> passedBy) {
        if (passedOverUntil[id] == 0L || lastNow - passedOverUntil[id] > 0) {
            return false;
        }
        passedBy.add("member " + id + "'s replay failed a moment ago");
        return true;
    }

    private record Candidate(int id, AeronArchive archive, MemberRecordings.Survey survey, @Nullable Place after) {
    }

    /// Connects to a member's archive and surveys it.
    ///
    /// @return the candidate, or `null` if the member is passed by; its archive is then closed
    private @Nullable Candidate survey(final int id, final @Nullable Place after, final boolean mustHaveReached,
            final List<String> passedBy) {
        AeronArchive connected = null;
        try {
            connected = AeronArchive.connect(new AeronArchive.Context().aeron(aeron).ownsAeronClient(false)
                    .controlRequestChannel(source.archiveControlChannel(id)).controlResponseChannel(responseChannel)
                    // Each connection's answers on a stream of its own: connections to several archives
                    // that shared a channel and a stream took each other's answers.
                    .controlResponseStreamId(RESPONSE_STREAM + shard * MAX_MEMBERS + id)
                    .messageTimeoutNs(ARCHIVE_TIMEOUT_NANOS));
            MemberRecordings.Survey survey = MemberRecordings.survey(connected, replayChannel, stream(2),
                    MatchingEventReader.SHORTEST_BODY);
            Place from;
            try {
                from = startPlace(after, survey);
            } catch (final RuntimeException e) {
                // T-0524 (ADR 063, section 1, rule 1): the consumer's store could not give its place (a database
                // outage): the reader waits and asks again, and the shard is not stopped.
                passedBy.add("the consumer's saved place could not be read: " + e.getMessage());
                CloseHelper.quietClose(connected);
                return null;
            }
            if (serves(id, survey, from, mustHaveReached, passedBy)
                    && (!mustHaveReached || outputReached(id, connected, from, passedBy))) {
                return new Candidate(id, connected, survey, from);
            }
        } catch (final AeronException | IllegalStateException e) {
            rethrowUnlessUnavailable(e, connected);
            passedBy.add("member " + id + " does not answer or cannot serve: " + e.getMessage());
        }
        CloseHelper.quietClose(connected);
        return null;
    }

    /// T-0524: the place to start after: the last given, or before the first, the consumer's for the member's log.
    private @Nullable Place startPlace(final @Nullable Place after, final MemberRecordings.Survey survey) {
        StartPlaces saved = rules.startPlaces();
        return after != null || saved == null ? after : saved.place(survey.firstIncarnation());
    }

    /// Whether a member's recordings can serve the reader; if not, why it is passed by.
    ///
    /// @throws OutputRecordingException if the member records another log's output
    private boolean serves(final int id, final MemberRecordings.Survey survey, final @Nullable Place after,
            final boolean mustHaveReached, final List<String> passedBy) {
        MemberRecordings.Holds holds = survey.holds(after);
        if (holds == MemberRecordings.Holds.OTHER_LOG) {
            throw new OutputRecordingException(OutputRecordingException.Reason.NOT_OF_THIS_LOG, "shard " + shard
                    + ": member " + id + " records the output of the log with first incarnation "
                    + Long.toHexString(survey.firstIncarnation()) + ", and the replica's place is of another");
        }
        if (holds == MemberRecordings.Holds.BEHIND) {
            behind++;
            behindFirst = Math.min(behindFirst, survey.firstRecordNumber());
            behindPlace = after;
            passedBy.add("member " + id + " starts at record " + survey.firstRecordNumber() + ", after the place");
            return false;
        }
        if (mustHaveReached && !survey.reached(after)) {
            passedBy.add("member " + id + " has not caught up with the place");
            return false;
        }
        return true;
    }

    /// Whether a member's output recording holds the place's record. A member's log can be recorded
    /// past an entry whose output it has not recorded yet (a gap being filled): a reader that is
    /// open is moved only to a member that can go on from its place at once.
    private boolean outputReached(final int id, final AeronArchive connected, final @Nullable Place after,
            final List<String> passedBy) {
        if (after == null || MemberRecordings.lastRecordNumber(connected, replayChannel, stream(2),
                MatchingEventReader.SHORTEST_BODY)
                >= after.recordNumber()) {
            return true;
        }
        passedBy.add("member " + id + "'s output recording has not reached the place");
        return false;
    }

    /// A recording's own error (another log, a broken recording) stops the replica; a member that
    /// does not answer or has no recording yet is only passed by.
    private static void rethrowUnlessUnavailable(final RuntimeException e, final @Nullable AeronArchive connected) {
        if (e instanceof OutputRecordingException refused
                && refused.reason() != OutputRecordingException.Reason.UNAVAILABLE) {
            CloseHelper.quietClose(connected);
            throw refused;
        }
    }

    private void open(final Candidate candidate, final @Nullable Place after) {
        boolean moved = opened; // not the first member that it opens
        OutputRecordingReader replacement;
        try {
            replacement = blocks
                    ? OutputRecordingReader.openFollowing(candidate.archive, replayChannel, stream(0), stream(1),
                            after, handler, logReadIntervalNanos, MAX_HELD, MatchingEventReader.SHORTEST_BODY)
                    : OutputRecordingReader.open(candidate.archive, replayChannel, stream(0), after,
                            (at, buffer, offset, length) -> handler.onRecord(at, buffer, offset, length, NO_ENTRY),
                                    MatchingEventReader.SHORTEST_BODY);
        } catch (final OutputRecordingException | AeronException e) {
            CloseHelper.quietClose(candidate.archive);
            if (e instanceof OutputRecordingException refused
                    && refused.reason() != OutputRecordingException.Reason.UNAVAILABLE) {
                throw e;
            }
            // The member that is read, if there is one, stays: it is closed only for one that serves.
            passOver(candidate.id, lastNow);
            if (reader == null) {
                wait(Waiting.NO_MEMBER, "member " + candidate.id + " could not be opened: " + e.getMessage());
            }
            return;
        }
        closeMember();
        replacement.scan().takeUpAtForks(rules.takeUpAt(), rules.takeUp());
        reader = replacement;
        opened = true;
        archive = candidate.archive;
        member = candidate.id;
        waiting = Waiting.NO;
        waitingFor = "";
        if (moved) {
            moves++;
        }
        // A position is of one member's recording: the end to reach is the open member's own.
        endWhenOpened = candidate.survey.outputEnd();
        placeAhead = false;
        placeFound = false; // until this member's replay has arrived and found the place
        if (after == null) {
            listener.startedAt(shard, candidate.survey.firstRecordNumber());
        }
        LOG.info("Shard {}: the replica reads member {} after {}", shard, member,
                after == null ? "nothing (the recording's first record)" : "record " + after.recordNumber());
    }

    private void wait(final Waiting why, final String what) {
        if (waiting != why || !waitingFor.equals(what)) {
            LOG.warn("Shard {}: the replica waits: {}", shard, what);
        }
        waiting = why;
        waitingFor = what;
    }

    private int stream(final int which) {
        return FIRST_STREAM + shard * STREAMS_PER_SHARD + which;
    }

    private void closeMember() {
        CloseHelper.quietClose(reader);
        CloseHelper.quietClose(archive);
        reader = null;
        archive = null;
        member = NONE;
    }

    /// The member being read.
    ///
    /// @return its id, or -1 while the reader has none
    int member() {
        return member;
    }

    /// Whether the reader waits, and why.
    ///
    /// @return [Waiting#NO] while it reads
    Waiting waiting() {
        if (stalled()) {
            return Waiting.NO_MEMBER; // a reader may be open: it has read nothing on since the failures
        }
        if (reader != null) {
            // A member just opened has verified nothing until its replay has found the place.
            return placeAhead || !placeFound ? Waiting.PLACE_AHEAD : Waiting.NO;
        }
        return waiting == Waiting.NO ? Waiting.NO_MEMBER : waiting;
    }

    /// What the reader waits for.
    ///
    /// @return the reason, empty while it reads
    String waitingFor() {
        if (stalled()) {
            return "every follower's replay has failed at the replica's place; the last one: " + lastFailure;
        }
        if (reader != null) {
            if (placeAhead) {
                return "member " + member + "'s recording has not reached the replica's place yet";
            }
            return placeFound ? "" : "member " + member + "'s replay has not found the replica's place yet";
        }
        return waitingFor;
    }

    /// Whether, when the rule was last applied with no member being read, every member that is not
    /// the leader answered, and each one's recording starts after the place (R8 on all of them).
    ///
    /// @return whether no follower's recording holds the place
    boolean everyMemberBehind() {
        return reader == null && everyMemberBehind;
    }

    /// How many times the reader moved to another member.
    ///
    /// @return the count
    long moves() {
        return moves;
    }

    /// How many records wait for their entries.
    ///
    /// @return the count
    int held() {
        OutputRecordingReader open = reader;
        return open == null ? 0 : open.held();
    }

    /// Whether the reader has once read to where its first member's recording ended when it was
    /// opened, and applied it.
    ///
    /// @return whether the shard has been caught up with once
    boolean caughtUp() {
        return caughtUp;
    }

    @Override
    public void close() {
        closeMember();
    }
}
