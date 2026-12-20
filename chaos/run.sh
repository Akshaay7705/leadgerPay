#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -f .env ]; then
  set -a
  # shellcheck disable=SC1091
  . ./.env
  set +a
fi

COMPOSE_PROJECT="${COMPOSE_PROJECT:-ledgerpay-chaos}"
CHAOS_POSTGRES_PORT="${CHAOS_POSTGRES_PORT:-15432}"
CHAOS_KAFKA_PORT="${CHAOS_KAFKA_PORT:-19092}"
CHAOS_GATEWAY_PORT="${CHAOS_GATEWAY_PORT:-18080}"
POSTGRES_PORT="$CHAOS_POSTGRES_PORT"
KAFKA_PORT="$CHAOS_KAFKA_PORT"
GATEWAY_PORT="$CHAOS_GATEWAY_PORT"
BASE_URL="http://localhost:${GATEWAY_PORT}"
LEDGERPAY_ADMIN_TOKEN="${LEDGERPAY_ADMIN_TOKEN:-chaos-admin-token}"
LEDGERPAY_RECEIPT_SECRET="${LEDGERPAY_RECEIPT_SECRET:-chaos-receipt-secret}"
export COMPOSE_PROJECT POSTGRES_PORT KAFKA_PORT GATEWAY_PORT
export LEDGERPAY_ADMIN_TOKEN LEDGERPAY_RECEIPT_SECRET

PAYMENTS="${PAYMENTS:-100}"
WORKERS="${WORKERS:-2}"
PACE_MIN_MS="${PACE_MIN_MS:-250}"
PACE_MAX_MS="${PACE_MAX_MS:-550}"
WALLET_COUNT="${WALLET_COUNT:-10}"
FUNDING_MINOR="${FUNDING_MINOR:-100000}"
LOAD_TIMEOUT_SECONDS="${LOAD_TIMEOUT_SECONDS:-240}"
KILL_MIN_MS="${KILL_MIN_MS:-1200}"
KILL_MAX_MS="${KILL_MAX_MS:-2500}"

TS="$(date -u +%Y%m%dT%H%M%SZ)"
RUN_ID="chaos-${TS}-$$"
ARTIFACTS="chaos/reports/${TS}"
REPORT="chaos/reports/${TS}.md"
KILLS_LOG="${ARTIFACTS}/kills.log"
mkdir -p "$ARTIFACTS"
: > "$KILLS_LOG"

COMPOSE=(docker compose -p "$COMPOSE_PROJECT")

KILLER_PID=""
LOAD_PID=""

cleanup() {
  trap - EXIT INT TERM
  if [ -n "${KILLER_PID:-}" ]; then
    kill "$KILLER_PID" 2>/dev/null || true
  fi
  if [ -n "${LOAD_PID:-}" ]; then
    kill "$LOAD_PID" 2>/dev/null || true
  fi
  "${COMPOSE[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
}
trap cleanup EXIT INT TERM

ms_to_seconds() {
  local ms="$1"
  printf '%d.%03d' "$((ms / 1000))" "$((ms % 1000))"
}

wait_healthy() {
  local service="$1"
  local timeout="${2:-120}"
  local deadline=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -le "$deadline" ]; do
    if [ "$service" = "gateway" ]; then
      if curl -fsS --max-time 2 "${BASE_URL%/}/actuator/health" 2>/dev/null | grep -q '"status":"UP"'; then
        return 0
      fi
    else
      local cid
      cid="$("${COMPOSE[@]}" ps -a -q "$service" 2>/dev/null | head -n 1 || true)"
      if [ -n "$cid" ]; then
        local status
        status="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cid" 2>/dev/null || true)"
        if [ "$status" = "healthy" ]; then
          return 0
        fi
      fi
    fi
    sleep 1
  done
  return 1
}

kill_loop() {
  local load_pid="$1"
  local end_time=$(( $(date +%s) + LOAD_TIMEOUT_SECONDS + 60 ))
  local deck=(gateway gateway kafka postgres)
  local deck_index=4
  local target cid ts i j tmp

  while kill -0 "$load_pid" 2>/dev/null && [ "$(date +%s)" -lt "$end_time" ]; do
    local span=$(( KILL_MAX_MS - KILL_MIN_MS + 1 ))
    if [ "$span" -lt 1 ]; then span=1; fi
    local wait_ms=$(( KILL_MIN_MS + RANDOM % span ))
    sleep "$(ms_to_seconds "$wait_ms")"
    if ! kill -0 "$load_pid" 2>/dev/null; then
      break
    fi

    if [ "$deck_index" -ge 4 ]; then
      deck=(gateway gateway kafka postgres)
      for (( i=3; i>0; i-- )); do
        j=$(( RANDOM % (i + 1) ))
        tmp="${deck[$i]}"
        deck[$i]="${deck[$j]}"
        deck[$j]="$tmp"
      done
      deck_index=0
    fi
    target="${deck[$deck_index]}"
    deck_index=$(( deck_index + 1 ))
    cid="$("${COMPOSE[@]}" ps -a -q "$target" | head -n 1)"

    ts="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    if docker kill "$cid" >/dev/null 2>&1; then
      printf '%s killed %s\n' "$ts" "$target" >> "$KILLS_LOG"
    else
      printf '%s kill_failed %s\n' "$ts" "$target" >> "$KILLS_LOG"
      continue
    fi

    sleep "$(ms_to_seconds $(( 300 + RANDOM % 500 )))"
    docker start "$cid" >/dev/null 2>&1 || "${COMPOSE[@]}" up -d "$target" >> "${ARTIFACTS}/compose.log" 2>&1 || true
    printf '%s restart_requested %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$target" >> "$KILLS_LOG"

    if [ "$target" = "kafka" ]; then
      # Load traffic only needs Postgres and the gateway. Let Kafka recover while the next
      # random fault is scheduled; the post-load restore waits for Kafka to be healthy.
      printf '%s restart_in_progress %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$target" >> "$KILLS_LOG"
      continue
    fi

    if wait_healthy "$target" 90; then
      printf '%s healthy %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$target" >> "$KILLS_LOG"
    else
      printf '%s health_timeout %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$target" >> "$KILLS_LOG"
      "${COMPOSE[@]}" up -d "$target" >> "${ARTIFACTS}/compose.log" 2>&1 || true
    fi
  done
}

prop() {
  local file="$1" key="$2"
  if [ -f "$file" ]; then
    awk -F= -v k="$key" '$1==k {sub(/^[^=]*=/, ""); print; found=1; exit} END {if (!found) print "N/A"}' "$file"
  else
    echo "N/A"
  fi
}

echo "Building chaos tools..."
./mvnw -q -pl chaos -am -DskipTests package

echo "Starting isolated stack (compose project ${COMPOSE_PROJECT})..."
"${COMPOSE[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
"${COMPOSE[@]}" up -d --build > "${ARTIFACTS}/compose.log" 2>&1
if ! wait_healthy postgres 120; then echo "Postgres did not become healthy"; exit 1; fi
if ! wait_healthy kafka 120; then echo "Kafka did not become healthy"; exit 1; fi
if ! wait_healthy gateway 180; then echo "Gateway did not become healthy"; cat "${ARTIFACTS}/compose.log"; exit 1; fi

echo "Setting up wallets and top-ups..."
START_ISO="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
if ! java -cp chaos/target/chaos-0.0.1-SNAPSHOT.jar dev.ledgerpay.chaos.LoadGenerator setup \
  --base-url "$BASE_URL" --work-dir "$ARTIFACTS" --run-id "$RUN_ID" \
  --wallets "$WALLET_COUNT" --funding-minor "$FUNDING_MINOR" --timeout-seconds 120 \
  > "${ARTIFACTS}/setup.log" 2>&1; then
  echo "Setup failed:"
  cat "${ARTIFACTS}/setup.log"
  exit 1
fi

echo "Running ${PAYMENTS} payments with random duplicate requests and chaos faults..."
java -cp chaos/target/chaos-0.0.1-SNAPSHOT.jar dev.ledgerpay.chaos.LoadGenerator load \
  --base-url "$BASE_URL" --work-dir "$ARTIFACTS" --run-id "$RUN_ID" \
  --payments "$PAYMENTS" --workers "$WORKERS" \
  --pace-min-ms "$PACE_MIN_MS" --pace-max-ms "$PACE_MAX_MS" \
  --timeout-seconds "$LOAD_TIMEOUT_SECONDS" \
  > "${ARTIFACTS}/load.log" 2>&1 &
LOAD_PID=$!

kill_loop "$LOAD_PID" &
KILLER_PID=$!

set +e
wait "$LOAD_PID"
LOAD_EXIT=$?
wait "$KILLER_PID"
set -e

echo "Load finished (exit ${LOAD_EXIT}); restoring stack..."
"${COMPOSE[@]}" up -d postgres kafka gateway >> "${ARTIFACTS}/compose.log" 2>&1 || true
STACK_OK=1
if ! wait_healthy postgres 120; then echo "Postgres unhealthy after load"; STACK_OK=0; fi
if ! wait_healthy kafka 120; then echo "Kafka unhealthy after load"; STACK_OK=0; fi
if ! wait_healthy gateway 180; then echo "Gateway unhealthy after load"; STACK_OK=0; fi
END_ISO="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

CHECK_EXIT=0
if [ "$STACK_OK" -eq 1 ]; then
  echo "Checking invariants and reconciliation..."
  java -cp chaos/target/chaos-0.0.1-SNAPSHOT.jar dev.ledgerpay.chaos.InvariantChecker \
    --base-url "$BASE_URL" --admin-token "$LEDGERPAY_ADMIN_TOKEN" \
    --from "$START_ISO" --to "$END_ISO" --output-dir "$ARTIFACTS" \
    > "${ARTIFACTS}/check.log" 2>&1 || CHECK_EXIT=$?
else
  CHECK_EXIT=1
fi

SETUP_FILE="${ARTIFACTS}/setup.properties"
LOAD_FILE="${ARTIFACTS}/load.properties"
CHECK_FILE="${ARTIFACTS}/check.properties"

KILL_COUNTS="$(awk '$2=="killed" {if ($3=="gateway") g++; else if ($3=="kafka") k++; else if ($3=="postgres") p++} END {print g+0, k+0, p+0}' "$KILLS_LOG")"
KILL_GW="$(printf '%s' "$KILL_COUNTS" | awk '{print $1}')"
KILL_KAFKA="$(printf '%s' "$KILL_COUNTS" | awk '{print $2}')"
KILL_PG="$(printf '%s' "$KILL_COUNTS" | awk '{print $3}')"
KILL_TOTAL=$(( KILL_GW + KILL_KAFKA + KILL_PG ))

STATUS_ROWS="$(grep '^status_' "$LOAD_FILE" 2>/dev/null | sed 's/^status_//' | awk -F= '{printf "| %s | %s |\n", $1, $2}' || true)"
INVARIANT_ROWS="$(grep '^invariant_' "$CHECK_FILE" 2>/dev/null | sed 's/^invariant_//' | awk -F= '{printf "| %s | %s |\n", $1, $2}' || true)"

FINAL_EXIT=0
if [ "$LOAD_EXIT" -ne 0 ] || [ "$STACK_OK" -ne 1 ] || [ "$CHECK_EXIT" -ne 0 ]; then
  FINAL_EXIT=1
fi

{
  echo "# Chaos run ${TS}"
  echo
  echo "- Run ID: \`${RUN_ID}\`"
  echo "- Start (UTC): ${START_ISO}"
  echo "- End (UTC): ${END_ISO}"
  echo "- Base URL: ${BASE_URL}"
  echo "- Compose project: \`${COMPOSE_PROJECT}\`"
  echo "- Requested payments: ${PAYMENTS}"
  echo "- Worker threads: ${WORKERS}"
  echo "- Payment pacing (ms): ${PACE_MIN_MS}-${PACE_MAX_MS}"
  echo "- Kill interval (ms): ${KILL_MIN_MS}-${KILL_MAX_MS}"
  echo "- Overall result: **$([ "$FINAL_EXIT" -eq 0 ] && echo PASS || echo FAIL)**"
  echo "- Raw artifacts: \`${ARTIFACTS}/\`"
  echo
  echo "## Setup"
  echo
  echo "| Metric | Value |"
  echo "|---|---|"
  echo "| Wallets created | $(prop "$SETUP_FILE" wallets_created) |"
  echo "| Top-ups completed | $(prop "$SETUP_FILE" topups_completed) |"
  echo "| Funding per wallet (minor units) | $(prop "$SETUP_FILE" funding_minor_each) |"
  echo "| Setup HTTP requests | $(prop "$SETUP_FILE" setup_http_requests) |"
  echo
  echo "## Load generator"
  echo
  echo "| Metric | Value |"
  echo "|---|---|"
  echo "| Logical payments requested | $(prop "$LOAD_FILE" logical_payments) |"
  echo "| Logical payments succeeded | $(prop "$LOAD_FILE" logical_payments_succeeded) |"
  echo "| Logical payments failed | $(prop "$LOAD_FILE" logical_payments_failed) |"
  echo "| Payment HTTP requests sent | $(prop "$LOAD_FILE" payment_requests_sent) |"
  echo "| Scheduled duplicate requests | $(prop "$LOAD_FILE" scheduled_duplicates) |"
  echo "| Retry requests | $(prop "$LOAD_FILE" retry_requests) |"
  echo "| Total duplicate/retry requests | $(prop "$LOAD_FILE" duplicate_requests) |"
  echo "| Concurrent duplicate groups | $(prop "$LOAD_FILE" concurrent_duplicate_groups) |"
  echo "| Delayed/reordered duplicate groups | $(prop "$LOAD_FILE" delayed_duplicate_groups) |"
  echo "| Single-attempt groups | $(prop "$LOAD_FILE" single_attempt_groups) |"
  echo "| Replay responses | $(prop "$LOAD_FILE" replay_responses) |"
  echo "| In-progress (409) responses | $(prop "$LOAD_FILE" in_progress_responses) |"
  echo "| Transport errors | $(prop "$LOAD_FILE" transport_errors) |"
  echo "| HTTP 5xx responses | $(prop "$LOAD_FILE" http_5xx_responses) |"
  echo "| Mismatched successful responses | $(prop "$LOAD_FILE" mismatched_successful_responses) |"
  echo "| Invoice lookup requests | $(prop "$LOAD_FILE" invoice_lookup_requests) |"
  echo "| Random seed | $(prop "$LOAD_FILE" random_seed) |"
  echo "| Load duration (seconds) | $(prop "$LOAD_FILE" load_duration_seconds) |"
  echo "| Load process exit code | ${LOAD_EXIT} |"
  echo
  echo "### Payment response breakdown"
  echo
  echo "| Response | Count |"
  echo "|---|---|"
  if [ -n "$STATUS_ROWS" ]; then
    printf '%s\n' "$STATUS_ROWS"
  else
    echo "| _(none recorded)_ | - |"
  fi
  echo
  echo "## Fault injection"
  echo
  echo "- Total SIGKILL events: ${KILL_TOTAL}"
  echo "- Gateway kills: ${KILL_GW}"
  echo "- Kafka kills: ${KILL_KAFKA}"
  echo "- Postgres kills: ${KILL_PG}"
  echo
  echo '```text'
  cat "$KILLS_LOG"
  echo '```'
  echo
  echo "## Invariant checks"
  echo
  echo "- Stack healthy after restore: $([ "$STACK_OK" -eq 1 ] && echo yes || echo no)"
  echo "- \`/admin/invariants\` HTTP status: $(prop "$CHECK_FILE" invariants_http_status)"
  echo "- Invariants passed: $(prop "$CHECK_FILE" invariants_passed) ($(prop "$CHECK_FILE" invariants_checks_passed)/$(prop "$CHECK_FILE" invariants_checks_total) checks)"
  echo "- Invariant checker exit code: ${CHECK_EXIT}"
  echo
  echo "| Invariant | Passed |"
  echo "|---|---|"
  if [ -n "$INVARIANT_ROWS" ]; then
    printf '%s\n' "$INVARIANT_ROWS"
  else
    echo "| _(no invariant results)_ | - |"
  fi
  echo
  echo "## Reconciliation"
  echo
  echo "| Report | HTTP | matched | missing_in_ledger | missing_at_provider | amount_mismatch | duplicate_in_ledger | repaired |"
  echo "|---|---|---|---|---|---|---|---|"
  echo "| repair=true | $(prop "$CHECK_FILE" reconciliation_repair_http_status) | $(prop "$CHECK_FILE" reconciliation_repair_matched) | $(prop "$CHECK_FILE" reconciliation_repair_missing_in_ledger) | $(prop "$CHECK_FILE" reconciliation_repair_missing_at_provider) | $(prop "$CHECK_FILE" reconciliation_repair_amount_mismatch) | $(prop "$CHECK_FILE" reconciliation_repair_duplicate_in_ledger) | $(prop "$CHECK_FILE" reconciliation_repair_repaired) |"
  echo "| repair=false final | $(prop "$CHECK_FILE" reconciliation_final_http_status) | $(prop "$CHECK_FILE" reconciliation_final_matched) | $(prop "$CHECK_FILE" reconciliation_final_missing_in_ledger) | $(prop "$CHECK_FILE" reconciliation_final_missing_at_provider) | $(prop "$CHECK_FILE" reconciliation_final_amount_mismatch) | $(prop "$CHECK_FILE" reconciliation_final_duplicate_in_ledger) | $(prop "$CHECK_FILE" reconciliation_final_repaired) |"
  echo
  echo "- Reconciliation final passed: $(prop "$CHECK_FILE" reconciliation_final_passed)"
  echo "- Overall checker passed: $(prop "$CHECK_FILE" overall_passed)"
  echo "- Checker failures: $(prop "$CHECK_FILE" failures)"
  echo
  echo "## Logs"
  echo
  echo "- Setup log: \`${ARTIFACTS}/setup.log\`"
  echo "- Load log: \`${ARTIFACTS}/load.log\`"
  echo "- Kill/restart log: \`${ARTIFACTS}/kills.log\`"
  echo "- Invariant and reconciliation raw JSON: \`${ARTIFACTS}/invariants.json\`, \`${ARTIFACTS}/reconciliation-repair.json\`, \`${ARTIFACTS}/reconciliation-final.json\`"
} > "$REPORT"

echo "Report written to ${REPORT}"
if [ "$FINAL_EXIT" -ne 0 ]; then
  echo "Chaos run FAILED"
  exit 1
fi
echo "Chaos run PASSED"
