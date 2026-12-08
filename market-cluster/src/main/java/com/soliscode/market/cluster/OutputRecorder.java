/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.status.CountersReader;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.ChannelUriStringBuilder;
import io.aeron.ExclusivePublication;
import io.aeron.Publication;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.codecs.SourceLocation;
import io.aeron.archive.status.RecordingPos;

/// T-0533 (ADR 041, "The recorder") — the thread of a cluster member that owns the member's output
/// recording, outside the service.
///
/// It finds the recording in the member's archive, or starts one, reads its last record, and lends
/// the recording's publication to the service with the number of the next record
/// ([RecordingHandover]). When the service gives the publication back, or cannot take it, the
/// recorder fills the gap ([OutputGapFiller]) and offers the publication again. It prunes the
/// member's log, when that is set, only before the newest snapshot taken before the recording's
/// last record, after it has forced what that rests on to disk. A recording that is not this
/// log's, or holds a record that this log did not make, is refused: nothing is appended to it and
/// the member is stopped.
///
/// Thread safety: [#close] and the gauges ([#state] and the others) from any thread; everything
/// else on the recorder's own thread.
public final class OutputRecorder implements AutoCloseable {

    /// State: the service writes the recording.
    public static final int WRITING = 0;
    /// State: the recorder has the publication: at start, or while it fills a gap.
    public static final int FILLING = 1;
    /// State: a fill, or opening or extending the recording, failed, and is tried again.
    public static final int RETRYING = 2;
    /// State: the recording is refused, and the member is stopping.
    public static final int REFUSED = 3;

    private static final Logger LOG = LoggerFactory.getLogger(OutputRecorder.class);
    private static final long RETRY_PAUSE_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long HOUSEKEEPING_NANOS = TimeUnit.SECONDS.toNanos(5);
    /// T-0524: how often the output recording's retention is applied.
    private static final long RETENTION_CHECK_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final Settings settings;
    private final ShardService service;
    private final RecordingHandover handover;
    private final Thread thread;

    private volatile boolean stopped;
    private volatile int state = FILLING;
    private volatile boolean checked;
    private volatile long fills;
    private volatile long gapSinceNanos;
    private volatile long lagBytes;
    private volatile long keptBeforeSnapshotBytes;
    private volatile long prunes;
    private volatile long pruneFailures;
    private volatile boolean pruneAsked;
    private volatile boolean fillAsked;
    private volatile @Nullable Consumer<String> hook;
    private volatile @Nullable String refusal;

    private @Nullable Aeron aeron;
    private @Nullable MemberArchive member;
    private @Nullable ExclusivePublication publication;
    private long recordingId = Aeron.NULL_VALUE;
    private int counterId = CountersReader.NULL_COUNTER_ID;
    private boolean lent;
    /// T-0539: whether the log's recording is named in the archive.
    private boolean logNamed;
    private volatile long logNameFailures;
    private @Nullable OutputGapFiller filler;
    private long offered;
    private OutputRecording.@Nullable End pendingEnd;
    private long forcedThrough;
    private long nextPruneNanos;
    private long nextRetentionNanos;
    private volatile long outputTrims;
    private volatile boolean trimAsked;
    private long nextHousekeepingNanos;

    /// How a member's recorder runs.
    ///
    /// @param memberId the member's id, for the log
    /// @param aeronDirectory the directory of the member's media driver
    /// @param archiveContext a client context of the member's archive
    /// @param clusterDir the member's cluster directory
    /// @param archiveDir the member's archive directory
    /// @param fillGaps T-0616: whether the member's service can make a detached copy of itself
    ///        ([ShardService#detachedCopy]) to fill a gap in the recording; a gap is not filled if not
    /// @param pruneIntervalNanos how often to prune the member's log; 0 for never
    /// @param outputRetentionNanos T-0524 (ADR 063, section 5): how long the output recording's segment files are
    ///        kept; 0 for ever
    /// @param termLength the term length of a new recording's stream
    /// @param onRefused told why when the recording is refused: it stops the member
    public record Settings(int memberId, String aeronDirectory, AeronArchive.Context archiveContext, File clusterDir,
            File archiveDir, boolean fillGaps, long pruneIntervalNanos,
            long outputRetentionNanos, int termLength, Consumer<String> onRefused) {
    }

    /// Creates the recorder; [#start] runs it.
    ///
    /// @param settingsArg how it runs
    /// @param serviceArg the member's service
    public OutputRecorder(final Settings settingsArg, final ShardService serviceArg) {
        this.settings = settingsArg;
        this.service = serviceArg;
        this.handover = serviceArg.recordingHandover();
        this.thread = new Thread(this::run, "output-recorder-" + settingsArg.memberId());
        this.thread.setDaemon(true);
    }

    /// Starts the recorder's thread.
    public void start() {
        thread.start();
    }

    /// The recorder's state.
    ///
    /// @return [#WRITING], [#FILLING], [#RETRYING] or [#REFUSED]
    public int state() {
        return state;
    }

    /// Whether the recording's last record has been compared with this log's.
    ///
    /// @return whether it has
    public boolean checked() {
        return checked;
    }

    /// Gaps filled since start.
    ///
    /// @return the count
    public long fills() {
        return fills;
    }

    /// How long the recording has been out of the service's hands.
    ///
    /// @return seconds, 0 while the service writes it
    public long unfilledSeconds() {
        long since = gapSinceNanos;
        return since == 0L ? 0L : TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - since);
    }

    /// The recorder's lag: the publication's position, as the service last reported it, less the
    /// position that the archive has written.
    ///
    /// @return bytes
    public long lagBytes() {
        return lagBytes;
    }

    /// Records that the service has made and has not given to the recording.
    ///
    /// @return the count
    public long behind() {
        return Math.max(0L, service.eventNumber() - handover.recordedThrough());
    }

    /// The log that the member keeps before its newest snapshot.
    ///
    /// @return bytes
    public long keptBeforeSnapshotBytes() {
        return keptBeforeSnapshotBytes;
    }

    /// T-0539: how many times naming the log's recording in the archive failed. A reader on another
    /// host passes this member by until it is named.
    ///
    /// @return the count
    public long logNameFailures() {
        return logNameFailures;
    }

    /// How many times pruning has removed log.
    ///
    /// @return the count
    public long prunes() {
        return prunes;
    }

    /// How many prunes failed and were given up; the member's log says why.
    ///
    /// @return the count
    public long pruneFailures() {
        return pruneFailures;
    }

    /// Why the recording was refused.
    ///
    /// @return the reason, or `null` if it was not
    public @Nullable String refusal() {
        return refusal;
    }

    /// Asks the recorder to prune now, whatever the interval; it does so on its own thread, once the
    /// service writes the recording.
    public void pruneNow() {
        pruneAsked = true;
    }

    /// Makes the recorder take the publication back from the service and fill the recording from
    /// the log, as it does after a gap: for a measurement of what a fill costs.
    public void fillNow() {
        fillAsked = true;
    }

    /// For tests: called on the recorder's thread before a fill applies a stretch of the log
    /// (`"fill"`) and before the publication is offered to the service (`"offer"`).
    ///
    /// @param hookArg the hook, or `null`
    void hook(final @Nullable Consumer<String> hookArg) {
        this.hook = hookArg;
    }

    private void run() {
        while (!stopped) {
            try {
                session();
            } catch (final MemberArchive.RecorderStoppedException e) {
                break;
            } catch (final RecordingRefusedException e) {
                refuse(e.getMessage());
                break;
            } catch (final RuntimeException e) {
                if (stopped) {
                    break;
                }
                state = RETRYING;
                LOG.warn("Member {}: the output recorder failed, and tries again: {}", settings.memberId(),
                        e.toString(), e);
            } finally {
                closeSession();
            }
            pause(RETRY_PAUSE_NANOS);
        }
        closeSession();
    }

    private void refuse(final @Nullable String reason) {
        String why = reason == null ? "refused" : reason;
        refusal = why;
        state = REFUSED;
        LOG.error("Member {}: the output recording is refused, nothing is appended to it and the member stops: {}. "
                + "Restore the member's whole directory from a copy taken while the member was stopped.",
                settings.memberId(), why);
        settings.onRefused().accept(why);
    }

    private void session() {
        while (service.rootIncarnation() == 0L) {
            checkStopped();
            pause(TimeUnit.MILLISECONDS.toNanos(5));
        }
        Aeron client = Aeron.connect(new Aeron.Context().aeronDirectoryName(settings.aeronDirectory()));
        this.aeron = client;
        AeronArchive archive = AeronArchive.connect(settings.archiveContext().clone().aeron(client)
                .ownsAeronClient(false));
        MemberArchive opened = new MemberArchive(client, archive, settings.clusterDir(), settings.archiveDir(),
                () -> stopped);
        this.member = opened;
        open(client, opened);
        nameLog(client, opened);
        while (true) {
            checkStopped();
            step(client, opened);
        }
    }

    /// T-0539: names the log's recording in the archive ([LogRecordingMarker]), once: a reader on
    /// another host finds it there. Tried again at the housekeeping if the log is not there yet.
    private void nameLog(final Aeron client, final MemberArchive opened) {
        if (logNamed) {
            return;
        }
        try {
            MemberArchive.Recording log = opened.log();
            if (log != null) {
                LogRecordingMarker.ensure(client, opened, log.recordingId());
                logNamed = true;
            }
        } catch (final MemberArchive.RecorderStoppedException e) {
            throw e;
        } catch (final RuntimeException e) {
            // The name is for readers on other hosts: failing to write it must not take the member's
            // recording of its output down. It is tried again at the next housekeeping.
            long failures = logNameFailures + 1; // one writer, this thread
            logNameFailures = failures;
            LOG.warn("Member {}: the log's recording could not be named in the archive; tried again in {} s",
                    settings.memberId(), TimeUnit.NANOSECONDS.toSeconds(HOUSEKEEPING_NANOS), e);
        }
    }

    /// Finds the member's output recording, or starts one, and makes the first offer.
    private void open(final Aeron client, final MemberArchive opened) {
        long root = service.rootIncarnation();
        List<MemberArchive.Recording> found = opened.find(OutputRecording.ALIAS_PREFIX, OutputRecording.STREAM_ID);
        if (found.size() > 1) {
            throw new RecordingRefusedException("the member's archive holds " + found.size() + " output recordings");
        }
        if (found.size() == 1 && OutputRecording.firstIncarnation(found.get(0).channel()) != root) {
            throw new RecordingRefusedException("the member's output recording is of the log with first incarnation "
                    + Long.toHexString(OutputRecording.firstIncarnation(found.get(0).channel())) + ", and the "
                    + "member's log has " + Long.toHexString(root));
        }
        OutputRecording.End end = found.isEmpty() ? null : extend(client, opened, found.get(0), root);
        if (found.isEmpty()) {
            create(client, opened, root);
        }
        if (end != null && end.number() > 0L) {
            pendingEnd = end;
            offer(end.number() + 1, end);
        } else {
            openEmpty(opened);
        }
    }

    /// The first offer of a recording that holds no record: it starts at the first record that the
    /// member can make.
    private void openEmpty(final MemberArchive opened) {
        MemberArchive.Recording log = opened.log();
        OutputGapFiller.Base base = log == null ? null : OutputGapFiller.oldest(opened.snapshots(),
                log.startPosition());
        if (base == null) {
            throw new IllegalStateException("the member has no log from its start and no snapshot with the log "
                    + "after it: a new output recording has nowhere to start");
        }
        checked = true; // an empty recording holds nothing to compare
        pendingEnd = null;
        if (base.snapshot() == null) {
            offer(1L, null);
        } else {
            fill(opened, base.firstRecord());
        }
    }

    private void create(final Aeron client, final MemberArchive opened, final long root) {
        String channel = OutputRecording.channel(root, settings.termLength());
        ExclusivePublication created = client.addExclusivePublication(channel, OutputRecording.STREAM_ID);
        this.publication = created;
        opened.archive().startRecording(ChannelUri.addSessionId(channel, created.sessionId()),
                OutputRecording.STREAM_ID, SourceLocation.LOCAL, true);
        awaitRecording(client, created);
        forcedThrough = 0L;
        LOG.info("Member {}: output recording {} started for the log {}", settings.memberId(), recordingId,
                Long.toHexString(root));
    }

    /// Extends an existing recording from its end on disk, after cutting off a torn last frame.
    private OutputRecording.@Nullable End extend(final Aeron client, final MemberArchive opened,
            final MemberArchive.Recording found, final long root) {
        MemberArchive.Recording recording = awaitStopped(opened, found);
        long stop = recording.stopPosition();
        OutputRecording.End end = OutputRecording.readEnd(opened, recording, stop, service.shortestEventBody());
        long cut = end == null ? recording.startPosition() : end.position();
        if (cut < stop) {
            LOG.warn("Member {}: output recording {} ends with {} bytes that are not a whole record; cut off",
                    settings.memberId(), recording.recordingId(), stop - cut);
            opened.archive().truncateRecording(recording.recordingId(), cut);
            stop = cut;
        }
        String channel = new ChannelUriStringBuilder().media("ipc").termLength(recording.termLength())
                .mtu(recording.mtuLength()).initialPosition(stop, recording.initialTermId(), recording.termLength())
                .alias(OutputRecording.alias(root)).build();
        ExclusivePublication created = client.addExclusivePublication(channel, OutputRecording.STREAM_ID);
        this.publication = created;
        opened.archive().extendRecording(recording.recordingId(), ChannelUri.addSessionId(channel,
                created.sessionId()), OutputRecording.STREAM_ID, SourceLocation.LOCAL, true);
        awaitRecording(client, created);
        forcedThrough = recording.startPosition();
        LOG.info("Member {}: output recording {} extended from position {}, after record {}", settings.memberId(),
                recordingId, stop, end == null ? 0L : end.number());
        return end;
    }

    /// Waits until the archive has stopped a recording that an earlier publication of this member
    /// wrote, and stops it if it does not.
    private MemberArchive.Recording awaitStopped(final MemberArchive opened, final MemberArchive.Recording found) {
        MemberArchive.Recording recording = found;
        long deadline = System.nanoTime() + WAIT_NANOS;
        while (recording.stopPosition() == AeronArchive.NULL_POSITION) {
            checkStopped();
            if (System.nanoTime() - deadline > 0) {
                opened.archive().tryStopRecordingByIdentity(recording.recordingId());
                deadline = System.nanoTime() + WAIT_NANOS;
            }
            pause(TimeUnit.MILLISECONDS.toNanos(10));
            recording = opened.describe(recording.recordingId());
        }
        return recording;
    }

    private void awaitRecording(final Aeron client, final ExclusivePublication created) {
        CountersReader counters = client.countersReader();
        long deadline = System.nanoTime() + WAIT_NANOS;
        int id = CountersReader.NULL_COUNTER_ID;
        while (id == CountersReader.NULL_COUNTER_ID) {
            checkStopped();
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("the archive did not start to record the output stream");
            }
            Thread.onSpinWait();
            id = RecordingPos.findCounterIdBySession(counters, created.sessionId());
        }
        counterId = id;
        recordingId = RecordingPos.getRecordingId(counters, id);
    }

    private void offer(final long next, final OutputRecording.@Nullable End last) {
        ExclusivePublication lending = publication();
        callHook("offer");
        offered = next;
        lent = false;
        if (last == null) {
            handover.offer(lending, next, null, 0, 0);
        } else {
            handover.offer(lending, next, last.record(), 0, last.length());
        }
    }

    /// One turn of the recorder's loop, by who owns the publication.
    private void step(final Aeron client, final MemberArchive opened) {
        switch (handover.state()) {
            case RecordingHandover.SERVICE -> serviceWrites(client, opened);
            case RecordingHandover.DECLINED -> {
                handover.declineSeen();
                fill(opened, offered);
            }
            case RecordingHandover.RECORDER -> gaveBack(client, opened);
            case RecordingHandover.REFUSED -> throw new RecordingRefusedException(handover.refusal());
            default -> pause(TimeUnit.MICROSECONDS.toNanos(200)); // offered: the service has not answered
        }
    }

    private void serviceWrites(final Aeron client, final MemberArchive opened) {
        if (!lent) {
            lent = true;
            checked = true;
            pendingEnd = null;
            if (filler != null) {
                filler = null;
                long filled = fills + 1; // one writer, this thread
                fills = filled;
                LOG.info("Member {}: the gap in the output recording is filled; the service writes it again from "
                        + "record {}", settings.memberId(), offered);
            }
            gapSinceNanos = 0L;
            state = WRITING;
        }
        CountersReader counters = client.countersReader();
        if (!RecordingPos.isActive(counters, counterId, recordingId)) {
            throw new IllegalStateException("the archive stopped output recording " + recordingId);
        }
        lagBytes = Math.max(0L, handover.offeredPosition() - counters.getCounterValue(counterId));
        if (fillAsked) {
            fillAsked = false;
            handover.askBack(); // the service gives it back between entries, and the gap is filled
            return;
        }
        long now = System.nanoTime();
        if (now - nextHousekeepingNanos > 0) {
            nextHousekeepingNanos = now + HOUSEKEEPING_NANOS;
            measureKept(opened);
            nameLog(client, opened);
        }
        applyRetentionWhenDue(client, opened, now);
        if (pruneAsked || (settings.pruneIntervalNanos() > 0L && now - nextPruneNanos > 0)) {
            pruneAsked = false;
            nextPruneNanos = now + settings.pruneIntervalNanos();
            prune(client, opened);
        }
        pause(TimeUnit.MILLISECONDS.toNanos(1));
    }

    /// The service gave the publication back: its ring lost the record that the recording needs.
    private void gaveBack(final Aeron client, final MemberArchive opened) {
        long next = handover.returnedNext();
        LOG.warn("Member {}: the output recording fell behind the service's ring at record {}; filling the gap "
                + "from the log", settings.memberId(), next);
        beginGap();
        if (filler != null) {
            // The service took the publication after a fill and gave it back before this thread saw it.
            filler = null;
            long filled = fills + 1; // one writer, this thread
            fills = filled;
        }
        long end = awaitRecorded(client);
        OutputRecording.End last = OutputRecording.readEnd(opened, opened.describe(recordingId), end,
                service.shortestEventBody());
        long recorded = last == null ? 0L : last.number();
        if (recorded != next - 1) {
            throw new IllegalStateException("the output recording ends with record " + recorded + ", and the "
                    + "service gave the publication back at record " + next);
        }
        pendingEnd = last;
        fill(opened, next);
    }

    private void beginGap() {
        state = FILLING;
        if (gapSinceNanos == 0L) {
            gapSinceNanos = System.nanoTime();
        }
    }

    /// Fills the recording from record `next` as far as the service has applied the log, and offers
    /// the publication again.
    private void fill(final MemberArchive opened, final long next) {
        beginGap();
        OutputGapFiller filling = filler;
        if (filling == null) {
            filling = startFiller(opened, next);
            filler = filling;
        }
        do {
            checkStopped();
            callHook("fill");
            filling.advance(service.appliedPosition());
            if (filling.recordNumber() < next - 1) {
                pause(TimeUnit.MILLISECONDS.toNanos(1)); // the recording is ahead of the log: wait for the log
            }
        } while (filling.recordNumber() < next - 1);
        checked = true; // the record before the gap was made again and compared
        pendingEnd = null;
        offer(filling.recordNumber() + 1, null);
    }

    /// Starts a filler for a gap that begins at record `next`: a second venue, from the newest
    /// snapshot taken before the recording's last record, so that the record is made again and compared.
    private OutputGapFiller startFiller(final MemberArchive opened, final long next) {
        if (!settings.fillGaps()) {
            throw new IllegalStateException("the member has no factory for a second venue: the gap in the output "
                    + "recording from record " + next + " cannot be filled");
        }
        OutputRecording.End last = pendingEnd;
        MemberArchive.Recording log = opened.log();
        long atMost = last == null ? next - 1 : next - 2;
        OutputGapFiller.Base base = OutputGapFiller.base(opened.snapshots(), log == null ? 0L : log.startPosition(),
                atMost);
        if (base == null) {
            throw new IllegalStateException("the member keeps no snapshot before record " + (atMost + 1)
                    + " with the log after it: the gap in the output recording cannot be filled");
        }
        return OutputGapFiller.start(opened, service, base, next,
                last == null ? null : last.record(), last == null ? 0 : last.length(), this::write);
    }

    /// The filler's sink: gives one record to the recording, waiting while the archive is behind.
    private void write(final long number, final DirectBuffer buffer, final int offset, final int length) {
        ExclusivePublication writing = publication();
        while (true) {
            long result = writing.offer(buffer, offset, length);
            if (result > 0) {
                handover.progress(number, result); // the recording's progress, while the recorder writes it
                return;
            }
            if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED) {
                throw new IllegalStateException("the output recording's publication refused record " + number + ": "
                        + result);
            }
            checkStopped();
            checkRecording();
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(50));
        }
    }

    /// While the filler waits for the archive: if the archive has stopped the recording, no offer
    /// will ever be taken (the recording was the publication's one subscriber), so the session ends
    /// and the recording is opened and extended again.
    private void checkRecording() {
        Aeron client = aeron;
        if (client != null && !RecordingPos.isActive(client.countersReader(), counterId, recordingId)) {
            throw new IllegalStateException("the archive stopped output recording " + recordingId
                    + " while a gap in it was being filled");
        }
    }

    /// Waits until the archive has written everything that the publication took.
    private long awaitRecorded(final Aeron client) {
        long position = publication().position();
        CountersReader counters = client.countersReader();
        long deadline = System.nanoTime() + WAIT_NANOS;
        while (counters.getCounterValue(counterId) < position) {
            checkStopped();
            if (!RecordingPos.isActive(counters, counterId, recordingId) || System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("the archive has not written output recording " + recordingId
                        + " up to " + position);
            }
            pause(TimeUnit.MICROSECONDS.toNanos(200));
        }
        return position;
    }

    /// T-0524 (ADR 063, section 5): applies the output's retention once a minute while one is set, or now when asked.
    private void applyRetentionWhenDue(final Aeron client, final MemberArchive opened, final long now) {
        boolean due = settings.outputRetentionNanos() > 0L && now - nextRetentionNanos > 0;
        if (trimAsked || due) {
            trimAsked = false;
            nextRetentionNanos = now + RETENTION_CHECK_NANOS;
            trimOutput(client, opened, RealTime.millis());
        }
    }

    /// T-0524 (ADR 063, section 5): removes from the front of the output recording each whole segment file whose
    /// last change is older than the retention, never the segment being written. Its log can then be pruned up to
    /// the entry of the recording's new first record (T-0520's rule). A failure is logged and tried again later.
    ///
    /// @param opened the member's archive
    /// @param nowMillis the wall clock
    private void trimOutput(final Aeron client, final MemberArchive opened, final long nowMillis) {
        try {
            MemberArchive.Recording recording = opened.describe(recordingId);
            long written = client.countersReader().getCounterValue(counterId);
            long newStart = trimmedStart(settings.archiveDir(), recording, written,
                    nowMillis - TimeUnit.NANOSECONDS.toMillis(settings.outputRetentionNanos()));
            if (newStart > recording.startPosition()) {
                opened.archive().purgeSegments(recordingId, newStart);
                long trimmed = outputTrims + 1; // one writer, this thread
                outputTrims = trimmed;
                LOG.info("Member {}: the output recording now starts at position {} (its retention)",
                        settings.memberId(), newStart);
            }
        } catch (final MemberArchive.RecorderStoppedException | RecordingRefusedException e) {
            throw e;
        } catch (final RuntimeException e) {
            LOG.warn("Member {}: the output recording's retention was not applied: {}", settings.memberId(),
                    e.toString());
        }
    }

    /// T-0524: where an output recording starts once its segment files older than a time are removed: the base of
    /// the first segment file, from the front, that is not older, or the segment being written.
    ///
    /// @param archiveDir the member's archive directory
    /// @param recording the output recording
    /// @param written how far it is recorded: the segment file that holds this position is the one being written
    /// @param olderThanMillis a segment file last changed before this is removed
    /// @return the new start position, a segment file's base; the recording's start if nothing is removed
    static long trimmedStart(final File archiveDir, final MemberArchive.Recording recording, final long written,
            final long olderThanMillis) {
        long segment = recording.segmentLength();
        long start = AeronArchive.segmentFileBasePosition(recording.startPosition(), recording.startPosition(),
                recording.termLength(), recording.segmentLength());
        long writing = AeronArchive.segmentFileBasePosition(recording.startPosition(),
                Math.max(recording.startPosition(), written), recording.termLength(), recording.segmentLength());
        long newStart = start;
        while (newStart + segment <= writing) {
            // The archive's own name for a segment file (Archive.segmentFileName, not public).
            File file = new File(archiveDir, recording.recordingId() + "-" + newStart + ".rec");
            if (!file.exists() || file.lastModified() >= olderThanMillis) {
                break;
            }
            newStart += segment;
        }
        return Math.max(newStart, recording.startPosition());
    }

    /// How many times the output recording's front was removed for its retention.
    ///
    /// @return the count
    public long outputTrims() {
        return outputTrims;
    }

    /// For tests: applies the output recording's retention now, on the recorder's thread.
    void trimNow() {
        trimAsked = true;
    }

    /// For tests: prunes now, on the recorder's thread (from a [#hook]), whoever owns the publication.
    void pruneHeld() {
        Aeron client = aeron;
        MemberArchive opened = member;
        if (client != null && opened != null) {
            prune(client, opened);
        }
    }

    private void measureKept(final MemberArchive opened) {
        MemberArchive.Recording log = opened.log();
        List<MemberArchive.Snapshot> snapshots = opened.snapshots();
        if (log != null && !snapshots.isEmpty()) {
            keptBeforeSnapshotBytes = Math.max(0L, snapshots.get(snapshots.size() - 1).logPosition()
                    - log.startPosition());
        }
    }

    /// Prunes the member's log: only before the newest snapshot taken before the recording's last
    /// record on disk, and only after the recording, that snapshot and what names them are forced
    /// to disk.
    private void prune(final Aeron client, final MemberArchive opened) {
        try {
            long written = client.countersReader().getCounterValue(counterId);
            MemberArchive.Recording recording = opened.describe(recordingId);
            OutputRecording.End end = OutputRecording.readEnd(opened, recording, written,
                    service.shortestEventBody());
            MemberArchive.Recording log = opened.log();
            if (end == null || log == null) {
                return;
            }
            opened.forceSegments(recording, forcedThrough, end.position());
            forcedThrough = end.position();
            MemberArchive.Snapshot pin = pin(opened.snapshots(), end.number(), log.startPosition());
            // T-0520: read from disk at each prune, as the end is: one message of the recording.
            long firstEntry = OutputRecording.firstEntryPosition(opened, recording, end.position(),
                    service.shortestEventBody());
            if (pin != null) {
                purgeBefore(opened, log, pin, end.number(), firstEntry);
            }
            measureKept(opened);
        } catch (final MemberArchive.RecorderStoppedException | RecordingRefusedException e) {
            throw e;
        } catch (final RuntimeException e) {
            // A prune that fails (the archive refuses it, a file cannot be forced, a replay times out)
            // leaves the recording to the service: only the prune is given up, until the next one.
            long failed = pruneFailures + 1; // one writer, this thread
            pruneFailures = failed;
            LOG.warn("Member {}: the log was not pruned: {}", settings.memberId(), e.toString());
        }
    }

    /// The snapshot that a member keeps, with its log from there on: the newest that was taken
    /// before the last record of the member's recording, and from whose position the member has
    /// the log. A gap begins at the recording's end, and the filler makes the last record again.
    ///
    /// @param snapshots the member's snapshots, oldest first
    /// @param lastRecord the number of the recording's last record on disk
    /// @param logStart where the member's log recording starts
    /// @return the snapshot, or `null` if there is none: nothing is pruned
    static MemberArchive.@Nullable Snapshot pin(final List<MemberArchive.Snapshot> snapshots, final long lastRecord,
            final long logStart) {
        MemberArchive.Snapshot pin = null;
        for (final MemberArchive.Snapshot snapshot : snapshots) {
            if (snapshot.recordNumber() < lastRecord && snapshot.logPosition() >= logStart) {
                pin = snapshot;
            }
        }
        return pin;
    }

    /// How far a prune may go (T-0520, "Keep the log as long as the output"): the older of the
    /// pinned snapshot's position and the last byte of the entry of the recording's first record. A
    /// reader of a record reads its client block from the log, so the log is kept as long as the
    /// output that points into it. The segment file that holds an entry's last byte holds the whole
    /// entry: an Aeron message never crosses a term, and a segment file is a whole number of terms.
    ///
    /// @param pinPosition the pinned snapshot's log position
    /// @param firstEntry where the entry of the recording's first record ends, or -1 if the
    ///        recording's first record could not be read: nothing is pruned
    /// @param logStart where the member's log recording starts
    /// @return the position whose segment file is the first one kept
    static long keepFrom(final long pinPosition, final long firstEntry, final long logStart) {
        return Math.max(logStart, Math.min(pinPosition, firstEntry - 1));
    }

    /// Forces the pinned snapshot and what names it to disk, then removes the log's whole segment
    /// files before the snapshot's position, and before the entry of the recording's first record.
    private void purgeBefore(final MemberArchive opened, final MemberArchive.Recording log,
            final MemberArchive.Snapshot pin, final long lastRecord, final long firstEntry) {
        MemberArchive.Recording pinned = opened.describe(pin.recordingId());
        opened.forceSegments(pinned, pinned.startPosition(), pinned.stopPosition());
        opened.forceNames();
        long newStart = AeronArchive.segmentFileBasePosition(log.startPosition(),
                keepFrom(pin.logPosition(), firstEntry, log.startPosition()), log.termLength(),
                log.segmentLength());
        if (newStart > log.startPosition()) {
            opened.archive().purgeSegments(log.recordingId(), newStart);
            long pruned = prunes + 1; // one writer, this thread
            prunes = pruned;
            LOG.info("Member {}: log pruned to position {} (the snapshot at record {}, log position {}; the "
                    + "output recording ends at record {}, and its first record's entry ends at log position {})",
                    settings.memberId(), newStart, pin.recordNumber(), pin.logPosition(), lastRecord, firstEntry);
        }
    }

    private ExclusivePublication publication() {
        ExclusivePublication current = publication;
        if (current == null) {
            throw new IllegalStateException("the output recording has no publication");
        }
        return current;
    }

    private void callHook(final String point) {
        Consumer<String> current = hook;
        if (current != null) {
            current.accept(point);
        }
    }

    private void checkStopped() {
        if (stopped) {
            throw new MemberArchive.RecorderStoppedException();
        }
    }

    private static void pause(final long nanos) {
        LockSupport.parkNanos(nanos);
    }

    /// Takes the publication back from the service, if it has it, and closes what the session opened.
    private void closeSession() {
        if (publication != null) {
            // The service gives the publication back between entries. While the member runs, wait for
            // it: a publication that the service still owns is never closed under it, and the next
            // offer is made only once the recorder owns it. When the member is closing, the service is
            // about to stop too, and two seconds are enough.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!handover.askBack() && !(stopped && System.nanoTime() - deadline > 0)) {
                pause(TimeUnit.MICROSECONDS.toNanos(200));
            }
            handover.declineSeen();
        }
        MemberArchive opened = member;
        CloseHelper.quietClose(publication);
        CloseHelper.quietClose(opened == null ? null : opened.archive());
        CloseHelper.quietClose(aeron);
        publication = null;
        member = null;
        aeron = null;
        filler = null;
        pendingEnd = null;
        lent = false;
        counterId = CountersReader.NULL_COUNTER_ID;
        if (state == WRITING) {
            state = FILLING;
        }
    }

    /// Stops the recorder: its thread ends, and the publication and the clients are closed.
    @Override
    public void close() {
        stopped = true;
        LockSupport.unpark(thread);
        if (Thread.currentThread() != thread) {
            try {
                thread.join(TimeUnit.SECONDS.toMillis(10));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
