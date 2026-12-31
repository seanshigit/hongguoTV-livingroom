#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TLA_DIR="$SCRIPT_DIR/tla"
JAR="${TLA2TOOLS_JAR:-$HOME/.cache/tla/tla2tools.jar}"

if [[ ! -f "$JAR" ]]; then
  echo "Error: tla2tools.jar not found at $JAR (set TLA2TOOLS_JAR=/path/to/tla2tools.jar)" >&2
  exit 1
fi

MODE="${1:-patched}" # "patched" | "unpatched" | "both"

MODULES=(
  "PersistenceWriteQueue"
  "WaterfallFeedCoalescing"
  "RemoteVideoAndCacheLifecycle"
  "LanEphemeralServerLifecycle"
  "NavigationPlayerLifecycle"
  "CloudAccountSync"
  "AccountLoginLifecycle"
  "FavoriteCollectionMonitor"
  "CatalogWaterfallAndSearch"
  "ArtworkRecyclerLifecycle"
  "DanmakuRenderSurfaceEngine"
  "AppUpdaterLifecycle"
)

run_suite() {
  local flag="$1"
  local label="$2"
  local work_root
  work_root="$(mktemp -d "${TMPDIR:-/tmp}/tlc-work.XXXXXX")"
  trap 'rm -rf "$work_root"' RETURN

  echo "=================================================================="
  echo "  Running TLA+ TLC2 Model Checker — Mode: $label (Patched = $flag)"
  echo "=================================================================="

  local failures=0
  for mod in "${MODULES[@]}"; do
    local mod_work="$work_root/$mod"
    mkdir -p "$mod_work"
    cp "$TLA_DIR/$mod.tla" "$mod_work/$mod.tla"
    cat > "$mod_work/$mod.cfg" <<EOF
SPECIFICATION Spec
CONSTANT Patched = $flag
INVARIANT AllSafetyInvariants
EOF
    echo ""
    echo "--- Module: $mod (Patched = $flag) ---"
    set +e
    (
      cd "$mod_work" && \
      java -XX:+UseParallelGC -cp "$JAR" tlc2.TLC -workers auto -cleanup -metadir "$mod_work/states" -config "$mod.cfg" "$mod.tla"
    )
    local rc=$?
    set -e
    if [[ "$rc" -ne 0 ]]; then
      echo ">>> TLC RESULT: $mod (Patched = $flag) -> VIOLATION / COUNTEREXAMPLE FOUND (exit $rc)"
      failures=$((failures + 1))
    else
      echo ">>> TLC RESULT: $mod (Patched = $flag) -> VERIFIED (0 errors)"
    fi
  done

  if [[ "$flag" == "TRUE" && "$failures" -ne 0 ]]; then
    echo "ERROR: $failures patched module(s) failed TLC verification!" >&2
    return 1
  fi
  echo ""
  echo "Summary ($label): $(( ${#MODULES[@]} - failures ))/${#MODULES[@]} passed, $failures counterexample(s) found."
}

case "$MODE" in
  unpatched) run_suite "FALSE" "UNPATCHED (Pre-Fix Vulnerability Enumeration)" ;;
  patched)   run_suite "TRUE"  "PATCHED (Post-Fix Exhaustive Proof)" ;;
  both)
    run_suite "FALSE" "UNPATCHED (Pre-Fix Vulnerability Enumeration)"
    echo ""
    run_suite "TRUE"  "PATCHED (Post-Fix Exhaustive Proof)"
    ;;
  *)
    echo "Usage: $0 [patched|unpatched|both]" >&2
    exit 2
    ;;
esac
