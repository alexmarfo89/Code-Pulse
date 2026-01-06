#!/usr/bin/env bash
# A/B benchmark of the analysis pipeline: full path vs the ML stage switched
# off, reporting the latency and accuracy delta between the two.
#
# Both arms replay the same synthetic pull requests (same --seed), so the only
# variable is the ML stage. The orchestrator is recreated between arms with
# ML_ENABLED flipped; everything else in the stack stays up.
#
#   scripts/bench-pipeline.sh                  # 200 PRs per arm at 10/s
#   COUNT=500 RATE=20 scripts/bench-pipeline.sh
#
# The report covers latency (end to end, client, per stage) and accuracy: the
# generator knows which diffs carry risky patterns, so detection with ML (the
# bug-risk score) is compared with detection without it (static analysis
# findings alone) as accuracy, precision, recall and F1 deltas.
#
# Results land in bench/<timestamp>/{ml.json,no-ml.json,report.txt}. The ML
# arm is also checked against the end-to-end SLO (p50 < 1.6s, p95 < 3.0s) and
# the script exits non-zero when it misses.
#
# Needs: the stack up (`make up`), docker compose, curl, python3, and
# GITHUB_WEBHOOK_SECRET (read from .env when not exported).

set -euo pipefail

cd "$(dirname "$0")/.."

COUNT="${COUNT:-200}"
RATE="${RATE:-10}"
SEED="${SEED:-42}"
WARMUP="${WARMUP:-20}"
GATEWAY_URL="${GATEWAY_URL:-http://localhost:8081}"
ORCHESTRATOR_HEALTH="${ORCHESTRATOR_HEALTH:-http://localhost:8080/actuator/health}"
PYTHON="${PYTHON:-python3}"
OUT="${OUT:-bench/$(date +%Y%m%d-%H%M%S)}"
read -r -a COMPOSE <<< "${COMPOSE:-docker compose}"

log() { printf '\033[1;34m==>\033[0m %s\n' "$*" >&2; }
die() { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 2; }

for tool in curl "$PYTHON" "${COMPOSE[0]}"; do
  command -v "$tool" > /dev/null || die "$tool is required"
done

if [[ -z "${GITHUB_WEBHOOK_SECRET:-}" && -f .env ]]; then
  GITHUB_WEBHOOK_SECRET="$(sed -n 's/^GITHUB_WEBHOOK_SECRET=//p' .env | tail -n 1 | tr -d "\"'\r")"
fi
[[ -n "${GITHUB_WEBHOOK_SECRET:-}" ]] || die "GITHUB_WEBHOOK_SECRET is not set and not found in .env"
export GITHUB_WEBHOOK_SECRET GATEWAY_URL

"${COMPOSE[@]}" ps --status running --services 2> /dev/null | grep -qx gateway \
  || die "the stack is not running; start it with 'make up'"

mkdir -p "$OUT"

toggled=0
restore() {
  if (( toggled )); then
    log "restoring orchestrator with ML_ENABLED=true"
    ML_ENABLED=true "${COMPOSE[@]}" up -d --no-deps --force-recreate orchestrator > /dev/null 2>&1 || true
  fi
}
trap restore EXIT

wait_healthy() {
  local deadline=$((SECONDS + 180))
  until curl -fsS "$ORCHESTRATOR_HEALTH" 2> /dev/null | grep -q '"status":"UP"'; do
    (( SECONDS < deadline )) || die "orchestrator did not become healthy within 180s"
    sleep 2
  done
}

run_arm() {
  local label="$1" ml_enabled="$2"
  log "arm '$label': recreating orchestrator with ML_ENABLED=$ml_enabled"
  toggled=1
  ML_ENABLED="$ml_enabled" "${COMPOSE[@]}" up -d --no-deps --force-recreate orchestrator > /dev/null
  wait_healthy

  # Warm the JIT, connection pools and (in the ML arm) the model before
  # measuring; the first requests after a restart are not representative.
  log "arm '$label': warming up with $WARMUP requests"
  "$PYTHON" scripts/seed-prs.py --count "$WARMUP" --rate "$RATE" --seed 1 --quiet --no-demo-user > /dev/null || true

  log "arm '$label': $COUNT requests at $RATE/s"
  "$PYTHON" scripts/seed-prs.py --count "$COUNT" --rate "$RATE" --seed "$SEED" --quiet --no-demo-user \
    --json "$OUT/$label.json" | sed -n '/^delivered/,/^mean bug risk/p' >&2
}

run_arm ml true
run_arm no-ml false

"$PYTHON" - "$OUT/ml.json" "$OUT/no-ml.json" << 'PY' | tee "$OUT/report.txt"
import json
import sys

ml, no_ml = (json.load(open(path, encoding="utf-8")) for path in sys.argv[1:3])

def cell(value):
    return "-" if value is None else f"{value:,.0f}ms"

def delta(a, b):
    if a is None or b is None:
        return "-"
    pct = f" ({(a - b) / b:+.0%})" if b else ""
    return f"{a - b:+,.0f}ms{pct}"

print()
print(f"A/B pipeline benchmark: {ml['sent']} PRs per arm")
print()
print(f"{'':<22}{'ML on':>12}{'ML off':>12}{'ML cost':>20}")
for label, key in (("end to end", "pipeline_ms"), ("client", "client_ms")):
    for pct in ("p50", "p95", "p99"):
        a, b = ml[key][pct], no_ml[key][pct]
        print(f"{label + ' ' + pct:<22}{cell(a):>12}{cell(b):>12}{delta(a, b):>20}")

for stage in sorted(set(ml["stage_ms"]) | set(no_ml["stage_ms"])):
    a = ml["stage_ms"].get(stage, {}).get("p50")
    b = no_ml["stage_ms"].get(stage, {}).get("p50")
    print(f"{'stage ' + stage + ' p50':<22}{cell(a):>12}{cell(b):>12}")

def pct(value):
    return "-" if value is None else f"{value:.1%}"

def pp(a, b):
    return "-" if a is None or b is None else f"{(a - b) * 100:+.1f} pp"

# Accuracy: the ML arm is judged on its bug-risk score; the no-ML arm on the
# only signal it has left, whether static analysis flagged anything.
with_ml = ml["quality"]["ml"]
without_ml = no_ml["quality"]["static"]
print()
print(f"detection vs ground truth ({ml['quality']['labelled']} PRs, "
      f"{pct(ml['quality']['risky_share'])} seeded risky, ML threshold {ml['quality']['threshold']})")
print(f"{'':<22}{'ML on':>12}{'ML off':>12}{'delta':>20}")
for metric in ("accuracy", "precision", "recall", "f1"):
    a = with_ml[metric] if with_ml else None
    b = without_ml[metric] if without_ml else None
    print(f"{metric:<22}{pct(a):>12}{pct(b):>12}{pp(a, b):>20}")
print(f"{'auc (ML score)':<22}{pct(with_ml.get('auc') if with_ml else None):>12}{'-':>12}")

print()
print(f"throughput            {ml['throughput_rps']:>10} {no_ml['throughput_rps']:>11} PR/s")
print(f"delivered             {ml['delivered']:>10} {no_ml['delivered']:>11}")
print(f"ml stage status       {ml['stage_status'].get('ml', {})}  vs  {no_ml['stage_status'].get('ml', {})}")

p50, p95 = ml["pipeline_ms"]["p50"], ml["pipeline_ms"]["p95"]
slo_ok = p50 is not None and p95 is not None and p50 < 1600 and p95 < 3000
degraded = ml["stage_status"].get("ml", {}).get("degraded", 0)
print()
print(f"SLO (ML on): p50 {cell(p50)} < 1,600ms, p95 {cell(p95)} < 3,000ms -> {'PASS' if slo_ok else 'FAIL'}")
if degraded:
    print(f"warning: {degraded} ML-arm results were degraded; the ML cost above is understated")
complete = ml["delivered"] == ml["sent"] and no_ml["delivered"] == no_ml["sent"]
if not complete:
    print("warning: not every delivery succeeded; see the JSON summaries")
# An orchestrator image that predates ML_ENABLED ignores the switch, which
# would make the comparison meaningless rather than merely noisy.
toggled = set(no_ml["stage_status"].get("ml", {})) == {"skipped"}
if not toggled:
    print("error: the ML-off arm still ran the ML stage; rebuild the orchestrator image")
sys.exit(0 if slo_ok and complete and toggled else 1)
PY
status=${PIPESTATUS[0]}

log "results in $OUT"
exit "$status"
