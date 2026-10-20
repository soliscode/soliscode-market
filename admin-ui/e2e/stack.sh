#!/usr/bin/env bash
# T-0195: starts the admin UI's test stack for the Playwright suite and stays in the foreground
# (Playwright's webServer owns its lifetime; Ctrl-C / SIGTERM stops everything it started):
#
#   - a Topology B venue (market-app boot jar, the system tests' topology-b configuration) with its
#     admin REST API on :8080 and an X-Admin-Key;
#   - in prod mode, the market event feed (market-event-feed boot jar) publishing to the Kafka
#     cluster at $KAFKA_BOOTSTRAP_SERVERS;
#   - the WebUI monolith on :8090 serving the market's app definition (dev or prod) with the
#     admin-ui plugin jar.
#
# Usage: admin-ui/e2e/stack.sh dev|prod      (after `mvn -DskipTests -Djacoco.check.skip=true install`
#                                            and `mvn -pl admin-ui -P webui-run process-resources`,
#                                            which fetches the monolith and the Kafka plugin bundle of
#                                            the build's webui.version from the release repository)
#
# The monolith loads the definition with --webui.metadata.bundled=file:<path> (WebUI #218; a missing
# file fails startup), and prod tables reach soliscode.kafka-consumer through `sourceOptions` (#217).
set -euo pipefail

MODE="${1:-dev}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
for jar in "$ROOT/admin-ui/target/webui/webui-monolith-app.jar" "$ROOT/admin-ui/target/webui/plugins/webui-plugin-kafka.jar"; do
  [[ -f "$jar" ]] || { echo "stack.sh: $jar missing: run mvn -pl admin-ui -P webui-run process-resources" >&2; exit 2; }
done
WORK="$HERE/.stack/$MODE"
rm -rf "$WORK" && mkdir -p "$WORK/plugins"

export MARKET_ADMIN_URL="http://localhost:${VENUE_HTTP_PORT:-8080}"
export MARKET_ADMIN_KEY="${MARKET_ADMIN_KEY:-e2e-admin-key}"
export MARKET_COMMAND_LOG_DIR="$WORK/venue/commands"
export MARKET_EVENT_LOG_DIR="$WORK/venue/events"
export MARKET_ADMIN_BROADCAST_DIR="$WORK/venue/admin-broadcast"
export VENUE_ID="${VENUE_ID:-E2E}"

JAVA_FLAGS=(--enable-preview --sun-misc-unsafe-memory-access=allow -XX:+EnableDynamicAgentLoading -Xshare:off
  --add-exports java.base/jdk.internal.ref=ALL-UNNAMED --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
  --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED
  --add-opens java.base/java.lang=ALL-UNNAMED)

PIDS=()
cleanup() { for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null || true; done; wait || true; }
trap cleanup EXIT INT TERM

# The venue runs on the system tests' fixed clock (VenueTestClock.START: a Monday, mid-session in UTC,
# hours from every schedule boundary), advancing at real speed from now, so a run does not depend on
# the time of day: on the wall clock outside trading hours the schedule closes the instruments, and
# since T-0250 a resume returns them to the state the schedule gives. VENUE_CLOCK_START=system runs
# it on the system clock instead.
VENUE_CLOCK_START="${VENUE_CLOCK_START:-2026-01-05T12:00:00Z}"
CLOCK_FLAGS=()
if [[ "$VENUE_CLOCK_START" != "system" ]]; then
  CLOCK_FLAGS=(-Dmarket.clock.start="$VENUE_CLOCK_START" -Dmarket.clock.anchor="$(date -u +%Y-%m-%dT%H:%M:%SZ)")
fi

# market.topology (a system property) selects the topology profile; topology-b = MULTI_PROCESS_LOCAL.
java "${JAVA_FLAGS[@]}" "${CLOCK_FLAGS[@]}" -Dmarket.topology=MULTI_PROCESS_LOCAL -jar "$ROOT/market-app/target/market-app-0.1-SNAPSHOT-boot.jar" \
  --spring.config.additional-location="file:$ROOT/market-system-tests/src/test/resources/application-topology-b.yml" \
  --server.port="${VENUE_HTTP_PORT:-8080}" \
  --market.order-entry.port="${VENUE_OE_PORT:-9880}" \
  --market.market-data.port="${VENUE_MD_PORT:-9881}" \
  --market.drop-copy.port="${VENUE_DC_PORT:-9882}" \
  --market.drop-copy.store-path="$WORK/venue/dc-store" \
  --market.persistence.command-log-path="$MARKET_COMMAND_LOG_DIR" \
  --market.persistence.event-log-path="$MARKET_EVENT_LOG_DIR" \
  --market.persistence.snapshot-path="$WORK/venue/snapshots" \
  --market.admin.broadcast.log-path="$MARKET_ADMIN_BROADCAST_DIR" \
  --market.admin.rest.api-key="$MARKET_ADMIN_KEY" \
  --market.admin.rest.principal-name=e2e-operator \
  --market.admin.rest.roles='*' \
  --market.trading-scheduler.publish-market-open-on-start=true \
  > "$WORK/venue.log" 2>&1 &
PIDS+=($!)

if [[ "$MODE" == "prod" ]]; then
  : "${KAFKA_BOOTSTRAP_SERVERS:?prod mode needs KAFKA_BOOTSTRAP_SERVERS (a running Kafka cluster)}"
  java "${JAVA_FLAGS[@]}" -jar "$ROOT/market-event-feed/target/market-event-feed-0.1-SNAPSHOT-boot.jar" \
    --server.port="${FEED_HTTP_PORT:-8097}" \
    --market.event-feed.venue-id="$VENUE_ID" \
    --market.event-feed.bootstrap-servers="$KAFKA_BOOTSTRAP_SERVERS" \
    --market.event-feed.command-log-path="$MARKET_COMMAND_LOG_DIR" \
    --market.event-feed.event-log-path="$MARKET_EVENT_LOG_DIR" \
    --market.event-feed.admin-broadcast-path="$MARKET_ADMIN_BROADCAST_DIR" \
    --market.event-feed.checkpoint-file="$WORK/feed.checkpoint" \
    --market.event-feed.admin-rest-url="$MARKET_ADMIN_URL" \
    --market.event-feed.admin-api-key="$MARKET_ADMIN_KEY" \
    > "$WORK/event-feed.log" 2>&1 &
  PIDS+=($!)
  # The stock Kafka consumer plugin: its bundle (classifier `plugin`) at the build's webui.version,
  # resolved by the webui-run profile.
  cp "$ROOT"/admin-ui/target/webui/plugins/webui-plugin-kafka.jar "$WORK/plugins/"
fi

cp "$ROOT"/admin-ui/target/admin-ui-0.1-SNAPSHOT-plugin.jar "$WORK/plugins/"
WEBUI_PLUGINS_DIR="$WORK/plugins" java "${JAVA_FLAGS[@]}" -jar "$ROOT/admin-ui/target/webui/webui-monolith-app.jar" \
  --spring.profiles.active=dev \
  --server.port="${MONOLITH_PORT:-8090}" \
  --webui.metadata.bundled="file:$ROOT/admin-ui/webui/market-admin-$MODE.json" \
  > "$WORK/monolith.log" 2>&1 &
PIDS+=($!)

echo "admin UI stack ($MODE): venue $MARKET_ADMIN_URL, monolith :${MONOLITH_PORT:-8090}; logs in $WORK"
# Until any process exits (macOS bash 3.2 has no `wait -n`).
while true; do
  for pid in "${PIDS[@]}"; do
    if ! kill -0 "$pid" 2>/dev/null; then
      echo "a stack process exited; see the logs in $WORK" >&2
      exit 1
    fi
  done
  sleep 1
done
