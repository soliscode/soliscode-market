#!/usr/bin/env bash
# T-0413: builds external-oe-plugin.jar, the order-entry plugin ExternalPluginSystemTest loads from a
# plugin directory as "a plugin built against an older major version" (ADR 051 §2): start-up is
# refused, and it is told to be rebuilt (T-0182).
#
# It compiles src/ against market-api 0.1.35 alone, which is plugin API 1.0.0 by definition, and packs
# the classes and the service file. The jar is committed: it is a real 1.0.0 plugin, which has no
# pluginApiVersion(). Run it only to change the plugin, from this
# directory; market-api 0.1.35 must be in the local Maven repository (every release installs it).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="${M2_REPO:-$HOME/.m2/repository}"
api="$repo/com/soliscode/market-api/0.1.35/market-api-0.1.35.jar"
[[ -f "$api" ]] || { echo "build.sh: $api not found" >&2; exit 1; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes/META-INF/services"
javac --release 25 -proc:none -classpath "$api" -d "$work/classes" \
    $(find "$here/src" -name '*.java')
cp "$here/src/META-INF/services/"* "$work/classes/META-INF/services/"
# A plain manifest: no Class-Path, which the venue refuses in a plugin directory.
jar --create --file "$here/external-oe-plugin.jar" --no-manifest -C "$work/classes" .
echo "build.sh: wrote $here/external-oe-plugin.jar"
