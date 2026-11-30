#!/usr/bin/env bash
# Prints `true` when builds of the current version get the official non-debug
# release APK, that is when `official_release` equals `version` in the
# repo-root VERSION file, and `false` otherwise. OFFICIAL_RELEASE and
# APP_MAJOR_MINOR override the file. Fails when official_release is ahead of
# version.
set -euo pipefail

SCRIPT_DIR="$(dirname "$0")"
APP_MAJOR_MINOR="$("${SCRIPT_DIR}/read_app_major_minor.sh")"

if [ -n "${OFFICIAL_RELEASE:-}" ]; then
  if ! [[ "${OFFICIAL_RELEASE}" =~ ^[0-9]+\.[0-9]+$ ]]; then
    echo "ERROR: Invalid OFFICIAL_RELEASE '${OFFICIAL_RELEASE}' (expected <major>.<minor>)" >&2
    exit 1
  fi
else
  OFFICIAL_RELEASE="$("${SCRIPT_DIR}/read_version_file.sh" official_release)"
fi

# 10# keeps a leading zero from being read as octal.
VERSION_MAJOR=$((10#${APP_MAJOR_MINOR%%.*}))
VERSION_MINOR=$((10#${APP_MAJOR_MINOR##*.}))
OFFICIAL_MAJOR=$((10#${OFFICIAL_RELEASE%%.*}))
OFFICIAL_MINOR=$((10#${OFFICIAL_RELEASE##*.}))

if [ "${OFFICIAL_MAJOR}" -gt "${VERSION_MAJOR}" ] ||
  { [ "${OFFICIAL_MAJOR}" -eq "${VERSION_MAJOR}" ] && [ "${OFFICIAL_MINOR}" -gt "${VERSION_MINOR}" ]; }; then
  echo "ERROR: official_release ${OFFICIAL_RELEASE} is ahead of version ${APP_MAJOR_MINOR}" >&2
  exit 1
fi

if [ "${OFFICIAL_MAJOR}" -eq "${VERSION_MAJOR}" ] && [ "${OFFICIAL_MINOR}" -eq "${VERSION_MINOR}" ]; then
  echo true
else
  echo false
fi
