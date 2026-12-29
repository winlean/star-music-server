#!/usr/bin/env bash
set -euo pipefail
case "$GITHUB_EVENT_NAME" in
    push)
        [[ "$GITHUB_REF" == refs/tags/v* || "$GITHUB_REF" == refs/tags/server-v* ]] || exit 1
        version=${GITHUB_REF#refs/tags/}
        ;;
    workflow_dispatch) version=${REQUESTED_VERSION:?} ;;
    *) exit 1 ;;
esac
case "$version" in
    server-v*) version=${version#server-v} ;;
    v*) version=${version#v} ;;
esac
[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-(alpha|beta|rc)(0[1-9]|[1-9][0-9]*))?$ ]] || {
    echo "Invalid version, expected 0.1.5 or 0.1.5-rc01" >&2
    exit 1
}
prerelease=false
if [[ $version == *-* ]]; then prerelease=true; fi
printf 'version=%s\nprerelease=%s\n' "$version" "$prerelease"
