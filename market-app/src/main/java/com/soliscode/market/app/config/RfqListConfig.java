package com.soliscode.market.app.config;

import java.util.List;
import java.util.Locale;

import org.jspecify.annotations.Nullable;
import org.springframework.core.env.Environment;

/// T-0355 (Feature 011 Rule RF-LS, design "Lists"): the settings of RFQ lists and of the order-entry
/// engine's FIX message buffers a list must fit, read from the environment, and their start-up checks.
///
/// The list settings are the venue's: a list spans instruments, so they have no instrument or group
/// level. Unset, the quote window is the line's instrument's and the selection timeout the venue's.
///
/// @param maxLines `market.rfq.list.max-lines`: the most lines a list may have, 1 to [#MAX_LINES]
/// @param rejectWholeList `market.rfq.list.reject-mode` is `WHOLE_LIST`: a refused line refuses the list
/// @param wholeListInvitation `market.rfq.list.invitation` is `WHOLE_LIST`: one QuoteRequest a dealer
/// @param perLineListId `market.rfq.list.per-line-list-id` is `RFQ_REQ_ID`: a `PER_LINE` invitation
///     carries the list's id in RFQReqID (644)
/// @param quoteWindowSeconds `market.rfq.list.quote-window-seconds`, 0 when unset
/// @param selectionTimeoutSeconds `market.rfq.list.selection-timeout-seconds`, -1 when unset
/// @param receiverBufferBytes `market.artio.engine.receiver-buffer-size`
/// @param sessionBufferBytes `market.artio.engine.session-buffer-size`
public record RfqListConfig(int maxLines, boolean rejectWholeList, boolean wholeListInvitation,
                            boolean perLineListId, int quoteWindowSeconds, int selectionTimeoutSeconds,
                            int receiverBufferBytes, int sessionBufferBytes) {

    /// The prefix of the list settings.
    public static final String LIST_PREFIX = "market.rfq.list.";
    /// The prefix of the order-entry engine's settings.
    public static final String ARTIO_ENGINE_PREFIX = "market.artio.engine.";
    /// The most lines a list may have.
    public static final String MAX_LINES_KEY = LIST_PREFIX + "max-lines";
    /// Whether an invalid line refuses itself or the list.
    public static final String REJECT_MODE_KEY = LIST_PREFIX + "reject-mode";
    /// One invitation a line, or one a dealer.
    public static final String INVITATION_KEY = LIST_PREFIX + "invitation";
    /// Under `PER_LINE`, whether the invitation carries the list's id.
    public static final String PER_LINE_LIST_ID_KEY = LIST_PREFIX + "per-line-list-id";
    /// When a line without ExpireTime closes.
    public static final String QUOTE_WINDOW_KEY = LIST_PREFIX + "quote-window-seconds";
    /// A line's selection timeout.
    public static final String SELECTION_TIMEOUT_KEY = LIST_PREFIX + "selection-timeout-seconds";
    /// The largest FIX message the order-entry engine reads.
    public static final String RECEIVER_BUFFER_KEY = ARTIO_ENGINE_PREFIX + "receiver-buffer-size";
    /// The largest FIX message an order-entry session sends.
    public static final String SESSION_BUFFER_KEY = ARTIO_ENGINE_PREFIX + "session-buffer-size";

    /// The default most lines.
    public static final int DEFAULT_MAX_LINES = 50;
    /// The ceiling of `max-lines`.
    public static final int MAX_LINES = 300;
    /// Artio's default buffer sizes, and the least either may be.
    public static final int DEFAULT_BUFFER_BYTES = 16 * 1024;
    /// The most either buffer may be.
    public static final int MAX_BUFFER_BYTES = 1024 * 1024;
    /// Room left in the session's buffer for the header the session adds (as T-0343's SecurityList).
    public static final int HEADER_ROOM_BYTES = 2 * 1024;
    /// The largest entry of a `WHOLE_LIST` invitation the venue writes: Symbol and SecurityID at their
    /// 64-character limit, SecurityIDSource, the instrument's reference fields, Side, OrderQty,
    /// QuoteType, ExpireTime, TransactTime and one Parties entry.
    public static final int INVITATION_ENTRY_BYTES = 352;
    /// The largest entry of the whole-list QuoteRequestReject: Symbol and SecurityID as sent, at their
    /// 64-character limit, and SecurityIDSource.
    public static final int REJECT_ENTRY_BYTES = 160;
    /// A requester's line of the fields the venue reads: Symbol and SecurityID at their 64-character
    /// limit, SecurityIDSource, Side, OrderQty, QuoteType, ExpireTime, Account, TransactTime and one
    /// Parties entry; the warning on the receiver buffer counts lines of this size.
    public static final int REQUEST_ENTRY_BYTES = 256;

    /// The defaults: what an environment that sets none of the keys gives.
    public static final RfqListConfig DEFAULTS = new RfqListConfig(DEFAULT_MAX_LINES, false, false, true, 0, -1,
            DEFAULT_BUFFER_BYTES, DEFAULT_BUFFER_BYTES);

    /// Reads the settings. A value that is not an integer or not one of a key's names is read as the
    /// default here; [#validateLists] and [#validateBuffers] refuse it.
    ///
    /// @param environment the environment, or `null` for the defaults
    /// @return the settings
    public static RfqListConfig from(final @Nullable Environment environment) {
        if (environment == null) {
            return DEFAULTS;
        }
        return new RfqListConfig(
                intOr(environment, MAX_LINES_KEY, DEFAULT_MAX_LINES),
                "WHOLE_LIST".equals(upper(environment, REJECT_MODE_KEY)),
                "WHOLE_LIST".equals(upper(environment, INVITATION_KEY)),
                !"NONE".equals(upper(environment, PER_LINE_LIST_ID_KEY)),
                intOr(environment, QUOTE_WINDOW_KEY, 0),
                intOr(environment, SELECTION_TIMEOUT_KEY, -1),
                intOr(environment, RECEIVER_BUFFER_KEY, DEFAULT_BUFFER_BYTES),
                intOr(environment, SESSION_BUFFER_KEY, DEFAULT_BUFFER_BYTES));
    }

    /// The order-entry engine's buffers: checked whether or not RFQ is enabled.
    ///
    /// @param environment the environment
    /// @param errors the start-up refusals so far
    public static void validateBuffers(final Environment environment, final List<String> errors) {
        Integer receiver = integer(environment, RECEIVER_BUFFER_KEY, errors);
        Integer session = integer(environment, SESSION_BUFFER_KEY, errors);
        int r = receiver != null ? receiver : DEFAULT_BUFFER_BYTES;
        int s = session != null ? session : DEFAULT_BUFFER_BYTES;
        checkRange(RECEIVER_BUFFER_KEY, r, DEFAULT_BUFFER_BYTES, MAX_BUFFER_BYTES, errors);
        checkRange(SESSION_BUFFER_KEY, s, DEFAULT_BUFFER_BYTES, MAX_BUFFER_BYTES, errors);
        if (r < s) {
            errors.add(RECEIVER_BUFFER_KEY + "=" + r + " is below " + SESSION_BUFFER_KEY + "=" + s
                    + ": the FIX engine needs its receiver buffer at least as large as its session buffer");
        }
    }

    /// The list settings, where RFQ is enabled: each in its range, and the largest message a list
    /// makes the venue write within the session's buffer.
    ///
    /// @param environment the environment
    /// @param maxTimerSeconds `market.rfq.quote-window.max-timer-seconds`
    /// @param negotiationTimeoutSeconds `market.rfq.negotiation-timeout-seconds`
    /// @param errors the start-up refusals so far
    /// @param warnings the warnings so far
    public static void validateLists(final Environment environment, final long maxTimerSeconds,
                                     final int negotiationTimeoutSeconds, final List<String> errors,
                                     final List<String> warnings) {
        Integer maxLines = integer(environment, MAX_LINES_KEY, errors);
        if (maxLines != null) {
            checkRange(MAX_LINES_KEY, maxLines, 1, MAX_LINES, errors);
        }
        checkName(environment, REJECT_MODE_KEY, errors, "INVALID_LINES", "WHOLE_LIST");
        checkName(environment, INVITATION_KEY, errors, "PER_LINE", "WHOLE_LIST");
        checkName(environment, PER_LINE_LIST_ID_KEY, errors, "RFQ_REQ_ID", "NONE");
        Integer window = integer(environment, QUOTE_WINDOW_KEY, errors);
        if (window != null) {
            checkRange(QUOTE_WINDOW_KEY, window, 1, (int) Math.min(Integer.MAX_VALUE, maxTimerSeconds), errors);
        }
        Integer selection = integer(environment, SELECTION_TIMEOUT_KEY, errors);
        if (selection != null) {
            if (selection < 0) {
                errors.add(SELECTION_TIMEOUT_KEY + "=" + selection + " must be 0 or more");
            } else if (selection > 0 && selection < negotiationTimeoutSeconds) {
                warnings.add(SELECTION_TIMEOUT_KEY + "=" + selection + " < market.rfq.negotiation-timeout-seconds="
                        + negotiationTimeoutSeconds + ": a COUNTER initiated near the selection timeout may expire "
                        + "before the negotiation timer fires");
            }
        }
        RfqListConfig config = from(environment);
        int room = config.sessionBufferBytes() - HEADER_ROOM_BYTES;
        int lines = Math.max(1, Math.min(config.maxLines(), MAX_LINES));
        if (lines * REJECT_ENTRY_BYTES > room) {
            errors.add(MAX_LINES_KEY + "=" + lines + ": a QuoteRequestReject naming every line ("
                    + REJECT_ENTRY_BYTES + " bytes a line) would not fit " + SESSION_BUFFER_KEY + "="
                    + config.sessionBufferBytes() + " less " + HEADER_ROOM_BYTES + " bytes for the header");
        }
        if (config.wholeListInvitation() && lines * INVITATION_ENTRY_BYTES > room) {
            errors.add(MAX_LINES_KEY + "=" + lines + " with " + INVITATION_KEY + "=WHOLE_LIST: an invitation of every "
                    + "line (" + INVITATION_ENTRY_BYTES + " bytes a line) would not fit " + SESSION_BUFFER_KEY + "="
                    + config.sessionBufferBytes() + " less " + HEADER_ROOM_BYTES + " bytes for the header; at most "
                    + room / INVITATION_ENTRY_BYTES + " lines fit, or raise " + SESSION_BUFFER_KEY);
        }
        if (lines * REQUEST_ENTRY_BYTES > config.receiverBufferBytes() - HEADER_ROOM_BYTES) {
            warnings.add(MAX_LINES_KEY + "=" + lines + ": a list of lines of " + REQUEST_ENTRY_BYTES
                    + " bytes would not fit " + RECEIVER_BUFFER_KEY + "=" + config.receiverBufferBytes()
                    + "; a FIX message longer than the receiver buffer is never read, and its session stalls "
                    + "until its heartbeat times out");
        }
    }

    private static void checkRange(final String key, final int value, final int min, final int max,
                                   final List<String> errors) {
        if (value < min || value > max) {
            errors.add(key + "=" + value + " must be from " + min + " to " + max);
        }
    }

    private static void checkName(final Environment environment, final String key, final List<String> errors,
                                  final String... names) {
        String value = upper(environment, key);
        if (value == null) {
            return;
        }
        for (final String name : names) {
            if (name.equals(value)) {
                return;
            }
        }
        errors.add(key + "=" + environment.getProperty(key) + " must be one of " + String.join(", ", names));
    }

    private static @Nullable Integer integer(final Environment environment, final String key,
                                             final List<String> errors) {
        String raw = environment.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (final NumberFormatException e) {
            errors.add(key + "=" + raw + " is not an integer");
            return null;
        }
    }

    private static int intOr(final Environment environment, final String key, final int fallback) {
        String raw = environment.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }

    private static @Nullable String upper(final Environment environment, final String key) {
        String raw = environment.getProperty(key);
        return raw == null || raw.isBlank() ? null : raw.trim().toUpperCase(Locale.ROOT);
    }
}
