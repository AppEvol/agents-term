#!/usr/bin/env bash
# Waits with exponential backoff until a newly uploaded GitHub Actions artifact
# appears in the workflow run's artifacts API (guarding downstream steps like
# actions/deploy-pages against brief eventual-consistency propagation lag).
set -euo pipefail

: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"
: "${GITHUB_RUN_ID:?GITHUB_RUN_ID is required}"
: "${ARTIFACT_NAME:?ARTIFACT_NAME is required}"

EXPECTED_ARTIFACT_ID="${EXPECTED_ARTIFACT_ID:-}"
MAX_ATTEMPTS="${MAX_ATTEMPTS:-6}"
INITIAL_DELAY_SECONDS="${INITIAL_DELAY_SECONDS:-1}"
MAX_DELAY_SECONDS="${MAX_DELAY_SECONDS:-16}"

if ! [[ "${MAX_ATTEMPTS}" =~ ^[1-9][0-9]*$ ]]; then
  echo "ERROR: MAX_ATTEMPTS must be a positive integer (got '${MAX_ATTEMPTS}')" >&2
  exit 1
fi
if ! [[ "${INITIAL_DELAY_SECONDS}" =~ ^[0-9]+$ ]] || ! [[ "${MAX_DELAY_SECONDS}" =~ ^[0-9]+$ ]]; then
  echo "ERROR: INITIAL_DELAY_SECONDS and MAX_DELAY_SECONDS must be non-negative integers" >&2
  exit 1
fi

ENDPOINT="repos/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}/artifacts?name=${ARTIFACT_NAME}&per_page=100"
delay="${INITIAL_DELAY_SECONDS}"

for (( attempt = 1; attempt <= MAX_ATTEMPTS; attempt++ )); do
  RESPONSE="$(gh api "${ENDPOINT}" 2>/dev/null || true)"
  MATCHED_ID="$(
    RESPONSE_JSON="${RESPONSE}" \
    ARTIFACT_NAME="${ARTIFACT_NAME}" \
    EXPECTED_ARTIFACT_ID="${EXPECTED_ARTIFACT_ID}" \
    python3 -c '
import json, os

raw = os.environ.get("RESPONSE_JSON", "")
name = os.environ["ARTIFACT_NAME"]
expected_id = os.environ.get("EXPECTED_ARTIFACT_ID", "").strip()
try:
    data = json.loads(raw) if raw else {}
except json.JSONDecodeError:
    data = {}

for item in data.get("artifacts") or []:
    if not isinstance(item, dict):
        continue
    if item.get("name") != name or item.get("expired"):
        continue
    artifact_id = str(item.get("id", ""))
    if expected_id and artifact_id != expected_id:
        continue
    print(artifact_id)
    break
'
  )"

  if [ -n "${MATCHED_ID}" ]; then
    echo "Artifact '${ARTIFACT_NAME}' (id=${MATCHED_ID}) is visible in Actions API (attempt ${attempt}/${MAX_ATTEMPTS})."
    exit 0
  fi

  if [ "${attempt}" -lt "${MAX_ATTEMPTS}" ]; then
    echo "Artifact '${ARTIFACT_NAME}' not yet visible in Actions API (attempt ${attempt}/${MAX_ATTEMPTS}); retrying in ${delay}s..."
    if [ "${delay}" -gt 0 ]; then
      sleep "${delay}"
    fi
    next_delay=$(( delay * 2 ))
    if [ "${next_delay}" -gt "${MAX_DELAY_SECONDS}" ]; then
      delay="${MAX_DELAY_SECONDS}"
    else
      delay="${next_delay}"
    fi
  fi
done

echo "ERROR: Artifact '${ARTIFACT_NAME}'${EXPECTED_ARTIFACT_ID:+ (id=${EXPECTED_ARTIFACT_ID})} was not visible in ${ENDPOINT} after ${MAX_ATTEMPTS} attempts." >&2
exit 1
