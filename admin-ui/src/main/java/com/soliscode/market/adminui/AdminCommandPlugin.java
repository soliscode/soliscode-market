/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Version;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/// T-0195 (ADR-037 §5): the admin UI's command path. An action plugin (`soliscode.market-admin`)
/// that executes the panels' commands against the venue's **typed admin REST API**, with the
/// `X-Admin-Key` credential and a mandatory reason, and hands the API's structured error code back
/// to the form. (The stock `soliscode.rest` plugin can send neither the key header nor a templated
/// path such as `/admin/instruments/{id}/halt`, and replaces the error code with `HTTP_<status>`.)
///
/// **Commands.** The metadata command id selects a route in [#ROUTES]; `{name}` segments of the path
/// are filled from the command's params (URL-encoded), and the listed body params are sent as a JSON
/// object (every value as a string: the API coerces it to the key's type). The kill-switch and
/// trading-state routes take the reason as a query parameter, as the venue's `AdminRestController`
/// does. Every command needs a non-blank `reason`; without one it is rejected here with a field
/// error, never sent.
///
/// **Two halts.** `market.instrument.*` are the typed instrument-service commands: they set the
/// reference-data `halted` / `suspended` flags that pre-trade checks enforce. `market.trading.*` change
/// the matching engine's trading state (`instrument-status`) through the sequenced `AdminRestController`
/// routes, which are keyed by symbol: the plugin first reads the instrument (`GET
/// /admin/instruments/{instrumentId}`) for its symbol.
///
/// **Outcome.** A 2xx response is the command's result (the response object's scalar fields). Any
/// other status rejects with the API's code — `code` from a typed endpoint (`MISSING_REASON`,
/// `NOT_FOUND`, `TYPE_MISMATCH`, …) or `status` from a legacy one — and the message
/// `<code>: <reason or message>` (the WebUI shell displays messages, not codes); a missing reason or
/// value is reported on that field. An unreachable API rejects with
/// `UNAVAILABLE`.
///
/// Config: `adminRestBaseUrl` (required, e.g. `http://venue-host:8080`), `adminApiKey` (the
/// `X-Admin-Key`; use a `${ENV}` placeholder in the metadata, never a literal), `httpTimeoutMs`
/// (connect timeout, default 5000; each command is bounded by its own metadata timeout).
///
/// Thread safety: [#execute] may run concurrently on host scheduler threads; the plugin holds only
/// immutable configuration and a thread-safe HTTP client after [#start].
public final class AdminCommandPlugin implements ActionPlugin {

    /// The plugin id metadata data sources name.
    public static final String PLUGIN_ID = "soliscode.market-admin";
    /// Base URL of the venue's admin REST API.
    public static final String ADMIN_REST_BASE_URL = "adminRestBaseUrl";
    /// The `X-Admin-Key` sent with every command.
    public static final String ADMIN_API_KEY = "adminApiKey";
    /// Connect timeout, in milliseconds.
    public static final String HTTP_TIMEOUT_MS = "httpTimeoutMs";
    /// The request header the venue authenticates.
    public static final String API_KEY_HEADER = "X-Admin-Key";
    /// The mandatory reason parameter.
    public static final String REASON = "reason";

    /// Metadata command id → REST route.
    public static final Map<String, Route> ROUTES = Map.ofEntries(
            body("market.instrument.halt", "POST", "/admin/instruments/{instrumentId}/halt"),
            body("market.instrument.resume", "POST", "/admin/instruments/{instrumentId}/resume"),
            body("market.instrument.suspend", "POST", "/admin/instruments/{instrumentId}/suspend"),
            body("market.instrument.unsuspend", "POST", "/admin/instruments/{instrumentId}/unsuspend"),
            trading("market.trading.halt", "halt"),
            trading("market.trading.resume", "resume"),
            trading("market.trading.resume-auction", "resume-auction"),
            trading("market.trading.suspend", "suspend"),
            trading("market.trading.unsuspend", "unsuspend"),
            trading("market.trading.trigger-auction", "trigger-auction"),
            body("market.firm.suspend", "POST", "/admin/firms/{firmId}/suspend"),
            body("market.firm.resume", "POST", "/admin/firms/{firmId}/resume"),
            body("market.account.close", "DELETE", "/admin/accounts/{accountId}"),
            body("market.session.remove", "DELETE", "/admin/sessions/{senderCompId}/{targetCompId}"),
            body("market.config.set", "PUT", "/admin/config/{key}", "value"),
            body("market.config.reset", "DELETE", "/admin/config/{key}"),
            query("market.kill-switch.session", "/admin/kill-switch/session/{compId}"),
            query("market.kill-switch.firm", "/admin/kill-switch/firm/{firmId}"),
            query("market.kill-switch.account", "/admin/kill-switch/account/{accountId}"),
            query("market.kill-switch.session.unblock", "/admin/kill-switch/session/{compId}/unblock"),
            query("market.kill-switch.firm.unblock", "/admin/kill-switch/firm/{firmId}/unblock"),
            query("market.kill-switch.account.unblock", "/admin/kill-switch/account/{accountId}/unblock"));

    private static final Logger LOG = System.getLogger(AdminCommandPlugin.class.getName());
    private static final Version PLUGIN_VERSION = Version.of(0, 1, 0);
    private static final Version ACTION_SPI_VERSION = Version.of(1, 0, 0);
    private static final Pattern PATH_PARAM = Pattern.compile("\\{([A-Za-z][A-Za-z0-9]*)}");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long DEFAULT_HTTP_TIMEOUT_MS = 5_000L;

    private volatile HealthStatus health = HealthStatus.down("not started");
    private @Nullable String baseUrl;
    private @Nullable String apiKey;
    private Duration connectTimeout = Duration.ofMillis(DEFAULT_HTTP_TIMEOUT_MS);
    private @Nullable HttpClient http;

    /// Creates the plugin; the host calls [#init] and [#start] before any command.
    public AdminCommandPlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        return PluginDescriptor.forActions(PLUGIN_ID, PLUGIN_VERSION, ACTION_SPI_VERSION);
    }

    @Override
    public void init(final PluginContext ctx) {
        String url = ctx.config().getString(ADMIN_REST_BASE_URL).orElseThrow(() -> new IllegalStateException(
                PLUGIN_ID + " plugin requires config '" + ADMIN_REST_BASE_URL + "'"));
        this.baseUrl = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.apiKey = ctx.config().getString(ADMIN_API_KEY).filter(key -> !key.isBlank()).orElse(null);
        this.connectTimeout = Duration.ofMillis(ctx.config().getLong(HTTP_TIMEOUT_MS, DEFAULT_HTTP_TIMEOUT_MS));
    }

    @Override
    public synchronized void start() {
        if (http == null) {
            http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        }
        health = HealthStatus.up();
    }

    @Override
    public synchronized void stop() {
        HttpClient client = http;
        http = null;
        if (client != null) {
            client.close();
        }
        health = HealthStatus.down("stopped");
    }

    @Override
    public HealthStatus health() {
        return health;
    }

    @Override
    public void execute(final CommandRequest command, final CommandCallback callback) {
        Route route = ROUTES.get(command.commandId());
        if (route == null) {
            callback.reject("NO_SUCH_COMMAND", "unknown market admin command " + command.commandId(), List.of());
            return;
        }
        String reason = param(command.params(), REASON);
        if (reason == null || reason.isBlank()) {
            callback.reject("MISSING_REASON", "a reason is required",
                    List.of(new FieldError(REASON, "a reason is required")));
            return;
        }
        HttpClient client = http;
        String base = baseUrl;
        if (client == null || base == null) {
            callback.reject("UNAVAILABLE", PLUGIN_ID + " plugin is not running", List.of());
            return;
        }
        callback.ack();
        HttpResponse<String> response;
        try {
            FieldMap params = command.params();
            if (route.symbolLookup()) {
                String symbol = symbolOf(client, base, param(params, "instrumentId"), command, callback);
                if (symbol == null) {
                    return;
                }
                params = FieldMap.builder().put("symbol", symbol).build().merge(params);
            }
            HttpRequest request = request(base, route, params, command.timeout());
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (final MissingParamException e) {
            callback.reject("MISSING_PARAM", e.message(), List.of(new FieldError(e.param, e.message())));
            return;
        } catch (final IOException e) {
            LOG.log(Level.WARNING, () -> "admin command " + command.commandId() + " failed: " + e);
            callback.reject("UNAVAILABLE", "the venue admin API could not be reached: " + e.getMessage(), List.of());
            return;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            callback.reject("INTERRUPTED", "command interrupted", List.of());
            return;
        }
        deliver(response, callback);
    }

    /// The symbol of `instrumentId`, read from the typed instrument API; `null` (the command rejected)
    /// if it cannot be read.
    private @Nullable String symbolOf(final HttpClient client, final String base, final @Nullable String instrumentId,
            final CommandRequest command, final CommandCallback callback) throws IOException, InterruptedException {
        if (instrumentId == null || instrumentId.isBlank()) {
            throw new MissingParamException("instrumentId");
        }
        HttpRequest.Builder get = HttpRequest.newBuilder(URI.create(base + "/admin/instruments/"
                        + URLEncoder.encode(instrumentId, StandardCharsets.UTF_8)))
                .timeout(command.timeout()).header("Accept", "application/json").GET();
        if (apiKey != null) {
            get.header(API_KEY_HEADER, apiKey);
        }
        HttpResponse<String> response = client.send(get.build(), HttpResponse.BodyHandlers.ofString());
        String symbol = text(parse(response.body()).path("instrument"), "symbol");
        if (response.statusCode() / 100 != 2 || symbol == null) {
            deliver(response, callback);
            return null;
        }
        return symbol;
    }

    /// Builds the HTTP request for one command.
    HttpRequest request(final String base, final Route route, final FieldMap params, final Duration timeout) {
        String reason = param(params, REASON);
        StringBuilder uri = new StringBuilder(base).append(expand(route.path(), params));
        HttpRequest.Builder builder = HttpRequest.newBuilder().timeout(timeout);
        if (apiKey != null) {
            builder.header(API_KEY_HEADER, apiKey);
        }
        if (route.reasonInQuery()) {
            uri.append("?reason=").append(URLEncoder.encode(reason == null ? "" : reason, StandardCharsets.UTF_8));
            builder.method(route.method(), HttpRequest.BodyPublishers.noBody());
        } else {
            ObjectNode body = JSON.createObjectNode();
            for (final String name : route.bodyParams()) {
                String value = param(params, name);
                if (value == null) {
                    throw new MissingParamException(name);
                }
                body.put(name, value);
            }
            body.put(REASON, reason);
            builder.header("Content-Type", "application/json")
                    .method(route.method(), HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        return builder.uri(URI.create(uri.toString())).build();
    }

    private static void deliver(final HttpResponse<String> response, final CommandCallback callback) {
        JsonNode body = parse(response.body());
        if (response.statusCode() / 100 == 2) {
            FieldMap.Builder result = FieldMap.builder();
            body.properties().forEach(field -> {
                if (field.getValue().isValueNode() && !field.getValue().isNull()) {
                    result.string(field.getKey(), field.getValue().asString());
                }
            });
            callback.result(result.build());
            return;
        }
        String code = text(body, "code");
        if (code == null || code.chars().allMatch(Character::isDigit)) {
            code = text(body, "status");
        }
        if (code == null) {
            code = "HTTP_" + response.statusCode();
        }
        String message = text(body, "reason");
        if (message == null) {
            message = text(body, "message");
        }
        if (message == null) {
            message = "the venue admin API answered HTTP " + response.statusCode();
        }
        // The shell shows the message, not the code: lead with the code so the operator sees it.
        String shown = code + ": " + message;
        callback.reject(code, shown, fieldErrors(code, shown));
    }

    /// A rejection that names one input goes on that field of the form.
    private static List<FieldError> fieldErrors(final String code, final String message) {
        List<FieldError> errors = new ArrayList<>();
        switch (code) {
            case "MISSING_REASON" -> errors.add(new FieldError(REASON, message));
            case "MISSING_VALUE", "TYPE_MISMATCH", "VALIDATION_FAILED" -> errors.add(new FieldError("value", message));
            default -> {
                // not tied to one input: shown on the form
            }
        }
        return errors;
    }

    private static String expand(final String path, final FieldMap params) {
        Matcher matcher = PATH_PARAM.matcher(path);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value = param(params, name);
            if (value == null || value.isBlank()) {
                throw new MissingParamException(name);
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static @Nullable String param(final FieldMap params, final String name) {
        if (!params.has(name)) {
            return null;
        }
        Object value = params.get(name);
        return value == null ? null : value.toString();
    }

    private static JsonNode parse(final @Nullable String body) {
        if (body == null || body.isBlank()) {
            return JSON.createObjectNode();
        }
        try {
            JsonNode node = JSON.readTree(body);
            return node.isObject() ? node : JSON.createObjectNode();
        } catch (final RuntimeException e) {
            return JSON.createObjectNode();
        }
    }

    private static @Nullable String text(final JsonNode body, final String field) {
        JsonNode value = body.path(field);
        if (value.isMissingNode()) {
            return null;
        }
        return value == null || value.isNull() || !value.isValueNode() ? null : value.asString();
    }

    private static Map.Entry<String, Route> body(final String commandId, final String method, final String path,
            final String... bodyParams) {
        return Map.entry(commandId, new Route(method, path, List.of(bodyParams), false, false));
    }

    private static Map.Entry<String, Route> query(final String commandId, final String path) {
        return Map.entry(commandId, new Route("POST", path, List.of(), true, false));
    }

    private static Map.Entry<String, Route> trading(final String commandId, final String action) {
        return Map.entry(commandId, new Route("POST", "/admin/instruments/{symbol}/" + action, List.of(), true,
                true));
    }

    /// One command's REST route.
    ///
    /// @param method the HTTP method
    /// @param path the path, with `{param}` segments filled from the command's params
    /// @param bodyParams params sent in the JSON body besides the reason
    /// @param reasonInQuery whether the reason goes in the query string (legacy `AdminRestController` routes)
    /// @param symbolLookup whether `{symbol}` is read from the instrument named by the `instrumentId` param
    public record Route(String method, String path, List<String> bodyParams, boolean reasonInQuery,
            boolean symbolLookup) {
    }

    /// A path or body param the command did not carry.
    private static final class MissingParamException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String param;

        MissingParamException(final String paramArg) {
            super(messageFor(paramArg));
            this.param = paramArg;
        }

        String message() {
            return messageFor(param);
        }

        private static String messageFor(final String paramArg) {
            return "missing parameter '" + paramArg + "'";
        }
    }
}
