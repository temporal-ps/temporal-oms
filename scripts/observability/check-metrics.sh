#!/usr/bin/env bash
#
# Validates OMS metrics against the label contract in specs/observability/spec.md.
#
#   check-metrics.sh ports                 every local-up.sh port has a scrape target (no stack needed)
#   check-metrics.sh targets <environment> every OMS service is up and labelled (local, k3d, kind)
#   check-metrics.sh parity <environment>  temporal_* metric names match the local environment
#
# targets and parity query the stack's Prometheus API at $OBS_PROMETHEUS_URL
# (default http://localhost:9090). Exits non-zero on the first failing check.

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
TARGETS_FILE="$ROOT_DIR/observability/scrape/oms-local.yaml"
PROMETHEUS_URL="${OBS_PROMETHEUS_URL:-http://localhost:9090}"

LOCAL_SERVICES=(apps-api apps-workers processing-api processing-workers fulfillment-api
  fulfillment-workers fulfillment-python-worker enablements-api enablements-workers)
K8S_SERVICES=(apps-api apps-workers processing-api processing-workers
  fulfillment-workers fulfillment-python-worker enablements-api enablements-workers)
WORKER_SERVICES=(apps-workers processing-workers fulfillment-workers fulfillment-python-worker
  enablements-workers)
CONTRACT_LABELS=(service worker_instance environment)

die() {
  echo "FAIL: $*" >&2
  exit 1
}

usage() {
  sed -n '3,10p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
  exit 2
}

# Prints the result vector of a PromQL instant query as JSON.
query() {
  local response
  response="$(curl -fsS --get "$PROMETHEUS_URL/api/v1/query" --data-urlencode "query=$1")" ||
    die "cannot query Prometheus at $PROMETHEUS_URL"
  jq -c '.data.result' <<<"$response"
}

check_ports() {
  local port missing=0
  local ports
  ports="$(grep -oE -- '--management\.server\.port=[0-9]+' "$ROOT_DIR/scripts/local-up.sh" | cut -d= -f2)"
  ports+=$'\n'"$(grep -oE 'check_port [0-9]+ "python-fulfillment-worker metrics"' "$ROOT_DIR/scripts/local-up.sh" | awk '{print $2}')"
  for port in $ports; do
    if ! grep -q "host.docker.internal:$port'" "$TARGETS_FILE"; then
      echo "missing scrape target for local-up.sh port $port" >&2
      missing=1
    fi
  done
  [[ "$missing" -eq 0 ]] || die "add the ports above to $TARGETS_FILE"
  echo "OK: every local-up.sh port has a scrape target"
}

check_targets() {
  local env="$1" service label count
  local -a services
  case "$env" in
    local) services=("${LOCAL_SERVICES[@]}") ;;
    k3d | kind) services=("${K8S_SERVICES[@]}") ;;
    *) usage ;;
  esac

  for service in "${services[@]}"; do
    count="$(query "count(up{job=\"oms\",environment=\"$env\",service=\"$service\"} == 1)" | jq 'length')"
    [[ "$count" -gt 0 ]] || die "$service has no healthy scrape target for environment=$env"
  done
  echo "OK: every $env service is up"

  for service in "${WORKER_SERVICES[@]}"; do
    count="$(query "count({__name__=~\"temporal_.+\",job=\"oms\",environment=\"$env\",service=\"$service\"})" | jq 'length')"
    [[ "$count" -gt 0 ]] || die "$service has no temporal_* series for environment=$env"
  done
  echo "OK: every $env worker emits temporal_* series"

  for label in "${CONTRACT_LABELS[@]}"; do
    count="$(query "count({job=\"oms\",environment=\"$env\",$label=\"\"})" | jq 'length')"
    [[ "$count" -eq 0 ]] || die "some $env series have no $label label"
  done
  echo "OK: every $env series carries ${CONTRACT_LABELS[*]}"
}

metric_names() {
  query "count by (service, __name__) ({__name__=~\"temporal_.+\",job=\"oms\",environment=\"$1\"})" |
    jq -r '.[].metric | "\(.service) \(.__name__)"' | sort -u
}

check_parity() {
  local env="$1"
  [[ "$env" == k3d || "$env" == kind ]] || usage
  local diff_output
  diff_output="$(diff <(metric_names local) <(metric_names "$env") || true)"
  if [[ -n "$diff_output" ]]; then
    echo "temporal_* metric names differ (< local, > $env):" >&2
    echo "$diff_output" >&2
    die "metric names are not identical between local and $env"
  fi
  echo "OK: temporal_* metric names match between local and $env"
}

main() {
  command -v jq >/dev/null || die "jq is required"
  case "${1:-}" in
    ports) check_ports ;;
    targets) [[ $# -eq 2 ]] || usage; check_targets "$2" ;;
    parity) [[ $# -eq 2 ]] || usage; check_parity "$2" ;;
    *) usage ;;
  esac
}

main "$@"
