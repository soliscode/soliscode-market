#!/usr/bin/env bash
# T-0267: builds WebUI's demo shell from the RELEASED framework source and previews it on :4174,
# pointed at the monolith with VITE_SWP_URL (WebUI #219; a ws:// URL, which also sets the preview's
# CSP connect-src). The monolith serves no UI, and the shell is not a release artifact (its gateway
# URL and OIDC settings are fixed at build time), so it is built here from the release tag, never
# from whatever branch a checkout is on (the framework's docs/consuming/README.md section 1).
#
# The release is the build's `webui.version` (root pom.xml); its source is a detached worktree of tag
# v<version> at $WEBUI_SRC (default ~/.soliscode/webui-src/<version>), added from the framework
# checkout $WEBUI_REPO (default ~/dev/soliscode-webui) if it is not there yet. `buf` must be on PATH: the
# protocol package generates its sources at build time.
#
# Usage: admin-ui/e2e/webui-shell.sh      (VITE_SWP_URL set by the caller; Playwright's webServer)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"

VERSION="$(mvn -q -f "$ROOT/pom.xml" -N help:evaluate -Dexpression=webui.version -DforceStdout)"
case "$VERSION" in
  ''|*SNAPSHOT*) echo "webui-shell: webui.version is '$VERSION'; a release is required" >&2; exit 2 ;;
esac
WEBUI_REPO="${WEBUI_REPO:-$HOME/dev/soliscode-webui}"
WEBUI_SRC="${WEBUI_SRC:-$HOME/.soliscode/webui-src/$VERSION}"

if [[ ! -d "$WEBUI_SRC" ]]; then
  mkdir -p "$(dirname "$WEBUI_SRC")"
  git -C "$WEBUI_REPO" worktree add --detach "$WEBUI_SRC" "v$VERSION"
fi
if [[ "$(git -C "$WEBUI_SRC" describe --tags --exact-match HEAD 2>/dev/null)" != "v$VERSION" ]]; then
  echo "webui-shell: $WEBUI_SRC is not at tag v$VERSION" >&2
  exit 2
fi
command -v buf >/dev/null || { echo "webui-shell: buf must be on PATH" >&2; exit 2; }

echo "webui-shell: building the shell of webui $VERSION from $WEBUI_SRC"
cd "$WEBUI_SRC"
pnpm install --frozen-lockfile
pnpm build
cd client/apps/demo
exec pnpm preview
