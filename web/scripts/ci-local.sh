#!/usr/bin/env bash
# CI local: los mismos pasos que .github/workflows/web.yml, sobre un commit concreto, para cuando
# GitHub Actions no está disponible. No despliega nada.
#
# Uso (desde cualquier carpeta del repositorio):
#   web/scripts/ci-local.sh [commit]           # por defecto HEAD; modo publicación, como la CI
#   web/scripts/ci-local.sh --draft [commit]   # modo borrador (WEB_BUILD_MODE=draft): admite el
#                                              # marcador del responsable (ADR-87). No sirve para
#                                              # validar un despliegue.
#
# Trabaja en una copia limpia del commit (git worktree temporal), así que los cambios sin commit
# no cuentan. Necesita Node 22 (como la CI), npm, curl y el puerto 8797 libre.
set -euo pipefail

mode="publish"
if [ "${1:-}" = "--draft" ]; then
  mode="draft"
  shift
  export WEB_BUILD_MODE=draft
else
  unset WEB_BUILD_MODE
fi
ref="${1:-HEAD}"
repo="$(git rev-parse --show-toplevel)"
sha="$(git -C "$repo" rev-parse --verify "$ref^{commit}")"
tmp="$(mktemp -d "${TMPDIR:-/tmp}/shareon-web-ci.XXXXXX")"
log="$tmp/ci.log"
dev_pid=""

cleanup() {
  [ -n "$dev_pid" ] && kill "$dev_pid" 2>/dev/null || true
  pkill -f "wrangler dev --port 8797" 2>/dev/null || true
  git -C "$repo" worktree remove --force "$tmp/src" 2>/dev/null || true
}
trap cleanup EXIT

step() { printf '\n== %s\n' "$*" | tee -a "$log"; }
run() { printf '$ %s\n' "$*" | tee -a "$log"; "$@" 2>&1 | tee -a "$log"; }

git -C "$repo" worktree add --detach "$tmp/src" "$sha" >/dev/null
cd "$tmp/src/web"

step "Commit $sha ($(git log -1 --format=%s "$sha")), modo $mode"
node_major="$(node -p 'process.versions.node.split(".")[0]')"
echo "node $(node -v), npm $(npm -v)" | tee -a "$log"
[ "$node_major" = "22" ] || echo "AVISO: la CI usa Node 22; aquí es Node $node_major." | tee -a "$log"

step "npm ci --no-audit --no-fund"
run npm ci --no-audit --no-fund

step "public/ is up to date with content/ and src/ (npm run check:build)"
run npm run check:build

step "HTML validation (npm run validate)"
run npm run validate

step "Worker and static tests (npm test)"
run npm test

step "Tests against wrangler dev (npm run dev & npm run test:e2e)"
WRANGLER_SEND_METRICS=false npm run dev > "$tmp/wrangler.log" 2>&1 &
dev_pid=$!
for _ in $(seq 1 60); do curl -fs -o /dev/null http://127.0.0.1:8797/ && break; sleep 1; done
if ! run npm run test:e2e; then cat "$tmp/wrangler.log"; exit 1; fi

step "OK: todos los pasos de web.yml pasan en $sha (modo $mode)"
echo "Registro completo: $log"
