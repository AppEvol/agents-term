#!/usr/bin/env bash
# Prints the release <major>.<minor> version from APP_MAJOR_MINOR or the
# `version` setting in the repo-root VERSION file.
set -euo pipefail

if [ -z "${APP_MAJOR_MINOR:-}" ]; then
  exec "$(dirname "$0")/read_version_file.sh" version
fi

if ! [[ "${APP_MAJOR_MINOR}" =~ ^[0-9]+\.[0-9]+$ ]]; then
  echo "ERROR: Invalid APP_MAJOR_MINOR '${APP_MAJOR_MINOR}' (expected <major>.<minor>)" >&2
  exit 1
fi

printf '%s\n' "${APP_MAJOR_MINOR}"
