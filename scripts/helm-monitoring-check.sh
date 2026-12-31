#!/usr/bin/env bash
# Checks the Helm chart's PodMonitor and alerts: when they are rendered, and with promtool what sets each alert off
# (deploy/helm/tests/alerts.yaml). Needs helm, yq and Docker.
#
# Usage: scripts/helm-monitoring-check.sh
set -euo pipefail
cd "$(dirname "$0")/.."

prometheus=prom/prometheus:v3.17.0
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

fail() { echo "$1"; exit 1; }
chart() {
  helm template ragbox deploy/helm/ragbox --set secrets.security.jwtSecret=ci-jwt-secret-0123456789abcdef0123456789 \
    --set secrets.security.adminPassword=ci-admin-password --set postgresql.auth.password=ci-db-password "$@"
}
# refused <part of the message> <helm arguments>
refused() {
  message=$1; shift
  if chart "$@" > /dev/null 2> "$tmp/error"; then fail "rendered, but should not be: $*"; fi
  grep -q "$message" "$tmp/error" || { cat "$tmp/error"; fail "refused for another reason: $*"; }
}

# Off, a cluster without the Prometheus Operator can install the chart
if chart | grep monitoring.coreos.com; then fail "the default render needs the Prometheus Operator"; fi

port=(--set config.metrics.port=9090 --set monitoring.podMonitor.enabled=true)
rules=(--set monitoring.prometheusRule.enabled=true)
refused 'needs config.metrics.enabled and config.metrics.port' --set monitoring.podMonitor.enabled=true
refused 'needs config.metrics.enabled and config.metrics.port' "${port[@]}" --set config.metrics.enabled=false
refused 'or a selector' "${rules[@]}"

chart "${port[@]}" "${rules[@]}" --set monitoring.podMonitor.labels.release=prom --set monitoring.podMonitor.interval=30s \
  --set monitoring.prometheusRule.labels.release=prom --set monitoring.prometheusRule.maxSourceAgeSeconds=3600 > "$tmp/all.yaml"
yq 'select(.kind == "PodMonitor")' "$tmp/all.yaml" > "$tmp/monitor.yaml"
yq -e '.metadata.labels.release == "prom" and .spec.podMetricsEndpoints[0].port == "metrics" and .spec.podMetricsEndpoints[0].interval == "30s"' \
  "$tmp/monitor.yaml" > /dev/null || { cat "$tmp/monitor.yaml"; fail "unexpected PodMonitor"; }
yq -e 'select(.kind == "PrometheusRule") | .metadata.labels.release == "prom"' "$tmp/all.yaml" > /dev/null || fail "the rules lack the label"

yq 'select(.kind == "PrometheusRule") | .spec' "$tmp/all.yaml" > "$tmp/rules.yaml"
cp deploy/helm/tests/alerts.yaml "$tmp/alerts.yaml"
chmod -R a+rX "$tmp"
promtool() { docker run --rm -v "$tmp:/rules:ro" -w /rules --entrypoint promtool "$prometheus" "$@"; }
promtool check rules --lint=all --lint-fatal rules.yaml
promtool test rules alerts.yaml

# Another scrape configuration, and no alert on stopped sources unless it is set
chart "${rules[@]}" --set 'monitoring.prometheusRule.selector=job="mine"' > "$tmp/own.yaml"
if grep -E 'default/ragbox|RagboxIngestionSourceStopped' "$tmp/own.yaml"; then fail "the selector or the default alerts are wrong"; fi
grep -q 'ragbox_ready{job="mine"} == 0' "$tmp/own.yaml" || fail "the selector is not used"

# The alerts and their documentation name the same ones
yq '.groups[].rules[].alert' "$tmp/rules.yaml" | sort > "$tmp/rendered"
grep -o '^| `Ragbox[A-Za-z]*`' docs/guide/helm-deployment.md | tr -d '|` ' | sort > "$tmp/documented"
diff "$tmp/rendered" "$tmp/documented" || fail "docs/guide/helm-deployment.md lists other alerts"
echo "The PodMonitor and the alerts are as expected"
