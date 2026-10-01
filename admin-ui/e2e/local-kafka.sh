#!/usr/bin/env bash
# T-0195: a single-node KRaft Kafka broker for the admin UI's production-mode browser tests, from the
# market-event-feed test broker (no Kafka install). Stays in the foreground; Ctrl-C stops it.
#
# Usage: admin-ui/e2e/local-kafka.sh [port]     (default 19092; then
#        KAFKA_BOOTSTRAP_SERVERS=localhost:<port> ADMIN_UI_MODE=prod pnpm e2e)
# Needs `mvn -pl market-event-feed test-compile` (or an install) first.
set -euo pipefail

PORT="${1:-19092}"
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
DATA="$HERE/.stack/kafka"
rm -rf "$DATA" && mkdir -p "$DATA"

CP_FILE="$DATA/classpath.txt"
mvn -q -f "$ROOT/pom.xml" -pl market-event-feed dependency:build-classpath \
  -Dmdep.includeScope=test -Dmdep.outputFile="$CP_FILE" > /dev/null
CP="$ROOT/market-event-feed/target/test-classes:$ROOT/market-event-feed/target/classes:$(cat "$CP_FILE")"

cat > "$DATA/broker.jsh" <<JSH
var broker = com.soliscode.market.eventfeed.kafka.EmbeddedKafkaBroker.start(java.nio.file.Path.of("$DATA"), $PORT);
System.out.println("embedded Kafka broker ready on " + broker.bootstrapServers());
Thread.currentThread().join();
JSH
exec jshell --class-path "$CP" -R-Xmx1g "$DATA/broker.jsh"
