/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.watch.WatchEvent;

/// T-0266 — each market-data participant's FIX session state, in etcd, so that the session
/// survives its process: `<prefix>sessions/<CompID>` holds the last inbound sequence number, a
/// checkpoint of the outbound one, and the session's open `MarketDataRequest`s (the raw messages,
/// by `MDReqID`).
///
/// The process that holds a participant's slot writes the record: a subscription change at once,
/// the sequence numbers every [#CHECKPOINT_INTERVAL_MS] (nothing is written per message). Every
/// process keeps the whole prefix in memory through a watch, so a spare that takes a slot over has
/// its participants' records when they log on, without asking etcd.
///
/// Record format, one `key=value` line each: `inbound=<n>`, `outbound=<n>`, and
/// `request.<URL-safe base64 MDReqID, unpadded>=<base64 message>` per open request.
///
/// Thread safety: every method from any thread.
public final class MdSessionStates implements AutoCloseable {

    /// How often the live sessions' sequence numbers are written.
    public static final long CHECKPOINT_INTERVAL_MS = 1_000L;

    private static final Logger LOG = LoggerFactory.getLogger(MdSessionStates.class);
    private static final String INBOUND = "inbound=";
    private static final String OUTBOUND = "outbound=";
    private static final String REQUEST = "request.";

    /// One participant's state.
    ///
    /// @param inbound the last inbound sequence number recorded
    /// @param outbound the last outbound sequence number recorded (a checkpoint: messages may have
    ///        been sent since)
    /// @param requests the open requests, by `MDReqID`, in the order they were made
    public record State(int inbound, int outbound, Map<String, byte[]> requests) {
        /// Copies the requests.
        public State {
            requests = new LinkedHashMap<>(requests);
        }
    }

    /// A live session's sequence numbers, read for the checkpoint.
    ///
    /// @param compId the participant's CompID
    /// @param inbound its last inbound sequence number
    /// @param outbound its last outbound sequence number
    public record Live(String compId, int inbound, int outbound) {
    }

    private final Client client;
    private final String sessionsPrefix;
    private final Map<String, State> cache = new ConcurrentHashMap<>();
    private final Map<String, State> written = new ConcurrentHashMap<>();
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "md-session-states");
        t.setDaemon(true);
        return t;
    });
    private Watch.@Nullable Watcher watcher;

    /// Connects to etcd.
    ///
    /// @param clientArg the etcd client
    /// @param keyPrefix the market-data records' prefix, e.g. `/market/orchestrator/market-data/<region>/`
    public MdSessionStates(final Client clientArg, final String keyPrefix) {
        this.client = clientArg;
        this.sessionsPrefix = keyPrefix + "sessions/";
    }

    // The checkpoint task's future is not kept: close() stops it with writer.shutdownNow().
    /// Reads every record, watches the prefix, and checkpoints the live sessions from now on.
    ///
    /// @param live the live sessions of this process, read at each checkpoint
    @SuppressWarnings("FutureReturnValueIgnored")
    public void start(final Supplier<List<Live>> live) {
        ByteSequence prefix = ByteSequence.from(sessionsPrefix, StandardCharsets.UTF_8);
        long revision;
        try {
            GetResponse current = client.getKVClient().get(prefix, GetOption.builder().isPrefix(true).build())
                    .get(10, TimeUnit.SECONDS);
            for (final KeyValue kv : current.getKvs()) {
                cache(kv.getKey(), kv.getValue());
            }
            revision = current.getHeader().getRevision();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading the market-data session states", e);
        } catch (final ExecutionException | TimeoutException e) {
            throw new IllegalStateException("could not read the market-data session states under " + sessionsPrefix, e);
        }
        watcher = client.getWatchClient().watch(prefix,
                WatchOption.builder().isPrefix(true).withRevision(revision + 1).build(),
                response -> {
                    for (final WatchEvent event : response.getEvents()) {
                        if (event.getEventType() == WatchEvent.EventType.PUT) {
                            cache(event.getKeyValue().getKey(), event.getKeyValue().getValue());
                        } else {
                            String compId = compIdOf(event.getKeyValue().getKey());
                            if (compId != null) {
                                cache.remove(compId);
                            }
                        }
                    }
                },
                error -> LOG.error("Market-data session state watch on {} failed", sessionsPrefix, error));
        writer.scheduleWithFixedDelay(() -> checkpoint(live.get()), CHECKPOINT_INTERVAL_MS, CHECKPOINT_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
    }

    /// A participant's recorded state.
    ///
    /// @param compId its CompID
    /// @return the state, or `null` if none is recorded
    public @Nullable State state(final String compId) {
        State own = written.get(compId);
        return own != null ? own : cache.get(compId);
    }

    /// This process no longer holds the participants' slot: what it wrote is no longer the
    /// latest, and the records are read from etcd's copy again.
    public void release() {
        written.clear();
    }

    /// A participant's session starts afresh (a logon that does not resume a recorded one, or one
    /// that resets the sequence numbers): its recorded requests are dropped, its sequence numbers
    /// kept until the next checkpoint.
    ///
    /// @param compId its CompID
    /// @param inbound its last inbound sequence number
    /// @param outbound its last outbound sequence number
    public void restart(final String compId, final int inbound, final int outbound) {
        write(compId, new State(inbound, outbound, Map.of()));
    }

    /// A participant made a request (a subscription), kept until it is cancelled.
    ///
    /// @param compId its CompID
    /// @param mdReqId the request's `MDReqID`
    /// @param message the request, the whole FIX message
    public void requested(final String compId, final String mdReqId, final byte[] message) {
        State current = state(compId);
        Map<String, byte[]> requests = new LinkedHashMap<>(current != null ? current.requests() : Map.of());
        requests.put(mdReqId, message.clone());
        write(compId, new State(current != null ? current.inbound() : 0, current != null ? current.outbound() : 0,
                requests));
    }

    /// A participant cancelled a request.
    ///
    /// @param compId its CompID
    /// @param mdReqId the request's `MDReqID`
    public void cancelled(final String compId, final String mdReqId) {
        State current = state(compId);
        if (current == null || !current.requests().containsKey(mdReqId)) {
            return;
        }
        Map<String, byte[]> requests = new LinkedHashMap<>(current.requests());
        requests.remove(mdReqId);
        write(compId, new State(current.inbound(), current.outbound(), requests));
    }

    /// Writes the sequence numbers of each live session whose numbers changed since they were last
    /// recorded (run every [#CHECKPOINT_INTERVAL_MS]).
    ///
    /// @param live the live sessions
    void checkpoint(final List<Live> live) {
        for (final Live session : live) {
            State current = state(session.compId());
            Map<String, byte[]> requests = current != null ? current.requests() : Map.of();
            if (current == null || current.inbound() != session.inbound() || current.outbound() != session.outbound()) {
                write(session.compId(), new State(session.inbound(), session.outbound(), requests));
            }
        }
    }

    // The put's outcome is handled in its whenComplete callback, which logs a failure.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void write(final String compId, final State state) {
        written.put(compId, state);
        ByteSequence key = ByteSequence.from(sessionsPrefix + compId, StandardCharsets.UTF_8);
        ByteSequence value = ByteSequence.from(encode(state), StandardCharsets.UTF_8);
        client.getKVClient().put(key, value).whenComplete((response, error) -> {
            if (error != null) {
                LOG.warn("Market-data session state of {} not written: {}", compId, error.toString());
            }
        });
    }

    private void cache(final ByteSequence key, final ByteSequence value) {
        String compId = compIdOf(key);
        if (compId != null) {
            cache.put(compId, decode(value.toString(StandardCharsets.UTF_8)));
        }
    }

    private @Nullable String compIdOf(final ByteSequence key) {
        String text = key.toString(StandardCharsets.UTF_8);
        return text.startsWith(sessionsPrefix) ? text.substring(sessionsPrefix.length()) : null;
    }

    static String encode(final State state) {
        StringBuilder out = new StringBuilder();
        out.append(INBOUND).append(state.inbound()).append('\n');
        out.append(OUTBOUND).append(state.outbound()).append('\n');
        // The key without padding, so that its first '=' is the separator.
        Base64.Encoder keys = Base64.getUrlEncoder().withoutPadding();
        Base64.Encoder values = Base64.getEncoder();
        for (final Map.Entry<String, byte[]> request : state.requests().entrySet()) {
            out.append(REQUEST).append(keys.encodeToString(request.getKey().getBytes(StandardCharsets.UTF_8)))
                    .append('=').append(values.encodeToString(request.getValue())).append('\n');
        }
        return out.toString();
    }

    static State decode(final String text) {
        int inbound = 0;
        int outbound = 0;
        Map<String, byte[]> requests = new LinkedHashMap<>();
        Base64.Decoder keys = Base64.getUrlDecoder();
        Base64.Decoder values = Base64.getDecoder();
        for (final String line : text.split("\n", -1)) {
            if (line.startsWith(INBOUND)) {
                inbound = Integer.parseInt(line.substring(INBOUND.length()));
            } else if (line.startsWith(OUTBOUND)) {
                outbound = Integer.parseInt(line.substring(OUTBOUND.length()));
            } else if (line.startsWith(REQUEST)) {
                int equals = line.indexOf('=');
                String mdReqId = new String(keys.decode(line.substring(REQUEST.length(), equals)),
                        StandardCharsets.UTF_8);
                requests.put(mdReqId, values.decode(line.substring(equals + 1)));
            }
        }
        return new State(inbound, outbound, requests);
    }

    /// The open requests of a state, in the order they were made.
    ///
    /// @param state the state
    /// @return the requests
    static List<byte[]> requestsOf(final State state) {
        return new ArrayList<>(state.requests().values());
    }

    @Override
    public void close() {
        writer.shutdownNow();
        Watch.@Nullable Watcher w = watcher;
        if (w != null) {
            w.close();
        }
    }
}
