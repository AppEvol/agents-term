#!/usr/bin/env bash
# Stage the unified GitHub Pages bundle:
#   /       -> Allure 3 test report dashboard (from ALLURE_REPORT_DIR)
#   /view/  -> Static HTML artifact viewer (from VIEWER_DIR/index.html)
set -euo pipefail

ALLURE_REPORT_DIR="${ALLURE_REPORT_DIR:-allure-report}"
VIEWER_DIR="${VIEWER_DIR:-viewer}"
BENCHMARK_RESULTS_DIR="${BENCHMARK_RESULTS_DIR:-}"
PAGES_OUT_DIR="${PAGES_OUT_DIR:-pages-site}"

if [ ! -f "${ALLURE_REPORT_DIR}/index.html" ]; then
  echo "ERROR: Allure report index not found at ${ALLURE_REPORT_DIR}/index.html" >&2
  exit 1
fi

if [ ! -f "${VIEWER_DIR}/index.html" ]; then
  echo "ERROR: HTML artifact viewer not found at ${VIEWER_DIR}/index.html" >&2
  exit 1
fi

rm -rf "${PAGES_OUT_DIR}"
mkdir -p "${PAGES_OUT_DIR}"

cp -R "${ALLURE_REPORT_DIR}/." "${PAGES_OUT_DIR}/"

rm -rf "${PAGES_OUT_DIR}/view"
mkdir -p "${PAGES_OUT_DIR}/view"
cp "${VIEWER_DIR}/index.html" "${PAGES_OUT_DIR}/view/index.html"

if [ -n "${BENCHMARK_RESULTS_DIR}" ] && [ -f "${BENCHMARK_RESULTS_DIR}/benchmarks.json" ]; then
  cp "${BENCHMARK_RESULTS_DIR}/benchmarks.json" "${PAGES_OUT_DIR}/benchmarks.json"
  if [ -f "${BENCHMARK_RESULTS_DIR}/benchmark-history.jsonl" ]; then
    cp "${BENCHMARK_RESULTS_DIR}/benchmark-history.jsonl" "${PAGES_OUT_DIR}/benchmark-history.jsonl"
  fi
  if [ -f "${BENCHMARK_RESULTS_DIR}/benchmarks.html" ]; then
    cp "${BENCHMARK_RESULTS_DIR}/benchmarks.html" "${PAGES_OUT_DIR}/benchmarks.html"
  fi
  if [ -f "${BENCHMARK_RESULTS_DIR}/benchmarks.svg" ]; then
    mkdir -p "${PAGES_OUT_DIR}/badges"
    cp "${BENCHMARK_RESULTS_DIR}/benchmarks.svg" "${PAGES_OUT_DIR}/badges/benchmarks.svg"
  fi
fi

touch "${PAGES_OUT_DIR}/.nojekyll"

if [ ! -s "${PAGES_OUT_DIR}/index.html" ] || [ ! -s "${PAGES_OUT_DIR}/view/index.html" ]; then
  echo "ERROR: Staged GitHub Pages bundle is incomplete under ${PAGES_OUT_DIR}" >&2
  exit 1
fi

echo "Staged GitHub Pages bundle in ${PAGES_OUT_DIR} (/ -> Allure 3, /view/ -> HTML artifact viewer)."
