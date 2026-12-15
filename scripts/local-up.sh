#!/usr/bin/env bash

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
RUN_DIR="$ROOT_DIR/.workshop/run"
LOG_DIR="$ROOT_DIR/.workshop/logs"
STARTUP_TIMEOUT="${LOCAL_STARTUP_TIMEOUT:-120}"

TEMPORAL_ADDRESS="${TEMPORAL_ADDRESS:-127.0.0.1:7233}"
TEMPORAL_UI_HOST="${TEMPORAL_UI_HOST:-127.0.0.1}"
TEMPORAL_UI_PORT="${TEMPORAL_UI_PORT:-8233}"

UP_SUCCEEDED=0
SCRAPE_TARGETS_FILE=""
STARTED_ANY=0
WITH_WEB=1
WITH_BUILD=1
STARTED_TEMPORAL=0

service_names=(
  temporal-dev
  enablements-api
  fulfillment-api
  processing-api
  apps-api
  apps-workers
  processing-workers
  fulfillment-workers
  enablements-workers
  python-fulfillment-worker
  web
)

usage() {
  cat <<EOF
Usage: ./scripts/local-up.sh [--no-build] [--no-web]

Starts the OMS as local processes. Builds the Java services from the current
source and installs web UI dependencies first, so every run uses the latest
code. If no Temporal server is reachable at \$TEMPORAL_ADDRESS (default
127.0.0.1:7233), starts one with scripts/start-temporal-dev.sh. Starts the web
UI on http://localhost:3000. Stop everything with ./scripts/local-down.sh.

  --no-build  Run the Java jars already in */target and skip the web UI
              dependency install. Fails if any jar is missing.
  --no-web    Do not start the web UI.
EOF
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --no-web) WITH_WEB=0 ;;
      --no-build) WITH_BUILD=0 ;;
      -h|--help) usage; exit 0 ;;
      *) usage >&2; die "Unknown argument: $1" ;;
    esac
    shift
  done
}

die() {
  echo "ERROR: $*" >&2
  exit 1
}

log_tail() {
  local name="$1"
  local log="$LOG_DIR/$name.log"
  if [[ -f "$log" ]]; then
    echo ""
    echo "Last 80 lines from $log:"
    tail -n 80 "$log" || true
  fi
}

fail_service() {
  local name="$1"
  shift
  echo "ERROR: $name failed: $*" >&2
  log_tail "$name"
  exit 1
}

cleanup_on_failure() {
  local status=$?
  if [[ "$status" -ne 0 && "$UP_SUCCEEDED" -eq 0 && "$STARTED_ANY" -eq 1 ]]; then
    echo ""
    echo "local-up failed; stopping services started by this run..."
    "$SCRIPT_DIR/local-down.sh" --quiet || true
  fi
}
trap cleanup_on_failure EXIT

require_command() {
  local command_name="$1"
  command -v "$command_name" >/dev/null 2>&1 || die "Missing required command '$command_name'. Install it before running scripts/local-up.sh."
}

require_file() {
  local file="$1"
  local hint="$2"
  [[ -f "$file" ]] || die "Missing required file: $file
$hint"
}

load_dotenv() {
  if [[ ! -f "$ROOT_DIR/.env.local" && -f "$ROOT_DIR/.env.codespaces" ]]; then
    cp "$ROOT_DIR/.env.codespaces" "$ROOT_DIR/.env.local"
  fi

  if [[ -f "$ROOT_DIR/.env.local" ]]; then
    set -a
    # shellcheck disable=SC1091
    . "$ROOT_DIR/.env.local"
    set +a
  fi
}

configure_local_environment() {
  TEMPORAL_ADDRESS="${TEMPORAL_ADDRESS:-127.0.0.1:7233}"
  TEMPORAL_UI_HOST="${TEMPORAL_UI_HOST:-127.0.0.1}"
  TEMPORAL_UI_PORT="${TEMPORAL_UI_PORT:-8233}"

  export TEMPORAL_ADDRESS
  export TEMPORAL_APPS_ADDRESS="$TEMPORAL_ADDRESS"
  export TEMPORAL_PROCESSING_ADDRESS="$TEMPORAL_ADDRESS"
  export TEMPORAL_FULFILLMENT_ADDRESS="$TEMPORAL_ADDRESS"
  export TEMPORAL_ENABLEMENTS_ADDRESS="$TEMPORAL_ADDRESS"

  export TEMPORAL_APPS_NAMESPACE="${TEMPORAL_APPS_NAMESPACE:-apps}"
  export TEMPORAL_PROCESSING_NAMESPACE="${TEMPORAL_PROCESSING_NAMESPACE:-processing}"
  export TEMPORAL_FULFILLMENT_NAMESPACE="${TEMPORAL_FULFILLMENT_NAMESPACE:-fulfillment}"
  export TEMPORAL_ENABLEMENTS_NAMESPACE="${TEMPORAL_ENABLEMENTS_NAMESPACE:-default}"

  export TEMPORAL_APPS_API_KEY=""
  export TEMPORAL_PROCESSING_API_KEY=""
  export TEMPORAL_FULFILLMENT_API_KEY=""
  export TEMPORAL_ENABLEMENTS_API_KEY=""

  export ENABLEMENTS_API_BASE_URL="${ENABLEMENTS_API_BASE_URL:-http://localhost:8050}"
  export ENVIRONMENT="${ENVIRONMENT:-local}"
  export SPRING_PROFILES_ACTIVE="${SPRING_PROFILES_ACTIVE:-local}"
  # Spans carry deployment.environment=local; metrics get it from the scrape targets file.
  export OTEL_RESOURCE_ATTRIBUTES="${OTEL_RESOURCE_ATTRIBUTES:-deployment.environment=local}"
}

# Registers OMS scrape targets with an observability stack through its drop-in
# directory (specs/observability/spec.md). Harmless when no stack is running.
register_scrape_targets() {
  local dir="${OBS_SCRAPE_TARGETS_DIR:-$HOME/.local/share/observability/scrape-targets.d}"
  mkdir -p "$dir"
  cp "$ROOT_DIR/observability/scrape/oms-local.yaml" "$dir/fde-temporal-oms.yaml"
  SCRAPE_TARGETS_FILE="$dir/fde-temporal-oms.yaml"
}

pid_is_running() {
  local pid="$1"
  [[ -n "$pid" ]] && kill -0 "$pid" >/dev/null 2>&1
}

ensure_no_existing_run() {
  local name pid_file pid
  for name in "${service_names[@]}"; do
    pid_file="$RUN_DIR/$name.pid"
    if [[ -f "$pid_file" ]]; then
      pid="$(cat "$pid_file" 2>/dev/null || true)"
      if pid_is_running "$pid"; then
        die "$name already appears to be running as pid $pid. Run ./scripts/local-down.sh first."
      fi
      rm -f "$pid_file"
    fi
  done
}

port_in_use() {
  local port="$1"
  if command -v lsof >/dev/null 2>&1; then
    lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1
  else
    (echo >"/dev/tcp/127.0.0.1/$port") >/dev/null 2>&1
  fi
}

port_owner() {
  local port="$1"
  if command -v lsof >/dev/null 2>&1; then
    lsof -nP -iTCP:"$port" -sTCP:LISTEN 2>/dev/null | tail -n +2 || true
  else
    echo "Port $port is listening."
  fi
}

check_port() {
  local port="$1"
  local owner="$2"
  if port_in_use "$port"; then
    echo "Port $port needed by $owner is already in use:"
    port_owner "$port"
    return 1
  fi
}

check_required_ports() {
  local failed=0

  check_port 8050 "enablements-api" || failed=1
  check_port 8060 "fulfillment-api" || failed=1
  check_port 8061 "fulfillment-workers" || failed=1
  check_port 8070 "processing-api" || failed=1
  check_port 8071 "processing-workers" || failed=1
  check_port 8080 "apps-api" || failed=1
  check_port 8081 "apps-workers" || failed=1
  check_port 9050 "enablements-api management" || failed=1
  check_port 9052 "enablements-workers management override" || failed=1
  check_port 9071 "fulfillment-api management" || failed=1
  check_port 9072 "fulfillment-workers management" || failed=1
  check_port 9081 "processing-api management" || failed=1
  check_port 9082 "processing-workers management" || failed=1
  check_port 9091 "apps-api management" || failed=1
  check_port 9092 "apps-workers management" || failed=1
  check_port 9074 "python-fulfillment-worker metrics" || failed=1
  if [[ "$WITH_WEB" -eq 1 ]]; then
    check_port 3000 "web UI (use --no-web to skip it)" || failed=1
  fi

  [[ "$failed" -eq 0 ]] || die "One or more required ports are busy. Stop the process above or change the service port before retrying."
}

start_service() {
  local name="$1"
  shift
  local log="$LOG_DIR/$name.log"
  local pid_file="$RUN_DIR/$name.pid"

  echo "Starting $name ..."
  : >"$log"
  (
    cd "$ROOT_DIR"
    exec "$@"
  ) >"$log" 2>&1 &

  local pid=$!
  echo "$pid" >"$pid_file"
  STARTED_ANY=1

  sleep 1
  if ! pid_is_running "$pid"; then
    local status=0
    wait "$pid" || status=$?
    fail_service "$name" "process exited during startup with status $status"
  fi
}

wait_http() {
  local name="$1"
  local url="$2"
  local pid_file="$RUN_DIR/$name.pid"
  local started="$SECONDS"
  local pid

  echo "Waiting for $name at $url ..."
  while (( SECONDS - started < STARTUP_TIMEOUT )); do
    pid="$(cat "$pid_file" 2>/dev/null || true)"
    if ! pid_is_running "$pid"; then
      local status=0
      wait "$pid" || status=$?
      fail_service "$name" "process exited before $url became ready; status $status"
    fi

    if curl -fsS --max-time 2 "$url" >/dev/null 2>&1; then
      echo "  $name ready"
      return 0
    fi
    sleep 2
  done

  fail_service "$name" "timed out after ${STARTUP_TIMEOUT}s waiting for $url"
}

wait_log() {
  local name="$1"
  local pattern="$2"
  local pid_file="$RUN_DIR/$name.pid"
  local log="$LOG_DIR/$name.log"
  local started="$SECONDS"
  local pid

  echo "Waiting for $name startup log ..."
  while (( SECONDS - started < STARTUP_TIMEOUT )); do
    pid="$(cat "$pid_file" 2>/dev/null || true)"
    if ! pid_is_running "$pid"; then
      local status=0
      wait "$pid" || status=$?
      fail_service "$name" "process exited before startup completed; status $status"
    fi

    if grep -E "$pattern" "$log" >/dev/null 2>&1; then
      echo "  $name ready"
      return 0
    fi
    sleep 2
  done

  fail_service "$name" "timed out after ${STARTUP_TIMEOUT}s waiting for log pattern: $pattern"
}

temporal_healthy() {
  temporal --disable-config-file --disable-config-env --address "$TEMPORAL_ADDRESS" \
    operator cluster health --command-timeout 5s >/dev/null 2>&1
}

# Reuses a reachable Temporal server; otherwise starts the dev server on
# TEMPORAL_ADDRESS and records its PID so local-down.sh stops it too.
ensure_temporal() {
  echo "Checking Temporal at $TEMPORAL_ADDRESS ..."
  if temporal_healthy; then
    echo "  Temporal ready (already running; local-down.sh will leave it running)"
    return 0
  fi

  local host="${TEMPORAL_ADDRESS%:*}"
  local port="${TEMPORAL_ADDRESS##*:}"
  [[ "$host" == "127.0.0.1" || "$host" == "localhost" ]] || die "Temporal is not reachable at $TEMPORAL_ADDRESS, and local-up.sh only starts a dev server on localhost."

  local failed=0
  check_port "$port" "temporal dev server" || failed=1
  check_port "$TEMPORAL_UI_PORT" "temporal dev server UI" || failed=1
  [[ "$failed" -eq 0 ]] || die "Temporal is not reachable at $TEMPORAL_ADDRESS, and its ports are busy."

  start_service temporal-dev "$SCRIPT_DIR/start-temporal-dev.sh" \
    --ip "$host" --port "$port" --ui-ip "$TEMPORAL_UI_HOST" --ui-port "$TEMPORAL_UI_PORT"
  STARTED_TEMPORAL=1

  local started="$SECONDS"
  echo "Waiting for temporal-dev at $TEMPORAL_ADDRESS ..."
  while (( SECONDS - started < STARTUP_TIMEOUT )); do
    pid_is_running "$(cat "$RUN_DIR/temporal-dev.pid" 2>/dev/null || true)" \
      || fail_service temporal-dev "process exited before Temporal became healthy"
    if temporal_healthy; then
      echo "  temporal-dev ready"
      return 0
    fi
    sleep 1
  done
  fail_service temporal-dev "timed out after ${STARTUP_TIMEOUT}s waiting for $TEMPORAL_ADDRESS"
}

run_temporal_setup() {
  local log="$LOG_DIR/temporal-setup.log"

  echo "Setting up Temporal namespaces and Nexus endpoints ..."
  if ! SKIP_VERSION_REGISTRATION=0 "$ROOT_DIR/scripts/setup-temporal-namespaces.sh" >"$log" 2>&1; then
    echo "ERROR: Temporal namespace setup failed. Log: $log" >&2
    tail -n 120 "$log" >&2 || true
    exit 1
  fi
}

java_artifacts=(
    "$ROOT_DIR/java/apps/apps-api/target/apps-api-1.0.0-SNAPSHOT.jar"
    "$ROOT_DIR/java/apps/apps-workers/target/apps-workers-1.0.0-SNAPSHOT.jar"
    "$ROOT_DIR/java/processing/processing-api/target/processing-api-1.0.0-SNAPSHOT.jar"
    "$ROOT_DIR/java/processing/processing-workers/target/processing-workers-1.0.0-SNAPSHOT.jar"
    "$ROOT_DIR/java/fulfillment/fulfillment-api/target/fulfillment-api-1.0.0-SNAPSHOT.jar"
    "$ROOT_DIR/java/fulfillment/fulfillment-workers/target/fulfillment-workers-1.0.0-SNAPSHOT.jar"
    "$ROOT_DIR/java/enablements/enablements-api/target/enablements-api-1.0.0-SNAPSHOT.jar"
  "$ROOT_DIR/java/enablements/enablements-workers/target/enablements-workers-1.0.0-SNAPSHOT.jar"
)

# Builds the Java jars from the current source. Tests are skipped; run them with
# `mvn -f java/pom.xml test`.
build_java() {
  local log="$LOG_DIR/build-java.log"

  require_command mvn
  echo "Building Java services from source (log: $log) ..."
  if ! mvn -f "$ROOT_DIR/java/pom.xml" -DskipTests install >"$log" 2>&1; then
    echo "ERROR: Java build failed. Log: $log" >&2
    tail -n 80 "$log" >&2 || true
    exit 1
  fi
  echo "  Java services built"
}

# Runs `npm install` so web/node_modules matches web/package-lock.json.
install_web_dependencies() {
  local log="$LOG_DIR/build-web.log"

  echo "Installing web UI dependencies (log: $log) ..."
  if ! npm install --prefix "$ROOT_DIR/web" >"$log" 2>&1; then
    echo "ERROR: web UI dependency install failed. Log: $log" >&2
    tail -n 80 "$log" >&2 || true
    exit 1
  fi
  echo "  web UI dependencies installed"
}

# Builds by default. With --no-build, uses existing outputs and fails when a jar is missing.
prepare_artifacts() {
  local artifact

  require_file "$ROOT_DIR/python/pyproject.toml" "The Python project is missing from this checkout."

  if [[ "$WITH_BUILD" -eq 1 ]]; then
    build_java
    if [[ "$WITH_WEB" -eq 1 ]]; then
      install_web_dependencies
    fi
  elif [[ "$WITH_WEB" -eq 1 && ! -d "$ROOT_DIR/web/node_modules" ]]; then
    install_web_dependencies
  fi

  for artifact in "${java_artifacts[@]}"; do
    if [[ "$WITH_BUILD" -eq 1 ]]; then
      require_file "$artifact" "Java build completed, but this artifact was not created."
    else
      require_file "$artifact" "Run ./scripts/local-up.sh without --no-build to build it."
    fi
  done
}

print_summary() {
  local temporal_note="started by local-up.sh"
  [[ "$STARTED_TEMPORAL" -eq 1 ]] || temporal_note="already running; not stopped by local-down.sh"

  echo ""
  echo "Local services are up."
  echo ""
  if [[ "$WITH_WEB" -eq 1 ]]; then
    echo "Web UI:             http://localhost:3000   <- start here"
  fi
  cat <<EOF
Temporal UI:        http://$TEMPORAL_UI_HOST:$TEMPORAL_UI_PORT
Temporal:           $TEMPORAL_ADDRESS ($temporal_note)
apps-api:           http://localhost:8080
processing-api:     http://localhost:8070
fulfillment-api:    http://localhost:8060
enablements-api:    http://localhost:8050

Metrics targets:    $SCRAPE_TARGETS_FILE
Traces (OTLP):      ${OTEL_EXPORTER_OTLP_ENDPOINT:-http://localhost:4317}

Logs:               $LOG_DIR
PID files:          $RUN_DIR
Stop everything:    ./scripts/local-down.sh
EOF
}

main() {
  parse_args "$@"
  mkdir -p "$RUN_DIR" "$LOG_DIR"

  load_dotenv
  configure_local_environment

  require_command java
  require_command temporal
  require_command curl
  require_command uv
  if [[ "$WITH_WEB" -eq 1 ]]; then
    require_command node
    require_command npm
  fi

  ensure_no_existing_run
  check_required_ports
  prepare_artifacts

  ensure_temporal
  run_temporal_setup

  start_service enablements-api java -jar "$ROOT_DIR/java/enablements/enablements-api/target/enablements-api-1.0.0-SNAPSHOT.jar" \
    --server.port=8050 \
    --management.server.port=9050
  wait_http enablements-api http://127.0.0.1:9050/actuator/health

  start_service fulfillment-api java -jar "$ROOT_DIR/java/fulfillment/fulfillment-api/target/fulfillment-api-1.0.0-SNAPSHOT.jar" \
    --server.port=8060 \
    --management.server.port=9071
  wait_http fulfillment-api http://127.0.0.1:9071/actuator/health

  start_service processing-api java -jar "$ROOT_DIR/java/processing/processing-api/target/processing-api-1.0.0-SNAPSHOT.jar" \
    --server.port=8070 \
    --management.server.port=9081
  wait_http processing-api http://127.0.0.1:9081/actuator/health

  start_service apps-api java -jar "$ROOT_DIR/java/apps/apps-api/target/apps-api-1.0.0-SNAPSHOT.jar" \
    --server.port=8080 \
    --management.server.port=9091
  wait_http apps-api http://127.0.0.1:9091/actuator/health

  start_service apps-workers env \
    TEMPORAL_DEPLOYMENT_NAME=apps \
    TEMPORAL_WORKER_BUILD_ID=local \
    java -jar "$ROOT_DIR/java/apps/apps-workers/target/apps-workers-1.0.0-SNAPSHOT.jar" \
    --server.port=8081 \
    --management.server.port=9092
  wait_http apps-workers http://127.0.0.1:9092/actuator/health

  start_service processing-workers env \
    TEMPORAL_DEPLOYMENT_NAME=processing \
    TEMPORAL_WORKER_BUILD_ID=local \
    java -jar "$ROOT_DIR/java/processing/processing-workers/target/processing-workers-1.0.0-SNAPSHOT.jar" \
    --server.port=8071 \
    --management.server.port=9082
  wait_http processing-workers http://127.0.0.1:9082/actuator/health

  start_service fulfillment-workers env \
    TEMPORAL_DEPLOYMENT_NAME=fulfillment \
    TEMPORAL_WORKER_BUILD_ID=local \
    java -jar "$ROOT_DIR/java/fulfillment/fulfillment-workers/target/fulfillment-workers-1.0.0-SNAPSHOT.jar" \
    --server.port=8061 \
    --management.server.port=9072
  wait_http fulfillment-workers http://127.0.0.1:9072/actuator/health

  start_service enablements-workers java -jar "$ROOT_DIR/java/enablements/enablements-workers/target/enablements-workers-1.0.0-SNAPSHOT.jar" \
    --server.port=-1 \
    --management.server.port=9052
  wait_log enablements-workers "Started .*WorkerApplication"

  start_service python-fulfillment-worker env \
    PYTHONPATH="$ROOT_DIR/python/generated:$ROOT_DIR/python/generated/pydantic:$ROOT_DIR/python/fulfillment${PYTHONPATH:+:$PYTHONPATH}" \
    TEMPORAL_FULFILLMENT_ADDRESS="$TEMPORAL_ADDRESS" \
    TEMPORAL_FULFILLMENT_NAMESPACE="$TEMPORAL_FULFILLMENT_NAMESPACE" \
    ENABLEMENTS_API_BASE_URL="$ENABLEMENTS_API_BASE_URL" \
    bash -lc 'cd python/fulfillment && exec uv run --project .. python -m src.worker'
  wait_log python-fulfillment-worker "All workers polling"

  if [[ "$WITH_WEB" -eq 1 ]]; then
    start_service web "$SCRIPT_DIR/web-up.sh" --host 127.0.0.1 --port 3000 --strictPort
    wait_http web http://127.0.0.1:3000/
  fi

  register_scrape_targets

  UP_SUCCEEDED=1
  print_summary
}

main "$@"
