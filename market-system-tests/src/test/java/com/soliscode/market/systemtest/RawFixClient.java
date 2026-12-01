/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.soliscode.market.test.fix.standard.FixDictionary;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182: an order-entry client that sends exact bytes in any FIX version, and keeps each message it
/// gets as text, with `|` for SOH. It answers test requests, and nothing else by itself.
///
/// Thread safety: sends are synchronized, and the messages kept may be read by any thread.
final class RawFixClient implements AutoCloseable {

    static final String FIX44 = "FIX.4.4";
    static final String FIXT = "FIXT.1.1";

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");
    private static final Set<String> SESSION_TYPES = Set.of("0", "1", "2", "3", "4", "5", "A");
    private static final Pattern HEADER_FIELD = Pattern.compile("(8|9|34|35|43|49|52|56|97|122|1128)=.*");

    private final String version;
    private final String compId;
    private final String venueCompId;
    private final Socket socket;
    private final List<String> received = new CopyOnWriteArrayList<>();
    private volatile boolean closed;
    private int nextSeqNum;

    /// Connects, and sends nothing.
    RawFixClient(final int port, final String versionArg, final String compIdArg, final String venueCompIdArg,
            final int firstSeqNum) throws IOException {
        this.version = versionArg;
        this.compId = compIdArg;
        this.venueCompId = venueCompIdArg;
        this.nextSeqNum = firstSeqNum;
        this.socket = new Socket("localhost", port);
        Thread.ofPlatform().daemon().name("raw-fix-" + compIdArg).start(this::read);
    }

    /// Logs on (with `1137=9` on FIXT.1.1), and returns the venue's Logon.
    String logon(final String fields) throws IOException {
        send("A", "98=0|108=30|" + (version.equals(FIXT) ? "1137=9|" : "") + fields);
        String reply = await(m -> type(m).equals("A") || type(m).equals("5"), "the Logon's reply");
        assertThat(type(reply)).as("the Logon is accepted: %s", reply).isEqualTo("A");
        return reply;
    }

    /// The time now, as an application message's `TransactTime`.
    static String now() {
        return ZonedDateTime.now(ZoneOffset.UTC).format(TIME);
    }

    synchronized void send(final String msgType, final String body) throws IOException {
        sendWithHeader(msgType, "", body);
    }

    /// Sends a message with more header fields, `1128` for one.
    synchronized void sendWithHeader(final String msgType, final String header, final String body)
            throws IOException {
        String rest = "35=" + msgType + "|49=" + compId + "|56=" + venueCompId + "|34=" + nextSeqNum++ + "|52="
                + now() + "|" + header + body;
        String message = ("8=" + version + "|9=" + rest.length() + "|" + rest).replace('|', '\u0001');
        int sum = message.chars().sum() & 0xFF;
        socket.getOutputStream().write((message + String.format("10=%03d\u0001", sum))
                .getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    private void read() {
        try {
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (int b = in.read(); b >= 0; b = in.read()) {
                bytes.write(b);
                String text = b == 1 ? bytes.toString(StandardCharsets.US_ASCII).replace('\u0001', '|') : "";
                if (text.matches("(?s).*\\|10=\\d{3}\\|")) {
                    bytes.reset();
                    received.add(text);
                    if (type(text).equals("1")) {
                        send("0", "112=" + value(text, 112) + "|");
                    }
                }
            }
        } catch (final IOException e) {
            // closed, by either side
        }
        closed = true;
    }

    /// Every message received, in order.
    List<String> received() {
        return List.copyOf(received);
    }

    /// The application messages received, in order.
    List<String> application() {
        return received.stream().filter(m -> !SESSION_TYPES.contains(type(m))).toList();
    }

    /// Waits for the first message that matches, from the first received.
    String await(final Predicate<String> match, final String what) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (true) {
            for (final String message : received) {
                if (match.test(message)) {
                    return message;
                }
            }
            assertThat(System.nanoTime()).as("%s did not arrive; received %s", what, received).isLessThan(deadline);
            LockSupport.parkNanos(1_000_000L);
        }
    }

    /// Waits for the report of a request with this `ExecType`.
    String report(final String clOrdId, final char execType) {
        return await(m -> type(m).equals("8") && value(m, 11).equals(clOrdId)
                && value(m, 150).equals(String.valueOf(execType)), "150=" + execType + " for " + clOrdId);
    }

    /// Waits until every message sent before this was handled: the venue answers in order.
    void settle() throws IOException {
        String id = "SETTLE" + System.nanoTime();
        send("1", "112=" + id + "|");
        await(m -> type(m).equals("0") && value(m, 112).equals(id), "the answer to a test request");
    }

    /// The sequence number the next message will have.
    synchronized int nextSeqNum() {
        return nextSeqNum;
    }

    /// The last sequence number the venue sent, resent messages aside.
    int lastReceivedSeqNum() {
        return received.stream().filter(m -> !value(m, 43).equals("Y")).mapToInt(m -> Integer.parseInt(value(m, 34)))
                .max().orElse(0);
    }

    /// Has the dealer quote `offer` for 100 AAPL on this client's request, and returns the venue's id of
    /// the quote this client is shown.
    String requestQuote(final RawFixClient dealer, final String quoteReqId, final String offer,
            final String entryFields) throws IOException {
        send("R", "131=" + quoteReqId + "|146=1|55=AAPL|54=1|38=100|" + entryFields);
        String acknowledged = await(m -> type(m).equals("AI") && value(m, 131).equals(quoteReqId), "the RFQ's AI");
        String rfq = value(acknowledged, 117);
        dealer.await(m -> type(m).equals("R") && value(m, 131).equals(rfq), "the invitation");
        dealer.send("S", "131=" + rfq + "|117=D-" + quoteReqId + "|537=1|55=AAPL|133=" + offer + "|38=100|");
        return value(await(m -> type(m).equals("S") && value(m, 131).equals(quoteReqId), "the quote"), 117);
    }

    /// Takes a quote.
    void hit(final String quoteRespId, final String venueQuoteId) throws IOException {
        send("AJ", "693=" + quoteRespId + "|117=" + venueQuoteId + "|694=1|55=AAPL|54=1|38=100|");
    }

    boolean isClosed() {
        return closed;
    }

    /// Logs out, and waits for the venue's Logout.
    void logout() throws IOException {
        send("5", "");
        await(m -> type(m).equals("5"), "the Logout's reply");
        close();
    }

    /// What is wrong with the application messages received, by the FIX 5.0 SP2 dictionary and frame.
    List<String> sp2Problems() {
        List<String> problems = new CopyOnWriteArrayList<>();
        for (final String message : application()) {
            if (!message.startsWith("8=FIXT.1.1|") || !value(message, 1128).equals("9")) {
                problems.add("frame: " + message);
            }
            StringBuilder body = new StringBuilder("35=" + type(message) + "|");
            boolean header = true;
            for (final String field : message.split("\\|")) {
                header = header && HEADER_FIELD.matcher(field).matches();
                if (!header && !field.startsWith("10=")) {
                    body.append(field).append('|');
                }
            }
            FixDictionary.fix50Sp2().problems(body.toString().replace('|', '\u0001'))
                    .forEach(p -> problems.add(p + ": " + message));
        }
        return problems;
    }

    static String type(final String message) {
        return value(message, 35);
    }

    /// The first value of a tag, empty if it is not there.
    static String value(final String message, final int tag) {
        Matcher field = Pattern.compile("(?:^|\\|)" + tag + "=([^|]*)\\|").matcher(message);
        return field.find() ? field.group(1) : "";
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
