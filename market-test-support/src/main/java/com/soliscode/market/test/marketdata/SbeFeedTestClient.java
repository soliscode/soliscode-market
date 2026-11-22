/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.sbe.v1.generated.MessageHeaderDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.SnapshotFullRefreshDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.TradeReportDecoder;
import com.soliscode.market.test.fix.FixFraming;

import io.aeron.Aeron;
import io.aeron.Subscription;

/// T-0232 — a client of the venue's SBE market-data feed (F-037) for system tests.
///
/// The feed has two parts, and so has the client:
///
///   - **Control plane.** A FIX 4.4 session to the feed's control-plane port, over a plain
///     socket: Logon, then `MarketDataRequest (35=V)` requests, each answered by the venue with
///     one or more `35=Y` replies ([#request], [#awaitReplies]).
///   - **Data.** An Aeron subscription to the feed's live channel, joined from the endpoint an
///     accept reply names ([#listen]), decoding the SBE messages published there
///     ([#awaitTrade], [#awaitSnapshot]).
///
/// The client keeps everything it receives, so a test can wait for a message that arrived
/// before it asked.
///
/// Thread safety: one test thread calls the public methods; two daemon threads read the socket
/// and poll the subscription.
public final class SbeFeedTestClient implements AutoCloseable {

    /// A `35=Y` reply from the control plane: its tags and values, in message order.
    ///
    /// @param fields tag → value
    public record Reply(Map<Integer, String> fields) {

        /// The reply's `MDReqID (262)`.
        ///
        /// @return the request id, or `null`
        public @Nullable String mdReqId() {
            return fields.get(262);
        }

        /// Whether the reply is a reject (`MDReqRejReason (281)` or `Text (58)` present).
        ///
        /// @return `true` for a reject
        public boolean isReject() {
            return fields.containsKey(281) || fields.containsKey(58);
        }
    }

    /// A `TradeReport` from the live channel.
    ///
    /// @param seqNum the channel sequence number
    /// @param instrumentId the instrument
    /// @param tradeId the venue's trade (fill) id
    /// @param price the price at the venue's scale: the ×10⁹ mantissa of the `Price` composite
    ///              (`PriceScale`, ADR 046)
    /// @param quantity the quantity
    public record Trade(long seqNum, int instrumentId, long tradeId, long price, long quantity) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(SbeFeedTestClient.class);
    private static final char SOH = (char) 0x01;
    private static final DateTimeFormatter SENDING_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private final String host;
    private final int controlPort;
    private final String senderCompId;
    private final String targetCompId;
    private final String aeronDirectory;

    private final List<Reply> replies = new CopyOnWriteArrayList<>();
    private final List<Trade> trades = new CopyOnWriteArrayList<>();
    private final List<Integer> snapshots = new CopyOnWriteArrayList<>();
    private final List<String> sessionMessages = new CopyOnWriteArrayList<>();

    private volatile boolean running;
    private @Nullable Socket socket;
    private @Nullable OutputStream out;
    private @Nullable Aeron aeron;
    private volatile @Nullable Subscription subscription;
    private int outSeqNum;
    private int requestCounter;

    /// Creates a client; nothing is connected until [#start].
    ///
    /// @param hostArg the venue host
    /// @param controlPortArg the feed's control-plane FIX port (`market.md-sbe.control-plane.fix.port`)
    /// @param senderCompIdArg this client's CompID (a session the venue's membership knows)
    /// @param targetCompIdArg the venue's CompID
    /// @param aeronDirectoryArg the venue's media driver directory
    public SbeFeedTestClient(final String hostArg, final int controlPortArg, final String senderCompIdArg,
            final String targetCompIdArg, final String aeronDirectoryArg) {
        this.host = hostArg;
        this.controlPort = controlPortArg;
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
        this.aeronDirectory = aeronDirectoryArg;
    }

    /// Connects to the control plane and logs on. The data channel is joined later, from what
    /// an accept reply says ([#listen]).
    ///
    /// @throws IOException if the control-plane connection fails
    public void start() throws IOException {
        running = true;
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDirectory));
        startControl(new Socket(host, controlPort));
    }

    /// Starts the control-plane session on a connected socket: reads it, and logs on.
    ///
    /// @param control the connection
    /// @throws IOException if the Logon cannot be sent
    void startControl(final Socket control) throws IOException {
        running = true;
        socket = control;
        out = control.getOutputStream();
        InputStream in = control.getInputStream();
        daemon("sbe-feed-test-control", () -> readControl(in));
        sendFix("35=A", "98=0" + SOH + "108=30" + SOH + "141=Y" + SOH);
        await(Duration.ofSeconds(20), () -> sessionMessages.stream().anyMatch(m -> m.contains(SOH + "35=A" + SOH)),
                "control-plane Logon reply");
    }

    /// Sends one `MarketDataRequest (35=V)` naming every symbol in `symbols`.
    ///
    /// @param subscriptionRequestType `'1'` to subscribe, `'2'` to unsubscribe
    /// @param symbols the instruments, each a `Symbol (55)` in the request's `NoRelatedSym` group
    /// @return the request's `MDReqID`
    public synchronized String request(final char subscriptionRequestType, final String... symbols) {
        String mdReqId = "SBEREQ-" + ++requestCounter;
        StringBuilder body = new StringBuilder()
                .append("262=").append(mdReqId).append(SOH)
                .append("263=").append(subscriptionRequestType).append(SOH)
                .append("264=0").append(SOH)
                .append("267=2").append(SOH).append("269=0").append(SOH).append("269=1").append(SOH)
                .append("146=").append(symbols.length).append(SOH);
        for (final String symbol : symbols) {
            body.append("55=").append(symbol).append(SOH);
        }
        try {
            sendFix("35=V", body.toString());
        } catch (final IOException e) {
            throw new IllegalStateException("could not send the control-plane request", e);
        }
        return mdReqId;
    }

    /// Joins the feed's live channel named by an accept reply: tag `10001`, an endpoint
    /// descriptor `<Aeron channel URI>;stream=<stream id>`. This is all a subscriber has to go
    /// on, so the client uses nothing else. Does nothing if already listening.
    ///
    /// @param accept an accept reply from the control plane
    /// @throws IllegalStateException if the reply names no live channel
    public synchronized void listen(final Reply accept) {
        if (subscription != null) {
            return;
        }
        String endpoint = accept.fields().get(10001);
        int at = endpoint == null ? -1 : endpoint.lastIndexOf(";stream=");
        if (endpoint == null || at < 0) {
            throw new IllegalStateException("The accept reply names no live channel (10001): " + accept.fields());
        }
        Aeron client = aeron;
        if (client == null) {
            throw new IllegalStateException("not started");
        }
        Subscription live = client.addSubscription(endpoint.substring(0, at),
                Integer.parseInt(endpoint.substring(at + ";stream=".length())));
        subscription = live;
        daemon("sbe-feed-test-data", () -> pollData(live));
        await(Duration.ofSeconds(10), live::isConnected, "the live channel's publisher on " + endpoint);
    }

    /// Waits for `count` replies to a request and returns them in arrival order.
    ///
    /// @param mdReqId the request's id
    /// @param count how many replies to wait for
    /// @param timeout how long to wait
    /// @return the replies
    public List<Reply> awaitReplies(final String mdReqId, final int count, final Duration timeout) {
        await(timeout, () -> repliesTo(mdReqId).size() >= count, count + " control-plane replies to " + mdReqId);
        return repliesTo(mdReqId);
    }

    /// The replies received so far to a request.
    ///
    /// @param mdReqId the request's id
    /// @return the replies, in arrival order
    public List<Reply> repliesTo(final String mdReqId) {
        List<Reply> matching = new ArrayList<>();
        for (final Reply reply : replies) {
            if (mdReqId.equals(reply.mdReqId())) {
                matching.add(reply);
            }
        }
        return matching;
    }

    /// Waits for a trade on the live channel that matches `predicate`.
    ///
    /// @param predicate which trade
    /// @param timeout how long to wait
    /// @return the first matching trade received
    public Trade awaitTrade(final Predicate<Trade> predicate, final Duration timeout) {
        await(timeout, () -> trades.stream().anyMatch(predicate), "a matching SBE TradeReport");
        return trades.stream().filter(predicate).findFirst().orElseThrow();
    }

    /// The trades received so far, in arrival order.
    ///
    /// @return the trades
    public List<Trade> trades() {
        return List.copyOf(trades);
    }

    /// Waits for a `SnapshotFullRefresh` of an instrument on the live channel.
    ///
    /// @param instrumentId the instrument
    /// @param timeout how long to wait
    public void awaitSnapshot(final int instrumentId, final Duration timeout) {
        await(timeout, () -> snapshots.contains(instrumentId), "an SBE snapshot of instrument " + instrumentId);
    }

    /// Whether the live channel's subscription has a connected publisher.
    ///
    /// @return `true` once the venue's publication is connected
    public boolean isLiveChannelConnected() {
        Subscription live = subscription;
        return live != null && live.isConnected();
    }

    @Override
    public void close() {
        running = false;
        try {
            Socket control = socket;
            if (control != null) {
                control.close();
            }
        } catch (final IOException e) {
            LOG.debug("closing the control-plane socket: {}", e.toString());
        }
        Subscription live = subscription;
        if (live != null) {
            live.close();
        }
        Aeron client = aeron;
        if (client != null) {
            client.close();
        }
    }

    // ------------------------------------------------------------------
    // control plane
    // ------------------------------------------------------------------

    private synchronized void sendFix(final String msgType, final String bodyFields) throws IOException {
        String body = msgType + SOH
                + "34=" + ++outSeqNum + SOH
                + "49=" + senderCompId + SOH
                + "56=" + targetCompId + SOH
                + "52=" + SENDING_TIME.format(Instant.ofEpochMilli(System.currentTimeMillis())) + SOH
                + bodyFields;
        String unchecked = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH + body;
        int sum = 0;
        for (final byte b : unchecked.getBytes(StandardCharsets.US_ASCII)) {
            sum += b & 0xFF;
        }
        String frame = unchecked + "10=" + String.format("%03d", sum & 0xFF) + SOH;
        OutputStream stream = out;
        if (stream == null) {
            throw new IOException("not connected");
        }
        stream.write(frame.getBytes(StandardCharsets.US_ASCII));
        stream.flush();
    }

    private void readControl(final InputStream in) {
        try {
            FixFraming.read(in, 64 * 1024, () -> running, (bytes, offset, length) -> {
                try {
                    onControlMessage(new String(bytes, offset, length, StandardCharsets.US_ASCII));
                } catch (final IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (final IOException | UncheckedIOException e) {
            if (running) {
                LOG.warn("control-plane read failed: {}", e.toString());
            }
        }
    }

    /// A control-plane message's fields, tag → value, in message order.
    ///
    /// @param message the message
    /// @return its fields
    static Map<Integer, String> fields(final String message) {
        Map<Integer, String> fields = new LinkedHashMap<>();
        for (final String field : message.split(String.valueOf(SOH), -1)) {
            int eq = field.indexOf('=');
            if (eq > 0) {
                fields.put(Integer.parseInt(field.substring(0, eq)), field.substring(eq + 1));
            }
        }
        return fields;
    }

    private void onControlMessage(final String message) throws IOException {
        Map<Integer, String> fields = fields(message);
        String msgType = fields.get(35);
        if ("Y".equals(msgType)) {
            replies.add(new Reply(fields));
        } else {
            sessionMessages.add(SOH + message);
            if ("1".equals(msgType)) {
                // TestRequest: answer with a Heartbeat echoing TestReqID (112).
                sendFix("35=0", "112=" + fields.getOrDefault(112, "") + SOH);
            }
        }
    }

    // ------------------------------------------------------------------
    // data
    // ------------------------------------------------------------------

    private void pollData(final Subscription live) {
        MessageHeaderDecoder header = new MessageHeaderDecoder();
        TradeReportDecoder trade = new TradeReportDecoder();
        SnapshotFullRefreshDecoder snapshot = new SnapshotFullRefreshDecoder();
        while (running) {
            int fragments = live.poll((buffer, offset, length, aeronHeader) ->
                    onData(buffer, offset, header, trade, snapshot), 64);
            if (fragments == 0) {
                LockSupport.parkNanos(1_000_000L);
            }
        }
    }

    private void onData(final DirectBuffer buffer, final int offset, final MessageHeaderDecoder header,
            final TradeReportDecoder trade, final SnapshotFullRefreshDecoder snapshot) {
        header.wrap(buffer, offset);
        int body = offset + MessageHeaderDecoder.ENCODED_LENGTH;
        if (header.templateId() == TradeReportDecoder.TEMPLATE_ID) {
            trade.wrap(buffer, body, header.blockLength(), header.version());
            trades.add(new Trade(trade.seqNum(), (int) trade.instrumentId(), trade.tradeId(), trade.price().mantissa(),
                    trade.quantity()));
        } else if (header.templateId() == SnapshotFullRefreshDecoder.TEMPLATE_ID) {
            snapshot.wrap(buffer, body, header.blockLength(), header.version());
            snapshots.add((int) snapshot.instrumentId());
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static void daemon(final String name, final Runnable body) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.start();
    }

    private static void await(final Duration timeout, final java.util.function.BooleanSupplier done,
            final String what) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                throw new AssertionError("Timed out after " + timeout + " waiting for " + what);
            }
            LockSupport.parkNanos(5_000_000L);
        }
    }
}
