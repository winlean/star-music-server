#!/usr/bin/env bash
# This is the only place that maps a GitHub event to deployment intent.
set -euo pipefail
mode=build
case "$GITHUB_EVENT_NAME" in
    push)
        [[ "$GITHUB_REF" == refs/tags/v* || "$GITHUB_REF" == refs/tags/server-v* ]] || exit 1
        version=${GITHUB_REF#refs/tags/}
        mode=deploy
        ;;
    workflow_dispatch)
        version=${REQUESTED_VERSION:?}
        if [[ ${REQUEST_DEPLOY:-false} == true ]]; then
            [[ ${CHECK_HOSTS:-false} != true ]] || { echo "Select either check or deploy." >&2; exit 1; }
            mode=deploy
        elif [[ ${CHECK_HOSTS:-false} == true ]]; then
            mode=check
        fi
        if [[ $mode != build && "$GITHUB_REF" != refs/heads/main ]]; then
            echo "Run production checks and deployments from main." >&2
            exit 1
        fi
        ;;
    *) exit 1 ;;
esac
version=${version#server-v}
version=${version#v}
[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-(alpha|beta|rc)(0[1-9]|[1-9][0-9]*))?$ ]] || {
    echo "Invalid version, expected 0.1.5 or 0.1.5-rc01" >&2
    exit 1
}
if [[ $version == *-* && $mode == deploy ]]; then
    echo "Prerelease builds never deploy." >&2
    mode=build
fi
printf 'version=%s\nmode=%s\n' "$version" "$mode"
