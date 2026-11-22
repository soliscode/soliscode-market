/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;

import jakarta.servlet.http.HttpServletRequest;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;

import tools.jackson.databind.JsonNode;

/// REST endpoints for `InstrumentService` instrument CRUD. Feature 031 Phase 5.
///
/// Endpoints:
/// - `POST   /admin/instruments`              — create instrument
/// - `PATCH  /admin/instruments/{id}`         — partial update
/// - `POST   /admin/instruments/{id}/halt`    — halt instrument
/// - `POST   /admin/instruments/{id}/resume`  — resume halted instrument
/// - `POST   /admin/instruments/{id}/suspend` — suspend instrument
/// - `POST   /admin/instruments/{id}/unsuspend` — unsuspend instrument
///
/// Response codes:
/// - 200 OK — applied
/// - 400 BAD_REQUEST — malformed body, missing required field, validation failure
/// - 403 FORBIDDEN — principal lacks the required role
/// - 404 NOT_FOUND — unknown instrument id
/// - 409 CONFLICT — duplicate id / symbol collision
/// - 504 GATEWAY_TIMEOUT — broadcast publish did not complete
@RestController
@RequestMapping("/admin")
public class AdminInstrumentRestController {

    private static final Logger LOG = LoggerFactory.getLogger(
            AdminInstrumentRestController.class);

    private static final long DEFAULT_TIMEOUT_MS = 5_000L;
    /// T-0312: the refusal of an `rfqShowSizeToDealers` that is not a JSON boolean.
    private static final String NOT_A_BOOLEAN_SHOW_SIZE = "rfqShowSizeToDealers must be true, false or null";
    /// T-0358: the refusal of an `rfqMinQuoteSize` that is not a whole number, 0 or more.
    private static final String NOT_A_MIN_QUOTE_SIZE = "rfqMinQuoteSize must be a whole number, 0 or more, or null";

    private final InstrumentService instrumentService;
    private final long timeoutMs;

    /// Creates the controller with default timeout.
    ///
    /// @param instrumentServiceArg the instrument entity service
    public AdminInstrumentRestController(final InstrumentService instrumentServiceArg) {
        this(instrumentServiceArg, DEFAULT_TIMEOUT_MS);
    }

    /// Creates the controller with an overridden timeout (tests).
    ///
    /// @param instrumentServiceArg the service
    /// @param timeoutMsArg         completion timeout for each mutation
    public AdminInstrumentRestController(final InstrumentService instrumentServiceArg, final long timeoutMsArg) {
        this.instrumentService = instrumentServiceArg;
        this.timeoutMs = timeoutMsArg;
    }

    // ------------------------------------------------------------------
    // Instrument GET endpoints
    // ------------------------------------------------------------------

    /// Returns all instruments.
    ///
    /// @return 200 with `{"instruments": [...]}`
    @GetMapping(value = "/instruments", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listInstruments() {
        return ResponseEntity.ok(Map.of("instruments",
                instrumentService.allInstruments().stream().map(InstrumentJson::of).toList()));
    }

    /// Returns a single instrument by id.
    ///
    /// @param id instrument id
    /// @return 200 with the instrument, or 404 if unknown
    @GetMapping(value = "/instruments/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getInstrument(final @PathVariable("id") int id) {
        return instrumentService.findInstrument(id)
                .<ResponseEntity<?>>map(instr -> ResponseEntity.ok(Map.of("instrument", InstrumentJson.of(instr))))
                .orElseGet(() -> ResponseEntity.status(404).body(
                        Map.of("code", "NOT_FOUND", "reason", "unknown instrument " + id)));
    }

    // ------------------------------------------------------------------
    // Instrument mutation endpoints
    // ------------------------------------------------------------------

    /// Create an instrument. Required body fields: `id`, `symbol`, `tickSize`, `lotSize`,
    /// `tradingMode`. Optional fields default to 0 / false / null. `rfqDealersPerRequestMin` and
    /// `rfqDealersPerRequestMax` (T-0311) set the instrument's RFQ bounds; left out, the group's apply.
    /// `rfqAnonymizationStrategy` (`FULL_DISCLOSURE`, `ANONYMOUS` or `POST_TRADE`) and
    /// `rfqAnonymizationMinDealers` (T-0313) set its RFQ disclosure model and anonymous minimum; left
    /// out, the group's apply. `rfqDealerFeedback` (`NONE`, `TRADED_AWAY`, `COVER` or `BEST`, T-0314)
    /// sets what its RFQs' losing dealers learn; left out, the group's applies. `rfqShowSizeToDealers`
    /// (`true` or `false`, T-0312) sets whether its RFQ invitations carry the size; left out, the group's
    /// applies. `rfqMinQuoteSize` (a whole number, 0 or more, T-0358) sets the smallest size a quote on it
    /// may state and an acceptance take; left out, the group's applies. `rfqQuoteLife` (`PAST_CLOSE` or
    /// `END_AT_CLOSE`, T-0361) sets whether a quote on it may stay good after quoting closes; left out, the
    /// group's applies.
    ///
    /// @param body    JSON body
    /// @param request HTTP request (for principal)
    /// @return structured response
    @PostMapping(value = "/instruments", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createInstrument(final @RequestBody JsonNode body,
                                              final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        if (body == null) {
            return badRequest("MISSING_BODY", "request body is required");
        }
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON", "reason is mandatory for instrument mutations");
        }
        NewInstrumentRequest req;
        try {
            req = newInstrumentRequest(body);
        } catch (final Refusal refusal) {
            return refusal.response();
        }
        CompletableFuture<Instrument> future =
                instrumentService.createInstrument(req, principal, reason);
        return awaitEntity(future, "instrument " + req.id());
    }

    /// Reads a create body into a request, refusing the first field that is missing or invalid.
    private static NewInstrumentRequest newInstrumentRequest(final JsonNode body) {
        Integer id = optInt(body, "id");
        String symbol = optString(body, "symbol");
        if (id == null || symbol == null) {
            throw new Refusal("MISSING_FIELD", "id and symbol are required");
        }
        refuseRetiredPriceField(body);
        Long tickSize = optPrice(body, "tick");
        long minPrice = orZero(optPrice(body, "lowestPrice"));
        long maxPrice = orZero(optPrice(body, "highestPrice"));
        Long lotSize = optLong(body, "lotSize");
        if (tickSize == null || lotSize == null) {
            throw new Refusal("MISSING_FIELD", "tick and lotSize are required");
        }
        String tradingModeStr = optString(body, "tradingMode");
        if (tradingModeStr == null) {
            throw new Refusal("MISSING_FIELD", "tradingMode is required");
        }
        TradingMode tradingMode = parseEnum(TradingMode.class, tradingModeStr,
                AdminInstrumentRestController::unknownTradingMode);
        long maxOrderSize = readLong(body, "maxOrderSize");
        long minQty = readLong(body, "minQty");
        long maxQty = readLong(body, "maxQty");
        boolean priceBandEnabled = Boolean.TRUE.equals(optBoolean(body, "priceBandEnabled"));
        String priceBandReference = optString(body, "priceBandReference");
        Integer bandWidth = optInt(body, "priceBandWidthBps");
        int priceBandWidthBps = bandWidth != null ? bandWidth : 0;
        long minDisplayQty = readLong(body, "minDisplayQty");
        String groupId = optString(body, "groupId");
        CreateRfqFields rfq = createRfqFields(body);
        try {
            // Feature 041: optional reference data.
            InstrumentReference reference = body.hasNonNull("reference")
                    ? InstrumentJson.parseReference(body.get("reference")) : null;
            return new NewInstrumentRequest(id, symbol, tickSize, minPrice, maxPrice, lotSize,
                    maxOrderSize, tradingMode, minQty, maxQty,
                    priceBandEnabled, priceBandReference, priceBandWidthBps, minDisplayQty,
                    groupId, reference, rfq.overrides(body));
        } catch (final IllegalArgumentException e) {
            throw new Refusal("INVALID", e.getMessage() != null ? e.getMessage() : "invalid request");
        }
    }

    /// Reads a create body's instrument-level RFQ fields, each absent or null for the group's
    /// (T-0312, T-0313, T-0314, T-0358, T-0361), refusing the first that is invalid.
    private static CreateRfqFields createRfqFields(final JsonNode body) {
        RfqDisclosure disclosure = optEnum(body, "rfqAnonymizationStrategy", RfqDisclosure.class,
                AdminInstrumentRestController::unknownDisclosure);
        RfqDealerFeedback feedback = optEnum(body, "rfqDealerFeedback", RfqDealerFeedback.class,
                AdminInstrumentRestController::unknownFeedback);
        Boolean showSize = null;
        if (body.hasNonNull("rfqShowSizeToDealers")) {
            showSize = showSize(body.get("rfqShowSizeToDealers"));
        }
        Long minQuoteSize = null;
        if (body.hasNonNull("rfqMinQuoteSize")) {
            minQuoteSize = requiredMinQuoteSize(body.get("rfqMinQuoteSize"));
        }
        RfqQuoteLife quoteLife = null;
        if (body.hasNonNull("rfqQuoteLife")) {
            quoteLife = requiredQuoteLife(body.get("rfqQuoteLife"));
        }
        return new CreateRfqFields(disclosure, feedback, showSize, minQuoteSize, quoteLife);
    }

    /// The RFQ fields of a create body that are checked before the request is built.
    ///
    /// @param disclosure   the disclosure model, or `null` for the group's
    /// @param feedback     the dealer-feedback level, or `null` for the group's
    /// @param showSize     whether invitations carry the size, or `null` for the group's
    /// @param minQuoteSize the minimum quote size, or `null` for the group's
    /// @param quoteLife    the quote life, or `null` for the group's
    private record CreateRfqFields(@Nullable RfqDisclosure disclosure, @Nullable RfqDealerFeedback feedback,
                                   @Nullable Boolean showSize, @Nullable Long minQuoteSize,
                                   @Nullable RfqQuoteLife quoteLife) {

        /// The instrument's overrides, adding the dealers-per-request bounds (T-0311) and the
        /// anonymous minimum (T-0313) from `body`, or `null` when none is given.
        @Nullable InstrumentConfigOverrides overrides(final JsonNode body) {
            Integer perRequestMin = optInt(body, "rfqDealersPerRequestMin");
            Integer perRequestMax = optInt(body, "rfqDealersPerRequestMax");
            Integer anonymousMin = optInt(body, "rfqAnonymizationMinDealers");
            if (perRequestMin == null && perRequestMax == null && anonymousMin == null && isEmpty()) {
                return null;
            }
            return new InstrumentConfigOverrides(null, null, null, null, null, null, null, null, null, null, null,
                    perRequestMin, perRequestMax, disclosure, anonymousMin, feedback, showSize, minQuoteSize,
                    quoteLife);
        }

        private boolean isEmpty() {
            return disclosure == null && feedback == null && showSize == null && minQuoteSize == null
                    && quoteLife == null;
        }
    }

    /// Partial-update an instrument. All fields optional except `reason`.
    ///
    /// @param id      instrument id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PatchMapping(value = "/instruments/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateInstrument(final @PathVariable("id") int id,
                                              final @RequestBody JsonNode body,
                                              final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON", "reason is mandatory for instrument mutations");
        }
        InstrumentUpdate update;
        try {
            update = instrumentUpdate(body);
        } catch (final Refusal refusal) {
            return refusal.response();
        }
        if (update.isEmpty()) {
            return badRequest("EMPTY_UPDATE",
                    "update body must include at least one field to change");
        }
        CompletableFuture<Instrument> future =
                instrumentService.updateInstrument(id, update, principal, reason);
        return awaitEntity(future, "instrument " + id);
    }

    /// Reads a partial-update body, refusing the first field that is invalid. The fields are read
    /// in the order they have always been checked, so a body with several bad fields is refused
    /// for the same one.
    private static InstrumentUpdate instrumentUpdate(final @Nullable JsonNode body) {
        refuseRetiredPriceField(body);
        Long tickSize = optPrice(body, "tick");
        Long minPrice = optPrice(body, "lowestPrice");
        Long maxPrice = optPrice(body, "highestPrice");
        Long lotSize         = optLong(body, "lotSize");
        Long maxOrderSize    = optLong(body, "maxOrderSize");
        Long minQty          = optLong(body, "minQty");
        Long maxQty          = optLong(body, "maxQty");
        Long minDisplayQty   = optLong(body, "minDisplayQty");
        Boolean priceBandEnabled = optBoolean(body, "priceBandEnabled");
        String priceBandReference = optString(body, "priceBandReference");
        Integer priceBandWidthBps = optInt(body, "priceBandWidthBps");
        TradingMode tradingMode = optEnum(body, "tradingMode", TradingMode.class,
                AdminInstrumentRestController::unknownTradingMode);
        String groupId = optString(body, "groupId");

        // Per-instrument (Tier 1) effective-config overrides (Feature 033 /
        // T-0162). Three-state JSON contract: field absent → keep; field
        // present and JSON null → clear (fall through to group → venue); field
        // present and non-null → set the instrument-level override.
        FieldOverride<String> tradingScheduleJson = stringOverride(body, "tradingScheduleJson");
        FieldOverride<Duration> rfqQuoteWindow = durationSecondsOverride(body, "rfqQuoteWindowSeconds");
        FieldOverride<Set<String>> rfqDealers = stringSetOverride(body, "rfqDealers");
        FieldOverride<String> priceBandJson = stringOverride(body, "priceBandJson");
        FieldOverride<Integer> rfqMinDealers = intOverride(body, "rfqMinDealers");
        // T-0311: the RFQ dealers-per-request bounds; the service checks them.
        FieldOverride<Integer> rfqDealersPerRequestMin = intOverride(body, "rfqDealersPerRequestMin");
        FieldOverride<Integer> rfqDealersPerRequestMax = intOverride(body, "rfqDealersPerRequestMax");
        // T-0313: the RFQ anonymous minimum; the service checks it.
        FieldOverride<Integer> rfqAnonymizationMinDealers = intOverride(body, "rfqAnonymizationMinDealers");
        // T-0289: the notional basis. contractMultiplier is 1 or more (checked by the service).
        FieldOverride<Long> contractMultiplier = longOverride(body, "contractMultiplier");
        FieldOverride<PriceBasis> priceBasis = enumOverride(body, "priceBasis", PriceBasis.class,
                AdminInstrumentRestController::unknownPriceBasis);
        FieldOverride<RfqWindowType> rfqQuoteWindowType = enumOverride(body, "rfqQuoteWindowType",
                RfqWindowType.class, AdminInstrumentRestController::unknownWindowType);
        // T-0303: when the instrument's RFQ requesters are shown the quotes.
        FieldOverride<QuotePresentation> rfqQuotePresentation = enumOverride(body, "rfqQuotePresentation",
                QuotePresentation.class, AdminInstrumentRestController::unknownQuotePresentation);
        // T-0313: the instrument's RFQ disclosure model.
        FieldOverride<RfqDisclosure> rfqAnonymizationStrategy = enumOverride(body, "rfqAnonymizationStrategy",
                RfqDisclosure.class, AdminInstrumentRestController::unknownDisclosure);
        // T-0314: what the instrument's RFQs' losing dealers learn.
        FieldOverride<RfqDealerFeedback> rfqDealerFeedback = enumOverride(body, "rfqDealerFeedback",
                RfqDealerFeedback.class, AdminInstrumentRestController::unknownFeedback);
        // T-0312: whether the instrument's RFQ invitations carry the size.
        FieldOverride<Boolean> rfqShowSizeToDealers = showSizeOverride(body);
        // T-0358: the smallest size a quote on the instrument may state and an acceptance take.
        FieldOverride<Long> rfqMinQuoteSize = minQuoteSizeOverride(body);
        // T-0361: whether a quote on the instrument may stay good after quoting closes.
        FieldOverride<RfqQuoteLife> rfqQuoteLife = quoteLifeOverride(body);
        FieldOverride<Set<TradingMode>> sessionTypeEligibility = sessionTypeOverride(body);
        FieldOverride<RiskLimitsConfig> riskLimits = riskLimitsOverride(body);
        FieldOverride<InstrumentReference> reference = referenceOverride(body);

        return new InstrumentUpdate(
                tickSize, minPrice, maxPrice, lotSize, maxOrderSize, tradingMode,
                minQty, maxQty, priceBandEnabled, priceBandReference, priceBandWidthBps,
                minDisplayQty, groupId,
                tradingScheduleJson, rfqQuoteWindow, rfqDealers, priceBandJson,
                riskLimits, sessionTypeEligibility, rfqQuoteWindowType, rfqMinDealers,
                priceBasis, contractMultiplier, reference, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqAnonymizationStrategy,
                rfqAnonymizationMinDealers, rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize,
                rfqQuoteLife);
    }

    /// A request refused with a 400: its code and reason. The body readers throw it at the first
    /// field they refuse, and the endpoint answers with [#response()].
    private static final class Refusal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String code;
        private final String reason;

        Refusal(final String codeArg, final String reasonArg) {
            super(reasonArg, null, false, false);
            this.code = codeArg;
            this.reason = reasonArg;
        }

        ResponseEntity<?> response() {
            return badRequest(code, reason);
        }
    }

    /// Parses `value` as a constant of `type`, refusing it with `unknown`'s reason when it names none.
    private static <E extends Enum<E>> E parseEnum(final Class<E> type, final String value,
                                                   final UnaryOperator<String> unknown) {
        try {
            return Enum.valueOf(type, value);
        } catch (final IllegalArgumentException ex) {
            throw new Refusal("INVALID", unknown.apply(value));
        }
    }

    /// An optional enum field: `null` when absent or JSON null, else the constant it names.
    private static <E extends Enum<E>> @Nullable E optEnum(final @Nullable JsonNode body, final String field,
                                                           final Class<E> type,
                                                           final UnaryOperator<String> unknown) {
        String value = optString(body, field);
        return value == null ? null : parseEnum(type, value, unknown);
    }

    /// A three-state enum override: absent keeps, JSON null clears, a name sets the constant.
    private static <E extends Enum<E>> FieldOverride<E> enumOverride(final @Nullable JsonNode body,
                                                                     final String field, final Class<E> type,
                                                                     final UnaryOperator<String> unknown) {
        if (body == null || !body.has(field)) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get(field);
        return n.isNull() ? FieldOverride.clear() : FieldOverride.set(parseEnum(type, n.asString(), unknown));
    }

    /// T-0312: an `rfqShowSizeToDealers`, which must be a JSON boolean.
    private static boolean showSize(final JsonNode node) {
        if (!node.isBoolean()) {
            throw new Refusal("INVALID", NOT_A_BOOLEAN_SHOW_SIZE);
        }
        return node.asBoolean();
    }

    private static FieldOverride<Boolean> showSizeOverride(final @Nullable JsonNode body) {
        if (body == null || !body.has("rfqShowSizeToDealers")) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get("rfqShowSizeToDealers");
        return n.isNull() ? FieldOverride.clear() : FieldOverride.set(showSize(n));
    }

    /// T-0358: an `rfqMinQuoteSize`, which must be a whole number, 0 or more.
    private static long requiredMinQuoteSize(final JsonNode node) {
        Long minimum = minQuoteSize(node);
        if (minimum == null) {
            throw new Refusal("INVALID", NOT_A_MIN_QUOTE_SIZE);
        }
        return minimum;
    }

    private static FieldOverride<Long> minQuoteSizeOverride(final @Nullable JsonNode body) {
        if (body == null || !body.has("rfqMinQuoteSize")) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get("rfqMinQuoteSize");
        return n.isNull() ? FieldOverride.clear() : FieldOverride.set(requiredMinQuoteSize(n));
    }

    /// T-0361: an `rfqQuoteLife`, which must name a quote life.
    private static RfqQuoteLife requiredQuoteLife(final JsonNode node) {
        RfqQuoteLife life = quoteLife(node);
        if (life == null) {
            throw new Refusal("INVALID", unknownQuoteLife(node));
        }
        return life;
    }

    private static FieldOverride<RfqQuoteLife> quoteLifeOverride(final @Nullable JsonNode body) {
        if (body == null || !body.has("rfqQuoteLife")) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get("rfqQuoteLife");
        return n.isNull() ? FieldOverride.clear() : FieldOverride.set(requiredQuoteLife(n));
    }

    private static FieldOverride<Set<TradingMode>> sessionTypeOverride(final @Nullable JsonNode body) {
        if (body == null || !body.has("sessionTypeEligibility")) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get("sessionTypeEligibility");
        if (n.isNull()) {
            return FieldOverride.clear();
        }
        Set<TradingMode> modes = new LinkedHashSet<>();
        for (final JsonNode e : n) {
            if (e != null && !e.isNull()) {
                modes.add(parseEnum(TradingMode.class, e.asString(),
                        AdminInstrumentRestController::unknownSessionType));
            }
        }
        return FieldOverride.set(Set.copyOf(modes));
    }

    private static FieldOverride<RiskLimitsConfig> riskLimitsOverride(final @Nullable JsonNode body) {
        if (body == null || !body.has("riskLimits")) {
            return FieldOverride.keep();
        }
        JsonNode r = body.get("riskLimits");
        if (r.isNull()) {
            return FieldOverride.clear();
        }
        return FieldOverride.set(new RiskLimitsConfig(optLong(r, "maxOrderNotional"),
                optLong(r, "maxDailyNotional"), optInt(r, "maxOrderRate")));
    }

    /// Feature 041: `reference` absent keeps it, null clears it, an object replaces it.
    private static FieldOverride<InstrumentReference> referenceOverride(final @Nullable JsonNode body) {
        if (body == null || !body.has("reference")) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get("reference");
        if (n.isNull()) {
            return FieldOverride.set(InstrumentReference.NONE);
        }
        try {
            return FieldOverride.set(InstrumentJson.parseReference(n));
        } catch (final IllegalArgumentException ex) {
            throw new Refusal("INVALID", ex.getMessage() != null ? ex.getMessage() : "invalid reference");
        }
    }

    private static String unknownTradingMode(final String value) {
        return "unknown tradingMode: " + value;
    }

    private static String unknownSessionType(final String value) {
        return "unknown sessionType: " + value;
    }

    private static String unknownPriceBasis(final String value) {
        return "unknown priceBasis: " + value + " (PER_UNIT or PERCENT_OF_PAR)";
    }

    private static String unknownWindowType(final String value) {
        return "unknown rfqQuoteWindowType: " + value;
    }

    private static String unknownQuotePresentation(final String value) {
        return "unknown rfqQuotePresentation: " + value + " (LIVE or SEALED)";
    }

    private static String unknownFeedback(final String value) {
        return "unknown rfqDealerFeedback: " + value + " (NONE, TRADED_AWAY, COVER or BEST)";
    }

    /// T-0361: an `rfqQuoteLife` as a quote life, or `null` when it is not a string naming one.
    private static @Nullable RfqQuoteLife quoteLife(final JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        try {
            return RfqQuoteLife.valueOf(node.asString());
        } catch (final IllegalArgumentException ex) {
            return null;
        }
    }

    private static String unknownQuoteLife(final JsonNode value) {
        return "unknown rfqQuoteLife: " + (value.isString() ? value.asString() : value.toString())
                + " (PAST_CLOSE or END_AT_CLOSE)";
    }

    private static String unknownDisclosure(final String value) {
        return "unknown rfqAnonymizationStrategy: " + value + " (FULL_DISCLOSURE, ANONYMOUS or POST_TRADE)";
    }

    /// T-0358: an `rfqMinQuoteSize` as a whole number, 0 or more, or `null` when it is anything else
    /// (negative, fractional, too large for a long, or not a number).
    private static @Nullable Long minQuoteSize(final JsonNode node) {
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            return null;
        }
        long value = node.asLong();
        return value >= 0 ? value : null;
    }

    /// Halt an instrument. Body: `{"reason": string}`.
    ///
    /// @param id      instrument id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PostMapping(value = "/instruments/{id}/halt", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> haltInstrument(final @PathVariable("id") int id,
                                            final @RequestBody JsonNode body,
                                            final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON", "reason is mandatory for instrument mutations");
        }
        return awaitVoid(instrumentService.haltInstrument(id, principal, reason),
                "instrument " + id + " halted");
    }

    /// Resume a halted instrument. Body: `{"reason": string}`.
    ///
    /// @param id      instrument id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PostMapping(value = "/instruments/{id}/resume", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> resumeInstrument(final @PathVariable("id") int id,
                                              final @RequestBody JsonNode body,
                                              final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON", "reason is mandatory for instrument mutations");
        }
        return awaitVoid(instrumentService.resumeInstrument(id, principal, reason),
                "instrument " + id + " resumed");
    }

    /// Suspend an instrument. Body: `{"reason": string}`.
    ///
    /// @param id      instrument id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PostMapping(value = "/instruments/{id}/suspend", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> suspendInstrument(final @PathVariable("id") int id,
                                               final @RequestBody JsonNode body,
                                               final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON", "reason is mandatory for instrument mutations");
        }
        return awaitVoid(instrumentService.suspendInstrument(id, principal, reason),
                "instrument " + id + " suspended");
    }

    /// Unsuspend an instrument. Body: `{"reason": string}`.
    ///
    /// @param id      instrument id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PostMapping(value = "/instruments/{id}/unsuspend",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> unsuspendInstrument(final @PathVariable("id") int id,
                                                 final @RequestBody JsonNode body,
                                                 final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON", "reason is mandatory for instrument mutations");
        }
        return awaitVoid(instrumentService.unsuspendInstrument(id, principal, reason),
                "instrument " + id + " unsuspended");
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static Principal resolvePrincipal(final HttpServletRequest request) {
        Object attr = request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE);
        if (attr instanceof Principal p) {
            return p;
        }
        return new Principal("anonymous", Set.of(), "rest:unauthenticated");
    }

    private static @Nullable String extractReason(final @Nullable JsonNode body) {
        if (body == null || !body.hasNonNull("reason")) {
            return null;
        }
        String reason = body.get("reason").asString();
        return reason.isBlank() ? null : reason;
    }

    /// T-0290: a price field as a decimal string (ADR 046), or `null` when absent; refused when it
    /// is not a decimal string.
    private static @Nullable Long optPrice(final @Nullable JsonNode body, final String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        JsonNode n = body.get(field);
        if (!n.isString()) {
            throw new Refusal("INVALID", field + " must be a decimal string, e.g. \"0.01\"");
        }
        try {
            return PriceScale.parse(n.asString());
        } catch (final IllegalArgumentException ex) {
            throw new Refusal("INVALID", field + " " + ex.getMessage());
        }
    }

    /// T-0290: refuses a retired raw-unit price field, when one is given.
    private static void refuseRetiredPriceField(final @Nullable JsonNode body) {
        if (body == null) {
            return;
        }
        String[][] renamed = {{"tickSize", "tick"}, {"minPrice", "lowestPrice"}, {"maxPrice", "highestPrice"}};
        for (final String[] r : renamed) {
            if (body.has(r[0])) {
                throw new Refusal("INVALID", r[0] + " was retired by T-0290 (ADR 046): give " + r[1]
                        + " as a decimal string instead, e.g. \"" + r[1] + "\": \"0.01\"");
            }
        }
    }

    private static @Nullable String optString(final @Nullable JsonNode body, final String field) {
        return body != null && body.hasNonNull(field) ? body.get(field).asString() : null;
    }

    private static @Nullable Long optLong(final @Nullable JsonNode body, final String field) {
        return body != null && body.hasNonNull(field) ? body.get(field).asLong() : null;
    }

    private static @Nullable Integer optInt(final @Nullable JsonNode body, final String field) {
        return body != null && body.hasNonNull(field) ? body.get(field).asInt() : null;
    }

    private static @Nullable Boolean optBoolean(final @Nullable JsonNode body, final String field) {
        return (body != null && body.hasNonNull(field)) ? body.get(field).asBoolean() : null;
    }

    private static long orZero(final @Nullable Long value) {
        return value != null ? value : 0L;
    }

    /// Reads a three-state string override (Feature 033 / T-0162): field
    /// absent → keep, JSON null → clear, non-null → set.
    private static FieldOverride<String> stringOverride(final @Nullable JsonNode body, final String field) {
        if (body == null || !body.has(field)) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get(field);
        return n.isNull() ? FieldOverride.clear() : FieldOverride.set(n.asString());
    }

    /// Reads a three-state integer override.
    private static FieldOverride<Integer> intOverride(final @Nullable JsonNode body, final String field) {
        if (body == null || !body.has(field)) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get(field);
        return n.isNull() ? FieldOverride.clear() : FieldOverride.set(n.asInt());
    }

    /// Reads a three-state long override (T-0289).
    private static FieldOverride<Long> longOverride(final @Nullable JsonNode body, final String field) {
        if (body == null || !body.has(field)) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get(field);
        return n.isNull() ? FieldOverride.clear() : FieldOverride.set(n.asLong());
    }

    /// Reads a three-state RFQ quote-window override expressed as whole
    /// seconds (`Duration.ofSeconds`).
    private static FieldOverride<Duration> durationSecondsOverride(final @Nullable JsonNode body,
                                                                   final String field) {
        if (body == null || !body.has(field)) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get(field);
        return n.isNull() ? FieldOverride.clear() : FieldOverride.set(Duration.ofSeconds(n.asLong()));
    }

    /// Reads a three-state string-set override (e.g. the RFQ dealer allow-list).
    private static FieldOverride<Set<String>> stringSetOverride(final @Nullable JsonNode body,
                                                                final String field) {
        if (body == null || !body.has(field)) {
            return FieldOverride.keep();
        }
        JsonNode n = body.get(field);
        if (n.isNull()) {
            return FieldOverride.clear();
        }
        Set<String> values = new LinkedHashSet<>();
        for (final JsonNode e : n) {
            if (e != null && !e.isNull()) {
                values.add(e.asString());
            }
        }
        return FieldOverride.set(Set.copyOf(values));
    }

    private static long readLong(final JsonNode body, final String field) {
        return body.hasNonNull(field) ? body.get(field).asLong() : 0L;
    }

    private static ResponseEntity<?> badRequest(final String code, final String reason) {
        return ResponseEntity.badRequest().body(Map.of("code", code, "reason", reason));
    }

    private <T> ResponseEntity<?> awaitEntity(final CompletableFuture<T> future, final String label) {
        try {
            T entity = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            Object shown = entity instanceof Instrument instrument ? InstrumentJson.of(instrument) : entity;
            return ResponseEntity.ok(Map.of("code", "OK", "entity", shown));
        } catch (final ExecutionException ex) {
            return translateFailure(ex.getCause(), label);
        } catch (final TimeoutException te) {
            LOG.warn("admin.instrument.timeout label={}", label);
            return ResponseEntity.status(504).body(Map.of(
                    "code", "TIMEOUT",
                    "reason", "mutation did not complete within " + timeoutMs + "ms"));
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
            return ResponseEntity.status(503).body(Map.of(
                    "code", "INTERRUPTED",
                    "reason", "request interrupted"));
        }
    }

    private ResponseEntity<?> awaitVoid(final CompletableFuture<Void> future, final String message) {
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return ResponseEntity.ok(Map.of("code", "OK", "message", message));
        } catch (final ExecutionException ex) {
            return translateFailure(ex.getCause(), message);
        } catch (final TimeoutException te) {
            LOG.warn("admin.instrument.timeout message={}", message);
            return ResponseEntity.status(504).body(Map.of(
                    "code", "TIMEOUT",
                    "reason", "mutation did not complete within " + timeoutMs + "ms"));
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
            return ResponseEntity.status(503).body(Map.of(
                    "code", "INTERRUPTED",
                    "reason", "request interrupted"));
        }
    }

    private ResponseEntity<?> translateFailure(final @Nullable Throwable cause, final String label) {
        if (cause instanceof IllegalStateException ise) {
            String message = ise.getMessage() != null ? ise.getMessage() : "forbidden";
            if (message.contains("lacks required role")) {
                return ResponseEntity.status(403).body(
                        Map.of("code", "FORBIDDEN", "reason", message));
            }
            return ResponseEntity.status(409).body(
                    Map.of("code", "CONFLICT", "reason", message));
        }
        if (cause instanceof IllegalArgumentException iae) {
            String message = iae.getMessage() != null ? iae.getMessage() : "invalid request";
            if (message.startsWith("unknown instrument")) {
                return ResponseEntity.status(404).body(
                        Map.of("code", "NOT_FOUND", "reason", message));
            }
            return ResponseEntity.badRequest().body(
                    Map.of("code", "INVALID", "reason", message));
        }
        LOG.error("admin.instrument.mutation-failed label={}", label, cause);
        return ResponseEntity.status(500).body(Map.of(
                "code", "INTERNAL",
                "reason", cause != null ? cause.getMessage() : "unknown error"));
    }
}
