package com.soliscode.market.test.marketdata;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.builder.HeartbeatEncoder;
import com.soliscode.market.session.artiogen.builder.LogonEncoder;
import com.soliscode.market.session.artiogen.builder.LogoutEncoder;
import com.soliscode.market.session.artiogen.builder.MarketDataRequestEncoder;
import com.soliscode.market.session.artiogen.builder.ResendRequestEncoder;
import com.soliscode.market.session.artiogen.builder.SequenceResetEncoder;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// T-0266 — a FIX 4.4 market-data client whose session outlives its connection, as a client of a
/// venue whose market-data sessions survive a failover expects: it logs on again without
/// `ResetSeqNumFlag`, continuing its own sequence numbers, and keeps its subscriptions without
/// sending them again.
///
/// It follows the venue's sequence numbers: a message beyond the next expected one (the venue's
/// Logon included) makes it ask for the gap ([#resendRequests]), and a `SequenceReset-GapFill`
/// moves the next expected number on ([#gapFills]). A message below the expected one, other than
/// a duplicate resent, is a sequence error ([#sequenceErrors]): the session did not resume.
///
/// Thread safety: [#connect] and the requests from one thread; the reader on its own.
public final class ResumingMarketDataClient implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ResumingMarketDataClient.class);
    private static final byte SOH = 0x01;
    private static final int MSG_SEQ_NUM = 34;
    private static final int BEGIN_SEQ_NO = 7;
    private static final int NEW_SEQ_NO = 36;
    private static final int GAP_FILL_FLAG = 123;
    private static final int POSS_DUP_FLAG = 43;
    private static final int TEST_REQ_ID = 112;
    private static final DateTimeFormatter SENDING_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private final String senderCompId;
    private final String targetCompId;
    private final AtomicInteger outbound = new AtomicInteger(1);
    private final AtomicInteger expectedInbound = new AtomicInteger(1);
    private final AtomicInteger gapFills = new AtomicInteger();
    private final AtomicInteger resendRequests = new AtomicInteger();
    private final AtomicInteger sequenceErrors = new AtomicInteger();
    private final AtomicInteger logons = new AtomicInteger();
    private final Map<String, BlockingQueue<FixView>> snapshots = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private volatile @Nullable Socket socket;
    private volatile CountDownLatch logon = new CountDownLatch(1);
    private volatile int lastLogonSeqNum;
    private volatile boolean connected;
    private int requestId;

    /// Creates the client, not yet connected.
    ///
    /// @param senderCompIdArg the client's CompID
    /// @param targetCompIdArg the venue's CompID
    public ResumingMarketDataClient(final String senderCompIdArg, final String targetCompIdArg) {
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
    }

    /// Connects and logs on: resetting the sequence numbers the first time, or continuing them.
    ///
    /// @param host the venue's (the balancer's) host
    /// @param port its port
    /// @param reset whether to log on with `ResetSeqNumFlag=Y`
    /// @param timeout how long to wait for the venue's Logon
    /// @return whether the venue answered the Logon in time
    public boolean connect(final String host, final int port, final boolean reset, final Duration timeout) {
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, port), 2_000);
        } catch (final IOException e) {
            LOG.info("ResumingMarketDataClient {}: no connection to {}:{} ({})", senderCompId, host, port,
                    e.toString());
            closeQuietly(s);
            return false;
        }
        this.socket = s;
        this.connected = true;
        this.logon = new CountDownLatch(1);
        if (reset) {
            outbound.set(1);
            expectedInbound.set(1);
        }
        Thread reader = new Thread(() -> read(s), "resuming-md-reader-" + senderCompId);
        reader.setDaemon(true);
        reader.start();
        LogonEncoder encoder = new LogonEncoder();
        encoder.encryptMethod(0);
        encoder.heartBtInt(30);
        encoder.resetSeqNumFlag(reset);
        send(encoder);
        try {
            boolean answered = logon.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!answered) {
                close();
            }
            return answered;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /// Subscribes to a symbol's book (full refresh, five levels).
    ///
    /// @param symbol the symbol
    /// @return the request's `MDReqID`
    public String subscribe(final String symbol) {
        snapshots.computeIfAbsent(symbol, k -> new LinkedBlockingQueue<>());
        String reqId = senderCompId + "-REQ-" + ++requestId;
        MarketDataRequestEncoder encoder = new MarketDataRequestEncoder();
        encoder.mDReqID(reqId);
        encoder.subscriptionRequestType('1');
        encoder.marketDepth(5);
        encoder.mDUpdateType(0);
        encoder.mDEntryTypesGroup(2).mDEntryType('0').next().mDEntryType('1');
        encoder.relatedSymGroup(1).instrument().symbol(symbol);
        send(encoder);
        return reqId;
    }

    /// The next snapshot of a symbol, waiting for it.
    ///
    /// @param symbol the symbol
    /// @param timeout how long to wait
    /// @return the snapshot, or `null` if none arrived
    public @Nullable FixView awaitSnapshot(final String symbol, final Duration timeout) {
        try {
            return snapshots.computeIfAbsent(symbol, k -> new LinkedBlockingQueue<>())
                    .poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /// Drops the snapshots received so far.
    public void clearSnapshots() {
        snapshots.values().forEach(BlockingQueue::clear);
    }

    /// Whether the connection is up.
    ///
    /// @return whether connected
    public boolean connected() {
        return connected;
    }

    /// The `MsgSeqNum` of the venue's last Logon.
    ///
    /// @return the number
    public int lastLogonSeqNum() {
        return lastLogonSeqNum;
    }

    /// The venue's next expected sequence number, as this client follows it.
    ///
    /// @return the number
    public int expectedInbound() {
        return expectedInbound.get();
    }

    /// How many `SequenceReset-GapFill`s the venue sent.
    ///
    /// @return the count
    public int gapFills() {
        return gapFills.get();
    }

    /// How many resend requests this client sent.
    ///
    /// @return the count
    public int resendRequests() {
        return resendRequests.get();
    }

    /// How many messages arrived below the next expected number (not resent duplicates).
    ///
    /// @return the count
    public int sequenceErrors() {
        return sequenceErrors.get();
    }

    /// How many Logons the venue answered.
    ///
    /// @return the count
    public int logons() {
        return logons.get();
    }

    /// Logs out and closes the connection; the session's numbers are kept for the next [#connect].
    public void logout() {
        if (connected) {
            send(new LogoutEncoder());
        }
        close();
    }

    @Override
    public void close() {
        connected = false;
        Socket s = socket;
        socket = null;
        if (s != null) {
            closeQuietly(s);
        }
    }

    private void read(final Socket s) {
        try {
            InputStream in = s.getInputStream();
            byte[] buffer = new byte[256 * 1024];
            int filled = 0;
            while (true) {
                int read = in.read(buffer, filled, buffer.length - filled);
                if (read < 0) {
                    break;
                }
                filled += read;
                int consumed = 0;
                int end;
                while ((end = messageEnd(buffer, consumed, filled)) >= 0) {
                    onMessage(buffer, consumed, end - consumed);
                    consumed = end;
                }
                System.arraycopy(buffer, consumed, buffer, 0, filled - consumed);
                filled -= consumed;
            }
        } catch (final IOException | RuntimeException e) {
            if (connected) {
                LOG.info("ResumingMarketDataClient {}: connection lost ({})", senderCompId, e.toString());
            }
        } finally {
            if (s.equals(socket)) {
                connected = false;
            }
        }
    }

    private void onMessage(final byte[] bytes, final int offset, final int length) {
        FixView view;
        try {
            view = new ArtioFixView(bytes, offset, length);
        } catch (final RuntimeException e) {
            return;
        }
        String type = view.msgType();
        if (type == null) {
            return;
        }
        int seq = view.isSetField(MSG_SEQ_NUM) ? view.getInt(MSG_SEQ_NUM) : 0;
        boolean possDup = view.isSetField(POSS_DUP_FLAG) && view.getChar(POSS_DUP_FLAG) == 'Y';
        if ("4".equals(type)) {
            // SequenceReset: the gap it fills is skipped.
            boolean gapFill = view.isSetField(GAP_FILL_FLAG) && view.getChar(GAP_FILL_FLAG) == 'Y';
            if (gapFill) {
                gapFills.incrementAndGet();
            }
            LOG.info("ResumingMarketDataClient {}: SequenceReset {} at {}: next {}", senderCompId,
                    gapFill ? "GapFill" : "Reset", seq, view.getInt(NEW_SEQ_NO));
            expectedInbound.accumulateAndGet(view.getInt(NEW_SEQ_NO), Math::max);
            return;
        }
        int expected = expectedInbound.get();
        if (seq > expected) {
            resendRequests.incrementAndGet();
            LOG.info("ResumingMarketDataClient {}: {} at {}, {} expected: asking for {} onwards", senderCompId, type,
                    seq, expected, expected);
            ResendRequestEncoder resend = new ResendRequestEncoder();
            resend.beginSeqNo(expected);
            resend.endSeqNo(0);
            send(resend);
            // The gap is filled by the venue's answer; this message counts as received.
            expectedInbound.set(seq + 1);
        } else if (seq < expected) {
            if (!possDup) {
                sequenceErrors.incrementAndGet();
                LOG.warn("ResumingMarketDataClient {}: {} with MsgSeqNum {} below the expected {}", senderCompId,
                        type, seq, expected);
            }
            return;
        } else {
            expectedInbound.set(seq + 1);
        }
        switch (type) {
            case "A" -> {
                lastLogonSeqNum = seq;
                logons.incrementAndGet();
                logon.countDown();
            }
            case "1" -> {
                HeartbeatEncoder heartbeat = new HeartbeatEncoder();
                if (view.isSetField(TEST_REQ_ID)) {
                    heartbeat.testReqID(view.getString(TEST_REQ_ID));
                }
                send(heartbeat);
            }
            case "2" -> {
                // A resend request of the venue: nothing worth resending; fill the gap.
                ResendRequestFill.fill(this, view.getInt(BEGIN_SEQ_NO));
            }
            case "W" -> {
                LOG.info("ResumingMarketDataClient {}: snapshot {} at {}: {} entries, first {}", senderCompId,
                        view.isSetField(FixTags.SYMBOL) ? view.getString(FixTags.SYMBOL) : "?", seq,
                        view.isSetField(FixTags.NO_MD_ENTRIES) ? view.getInt(FixTags.NO_MD_ENTRIES) : 0,
                        view.isSetField(FixTags.MD_ENTRY_PX) ? view.getString(FixTags.MD_ENTRY_PX) : "-");
                if (view.isSetField(FixTags.SYMBOL)) {
                    snapshots.computeIfAbsent(view.getString(FixTags.SYMBOL), k -> new LinkedBlockingQueue<>())
                            .offer(view);
                }
            }
            default -> {
                // heartbeats, logouts, rejects
            }
        }
    }

    /// Answers the venue's resend request with a gap fill up to this client's next number.
    private static final class ResendRequestFill {
        private ResendRequestFill() {
        }

        static void fill(final ResumingMarketDataClient client, final int from) {
            SequenceResetEncoder reset = new SequenceResetEncoder();
            reset.gapFillFlag(true);
            reset.newSeqNo(client.outbound.get());
            client.sendAt(reset, from);
        }
    }

    private void send(final Encoder encoder) {
        sendAt(encoder, -1);
    }

    private void sendAt(final Encoder encoder, final int seqNum) {
        SessionHeaderEncoder header = encoder.header();
        header.beginString("FIX.4.4");
        header.senderCompID(senderCompId);
        header.targetCompID(targetCompId);
        header.msgSeqNum(seqNum > 0 ? seqNum : outbound.getAndIncrement());
        if (seqNum > 0) {
            header.possDupFlag(true);
        }
        header.sendingTime(SENDING_TIME.format(LocalDateTime.now(ZoneOffset.UTC))
                .getBytes(StandardCharsets.US_ASCII));
        byte[] backing = new byte[16 * 1024];
        MutableAsciiBuffer ascii = new MutableAsciiBuffer(new UnsafeBuffer(backing));
        long result = encoder.encode(ascii, 0);
        Socket s = socket;
        if (s == null) {
            return;
        }
        try {
            synchronized (writeLock) {
                OutputStream out = s.getOutputStream();
                out.write(backing, Encoder.offset(result), Encoder.length(result));
                out.flush();
            }
        } catch (final IOException e) {
            LOG.info("ResumingMarketDataClient {}: send failed ({})", senderCompId, e.toString());
        }
    }

    private static int messageEnd(final byte[] buffer, final int from, final int to) {
        for (int i = from; i + 4 < to; i++) {
            if (buffer[i] == SOH && buffer[i + 1] == '1' && buffer[i + 2] == '0' && buffer[i + 3] == '=') {
                for (int j = i + 4; j < to; j++) {
                    if (buffer[j] == SOH) {
                        return j + 1;
                    }
                }
                return -1;
            }
        }
        return -1;
    }

    private static void closeQuietly(final Socket s) {
        try {
            s.close();
        } catch (final IOException e) {
            // closing
        }
    }
}
