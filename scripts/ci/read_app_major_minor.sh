#!/usr/bin/env bash
# Prints the release <major>.<minor> version from APP_MAJOR_MINOR or repo-root VERSION.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
VERSION_FILE="${VERSION_FILE:-${REPO_ROOT}/VERSION}"

if [ -n "${APP_MAJOR_MINOR:-}" ]; then
  VALUE="${APP_MAJOR_MINOR}"
elif [ -f "${VERSION_FILE}" ]; then
  VALUE="$(tr -d '[:space:]' < "${VERSION_FILE}")"
else
  echo "ERROR: APP_MAJOR_MINOR is unset and ${VERSION_FILE} was not found" >&2
  exit 1
fi

if ! [[ "${VALUE}" =~ ^[0-9]+\.[0-9]+$ ]]; then
  echo "ERROR: Invalid APP_MAJOR_MINOR '${VALUE}' (expected <major>.<minor>)" >&2
  exit 1
fi

printf '%s\n' "${VALUE}"
