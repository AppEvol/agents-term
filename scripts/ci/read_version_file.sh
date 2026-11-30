#!/usr/bin/env bash
# Prints one <major>.<minor> setting from the repo-root VERSION file.
# Usage: read_version_file.sh version|official_release
set -euo pipefail

KEY="${1:?usage: read_version_file.sh version|official_release}"
REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
VERSION_FILE="${VERSION_FILE:-${REPO_ROOT}/VERSION}"

case "${KEY}" in
  version | official_release) ;;
  *)
    echo "ERROR: Unknown VERSION key '${KEY}' (expected version or official_release)" >&2
    exit 1
    ;;
esac

if [ ! -f "${VERSION_FILE}" ]; then
  echo "ERROR: ${VERSION_FILE} was not found" >&2
  exit 1
fi

VALUES="$(sed -n "s/^[[:space:]]*${KEY}[[:space:]]*=\(.*\)\$/\1/p" "${VERSION_FILE}" | tr -d '[:blank:]\r')"
if [ -z "${VALUES}" ]; then
  echo "ERROR: ${VERSION_FILE} has no '${KEY}=<major>.<minor>' line" >&2
  exit 1
fi
if [ "$(printf '%s\n' "${VALUES}" | wc -l)" -ne 1 ]; then
  echo "ERROR: ${VERSION_FILE} sets '${KEY}' more than once" >&2
  exit 1
fi
if ! [[ "${VALUES}" =~ ^[0-9]+\.[0-9]+$ ]]; then
  echo "ERROR: Invalid ${KEY} '${VALUES}' in ${VERSION_FILE} (expected <major>.<minor>)" >&2
  exit 1
fi

printf '%s\n' "${VALUES}"
