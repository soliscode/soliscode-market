package com.soliscode.market.admin.instrument;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
        Integer id = body.hasNonNull("id") ? body.get("id").asInt() : null;
        String symbol = body.hasNonNull("symbol") ? body.get("symbol").asString() : null;
        if (id == null || symbol == null) {
            return badRequest("MISSING_FIELD", "id and symbol are required");
        }
        String retired = retiredPriceField(body);
        if (retired != null) {
            return badRequest("INVALID", retired);
        }
        Long tickSize;
        long minPrice;
        long maxPrice;
        try {
            tickSize = optPrice(body, "tick");
            Long lowest = optPrice(body, "lowestPrice");
            Long highest = optPrice(body, "highestPrice");
            minPrice = lowest != null ? lowest : 0L;
            maxPrice = highest != null ? highest : 0L;
        } catch (final IllegalArgumentException ex) {
            return badRequest("INVALID", ex.getMessage() != null ? ex.getMessage() : "invalid price");
        }
        Long lotSize  = optLong(body, "lotSize");
        if (tickSize == null || lotSize == null) {
            return badRequest("MISSING_FIELD", "tick and lotSize are required");
        }
        String tradingModeStr = optString(body, "tradingMode");
        if (tradingModeStr == null) {
            return badRequest("MISSING_FIELD", "tradingMode is required");
        }
        TradingMode tradingMode;
        try {
            tradingMode = TradingMode.valueOf(tradingModeStr);
        } catch (final IllegalArgumentException ex) {
            return badRequest("INVALID", "unknown tradingMode: " + tradingModeStr);
        }
        long maxOrderSize    = readLong(body, "maxOrderSize");
        long minQty          = readLong(body, "minQty");
        long maxQty          = readLong(body, "maxQty");
        boolean priceBandEnabled = body.hasNonNull("priceBandEnabled")
                && body.get("priceBandEnabled").asBoolean();
        String priceBandReference = optString(body, "priceBandReference");
        int priceBandWidthBps = body.hasNonNull("priceBandWidthBps")
                ? body.get("priceBandWidthBps").asInt() : 0;
        long minDisplayQty   = readLong(body, "minDisplayQty");
        String groupId       = optString(body, "groupId");
        // T-0313: the RFQ disclosure model, absent or null for the group's.
        RfqDisclosure disclosure = null;
        String disclosureStr = optString(body, "rfqAnonymizationStrategy");
        if (disclosureStr != null) {
            try {
                disclosure = RfqDisclosure.valueOf(disclosureStr);
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", unknownDisclosure(disclosureStr));
            }
        }
        // T-0314: the RFQ dealer-feedback level, absent or null for the group's.
        RfqDealerFeedback feedback = null;
        String feedbackStr = optString(body, "rfqDealerFeedback");
        if (feedbackStr != null) {
            try {
                feedback = RfqDealerFeedback.valueOf(feedbackStr);
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", unknownFeedback(feedbackStr));
            }
        }
        // T-0312: whether the RFQ invitations carry the size, absent or null for the group's.
        Boolean showSize = null;
        if (body.hasNonNull("rfqShowSizeToDealers")) {
            if (!body.get("rfqShowSizeToDealers").isBoolean()) {
                return badRequest("INVALID", NOT_A_BOOLEAN_SHOW_SIZE);
            }
            showSize = body.get("rfqShowSizeToDealers").asBoolean();
        }
        // T-0358: the minimum quote size, absent or null for the group's.
        Long minQuoteSize = null;
        if (body.hasNonNull("rfqMinQuoteSize")) {
            minQuoteSize = minQuoteSize(body.get("rfqMinQuoteSize"));
            if (minQuoteSize == null) {
                return badRequest("INVALID", NOT_A_MIN_QUOTE_SIZE);
            }
        }
        // T-0361: the RFQ quote life, absent or null for the group's.
        RfqQuoteLife quoteLife = null;
        if (body.hasNonNull("rfqQuoteLife")) {
            quoteLife = quoteLife(body.get("rfqQuoteLife"));
            if (quoteLife == null) {
                return badRequest("INVALID", unknownQuoteLife(body.get("rfqQuoteLife")));
            }
        }
        NewInstrumentRequest req;
        try {
            // Feature 041: optional reference data.
            InstrumentReference reference = body.hasNonNull("reference")
                    ? InstrumentJson.parseReference(body.get("reference")) : null;
            // T-0311: the RFQ dealers-per-request bounds, absent or null for the group's.
            Integer perRequestMin = body.hasNonNull("rfqDealersPerRequestMin")
                    ? body.get("rfqDealersPerRequestMin").asInt() : null;
            Integer perRequestMax = body.hasNonNull("rfqDealersPerRequestMax")
                    ? body.get("rfqDealersPerRequestMax").asInt() : null;
            // T-0313: the RFQ anonymous minimum, absent or null for the group's.
            Integer anonymousMin = body.hasNonNull("rfqAnonymizationMinDealers")
                    ? body.get("rfqAnonymizationMinDealers").asInt() : null;
            InstrumentConfigOverrides overrides = perRequestMin != null || perRequestMax != null
                    || disclosure != null || anonymousMin != null || feedback != null || showSize != null
                    || minQuoteSize != null || quoteLife != null
                    ? new InstrumentConfigOverrides(null, null, null, null, null, null, null, null, null, null, null,
                            perRequestMin, perRequestMax, disclosure, anonymousMin, feedback, showSize, minQuoteSize,
                            quoteLife)
                    : null;
            req = new NewInstrumentRequest(id, symbol, tickSize, minPrice, maxPrice, lotSize,
                    maxOrderSize, tradingMode, minQty, maxQty,
                    priceBandEnabled, priceBandReference, priceBandWidthBps, minDisplayQty,
                    groupId, reference, overrides);
        } catch (final IllegalArgumentException e) {
            return badRequest("INVALID", e.getMessage() != null ? e.getMessage() : "invalid request");
        }
        CompletableFuture<Instrument> future =
                instrumentService.createInstrument(req, principal, reason);
        return awaitEntity(future, "instrument " + id);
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
        String retired = retiredPriceField(body);
        if (retired != null) {
            return badRequest("INVALID", retired);
        }
        Long tickSize;
        Long minPrice;
        Long maxPrice;
        try {
            tickSize = optPrice(body, "tick");
            minPrice = optPrice(body, "lowestPrice");
            maxPrice = optPrice(body, "highestPrice");
        } catch (final IllegalArgumentException ex) {
            return badRequest("INVALID", ex.getMessage() != null ? ex.getMessage() : "invalid price");
        }
        Long lotSize         = optLong(body, "lotSize");
        Long maxOrderSize    = optLong(body, "maxOrderSize");
        Long minQty          = optLong(body, "minQty");
        Long maxQty          = optLong(body, "maxQty");
        Long minDisplayQty   = optLong(body, "minDisplayQty");
        Boolean priceBandEnabled = (body != null && body.hasNonNull("priceBandEnabled"))
                ? body.get("priceBandEnabled").asBoolean() : null;
        String priceBandReference = optString(body, "priceBandReference");
        Integer priceBandWidthBps = body != null && body.hasNonNull("priceBandWidthBps")
                ? body.get("priceBandWidthBps").asInt() : null;
        TradingMode tradingMode = null;
        String tradingModeStr = optString(body, "tradingMode");
        if (tradingModeStr != null) {
            try {
                tradingMode = TradingMode.valueOf(tradingModeStr);
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", "unknown tradingMode: " + tradingModeStr);
            }
        }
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
        FieldOverride<PriceBasis> priceBasis;
        if (body == null || !body.has("priceBasis")) {
            priceBasis = FieldOverride.keep();
        } else if (body.get("priceBasis").isNull()) {
            priceBasis = FieldOverride.clear();
        } else {
            String pb = body.get("priceBasis").asString();
            try {
                priceBasis = FieldOverride.set(PriceBasis.valueOf(pb));
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", "unknown priceBasis: " + pb + " (PER_UNIT or PERCENT_OF_PAR)");
            }
        }

        FieldOverride<RfqWindowType> rfqQuoteWindowType;
        if (body == null || !body.has("rfqQuoteWindowType")) {
            rfqQuoteWindowType = FieldOverride.keep();
        } else if (body.get("rfqQuoteWindowType").isNull()) {
            rfqQuoteWindowType = FieldOverride.clear();
        } else {
            String wt = body.get("rfqQuoteWindowType").asString();
            try {
                rfqQuoteWindowType = FieldOverride.set(RfqWindowType.valueOf(wt));
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", "unknown rfqQuoteWindowType: " + wt);
            }
        }

        // T-0303: when the instrument's RFQ requesters are shown the quotes.
        FieldOverride<QuotePresentation> rfqQuotePresentation;
        if (body == null || !body.has("rfqQuotePresentation")) {
            rfqQuotePresentation = FieldOverride.keep();
        } else if (body.get("rfqQuotePresentation").isNull()) {
            rfqQuotePresentation = FieldOverride.clear();
        } else {
            String qp = body.get("rfqQuotePresentation").asString();
            try {
                rfqQuotePresentation = FieldOverride.set(QuotePresentation.valueOf(qp));
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", "unknown rfqQuotePresentation: " + qp + " (LIVE or SEALED)");
            }
        }

        // T-0313: the instrument's RFQ disclosure model.
        FieldOverride<RfqDisclosure> rfqAnonymizationStrategy;
        if (body == null || !body.has("rfqAnonymizationStrategy")) {
            rfqAnonymizationStrategy = FieldOverride.keep();
        } else if (body.get("rfqAnonymizationStrategy").isNull()) {
            rfqAnonymizationStrategy = FieldOverride.clear();
        } else {
            String model = body.get("rfqAnonymizationStrategy").asString();
            try {
                rfqAnonymizationStrategy = FieldOverride.set(RfqDisclosure.valueOf(model));
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", unknownDisclosure(model));
            }
        }

        // T-0314: what the instrument's RFQs' losing dealers learn.
        FieldOverride<RfqDealerFeedback> rfqDealerFeedback;
        if (body == null || !body.has("rfqDealerFeedback")) {
            rfqDealerFeedback = FieldOverride.keep();
        } else if (body.get("rfqDealerFeedback").isNull()) {
            rfqDealerFeedback = FieldOverride.clear();
        } else {
            String level = body.get("rfqDealerFeedback").asString();
            try {
                rfqDealerFeedback = FieldOverride.set(RfqDealerFeedback.valueOf(level));
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", unknownFeedback(level));
            }
        }

        // T-0312: whether the instrument's RFQ invitations carry the size.
        FieldOverride<Boolean> rfqShowSizeToDealers;
        if (body == null || !body.has("rfqShowSizeToDealers")) {
            rfqShowSizeToDealers = FieldOverride.keep();
        } else if (body.get("rfqShowSizeToDealers").isNull()) {
            rfqShowSizeToDealers = FieldOverride.clear();
        } else if (body.get("rfqShowSizeToDealers").isBoolean()) {
            rfqShowSizeToDealers = FieldOverride.set(body.get("rfqShowSizeToDealers").asBoolean());
        } else {
            return badRequest("INVALID", NOT_A_BOOLEAN_SHOW_SIZE);
        }

        // T-0358: the smallest size a quote on the instrument may state and an acceptance take.
        FieldOverride<Long> rfqMinQuoteSize;
        if (body == null || !body.has("rfqMinQuoteSize")) {
            rfqMinQuoteSize = FieldOverride.keep();
        } else if (body.get("rfqMinQuoteSize").isNull()) {
            rfqMinQuoteSize = FieldOverride.clear();
        } else {
            Long minimum = minQuoteSize(body.get("rfqMinQuoteSize"));
            if (minimum == null) {
                return badRequest("INVALID", NOT_A_MIN_QUOTE_SIZE);
            }
            rfqMinQuoteSize = FieldOverride.set(minimum);
        }

        // T-0361: whether a quote on the instrument may stay good after quoting closes.
        FieldOverride<RfqQuoteLife> rfqQuoteLife;
        if (body == null || !body.has("rfqQuoteLife")) {
            rfqQuoteLife = FieldOverride.keep();
        } else if (body.get("rfqQuoteLife").isNull()) {
            rfqQuoteLife = FieldOverride.clear();
        } else {
            RfqQuoteLife life = quoteLife(body.get("rfqQuoteLife"));
            if (life == null) {
                return badRequest("INVALID", unknownQuoteLife(body.get("rfqQuoteLife")));
            }
            rfqQuoteLife = FieldOverride.set(life);
        }

        FieldOverride<Set<TradingMode>> sessionTypeEligibility;
        if (body == null || !body.has("sessionTypeEligibility")) {
            sessionTypeEligibility = FieldOverride.keep();
        } else if (body.get("sessionTypeEligibility").isNull()) {
            sessionTypeEligibility = FieldOverride.clear();
        } else {
            Set<TradingMode> modes = new LinkedHashSet<>();
            for (final JsonNode e : body.get("sessionTypeEligibility")) {
                if (e == null || e.isNull()) {
                    continue;
                }
                try {
                    modes.add(TradingMode.valueOf(e.asString()));
                } catch (final IllegalArgumentException ex) {
                    return badRequest("INVALID", "unknown sessionType: " + e.asString());
                }
            }
            sessionTypeEligibility = FieldOverride.set(Set.copyOf(modes));
        }

        FieldOverride<RiskLimitsConfig> riskLimits;
        if (body == null || !body.has("riskLimits")) {
            riskLimits = FieldOverride.keep();
        } else if (body.get("riskLimits").isNull()) {
            riskLimits = FieldOverride.clear();
        } else {
            JsonNode r = body.get("riskLimits");
            Long maxOrderNotional = r.hasNonNull("maxOrderNotional") ? r.get("maxOrderNotional").asLong() : null;
            Long maxDailyNotional = r.hasNonNull("maxDailyNotional") ? r.get("maxDailyNotional").asLong() : null;
            Integer maxOrderRate = r.hasNonNull("maxOrderRate") ? r.get("maxOrderRate").asInt() : null;
            riskLimits = FieldOverride.set(new RiskLimitsConfig(maxOrderNotional, maxDailyNotional, maxOrderRate));
        }

        // Feature 041: `reference` absent keeps it, null clears it, an object replaces it.
        FieldOverride<InstrumentReference> reference;
        if (body == null || !body.has("reference")) {
            reference = FieldOverride.keep();
        } else if (body.get("reference").isNull()) {
            reference = FieldOverride.set(InstrumentReference.NONE);
        } else {
            try {
                reference = FieldOverride.set(InstrumentJson.parseReference(body.get("reference")));
            } catch (final IllegalArgumentException ex) {
                return badRequest("INVALID", ex.getMessage() != null ? ex.getMessage() : "invalid reference");
            }
        }

        InstrumentUpdate update = new InstrumentUpdate(
                tickSize, minPrice, maxPrice, lotSize, maxOrderSize, tradingMode,
                minQty, maxQty, priceBandEnabled, priceBandReference, priceBandWidthBps,
                minDisplayQty, groupId,
                tradingScheduleJson, rfqQuoteWindow, rfqDealers, priceBandJson,
                riskLimits, sessionTypeEligibility, rfqQuoteWindowType, rfqMinDealers,
                priceBasis, contractMultiplier, reference, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqAnonymizationStrategy,
                rfqAnonymizationMinDealers, rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize,
                rfqQuoteLife);
        if (update.isEmpty()) {
            return badRequest("EMPTY_UPDATE",
                    "update body must include at least one field to change");
        }
        CompletableFuture<Instrument> future =
                instrumentService.updateInstrument(id, update, principal, reason);
        return awaitEntity(future, "instrument " + id);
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

    /// T-0290: a price field as a decimal string (ADR 046), or `null` when absent.
    private static @Nullable Long optPrice(final @Nullable JsonNode body, final String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        JsonNode n = body.get(field);
        if (!n.isString()) {
            throw new IllegalArgumentException(field + " must be a decimal string, e.g. \"0.01\"");
        }
        try {
            return PriceScale.parse(n.asString());
        } catch (final IllegalArgumentException ex) {
            throw new IllegalArgumentException(field + " " + ex.getMessage(), ex);
        }
    }

    /// T-0290: the refusal of a retired raw-unit price field, or `null` when none is given.
    private static @Nullable String retiredPriceField(final @Nullable JsonNode body) {
        if (body == null) {
            return null;
        }
        String[][] renamed = {{"tickSize", "tick"}, {"minPrice", "lowestPrice"}, {"maxPrice", "highestPrice"}};
        for (final String[] r : renamed) {
            if (body.has(r[0])) {
                return r[0] + " was retired by T-0290 (ADR 046): give " + r[1]
                        + " as a decimal string instead, e.g. \"" + r[1] + "\": \"0.01\"";
            }
        }
        return null;
    }

    private static @Nullable String optString(final @Nullable JsonNode body, final String field) {
        return body != null && body.hasNonNull(field) ? body.get(field).asString() : null;
    }

    private static @Nullable Long optLong(final @Nullable JsonNode body, final String field) {
        return body != null && body.hasNonNull(field) ? body.get(field).asLong() : null;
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
