#!/usr/bin/env bash
set -euo pipefail

if [[ "$(uname -s)" != Linux || "$(uname -m)" != x86_64 ]]; then
    printf 'This integration fixture requires Linux x86_64.\n' >&2
    exit 1
fi

helper_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
fixture_dir="$helper_root/build/fixtures"
fixture_binary="$fixture_dir/headscale-0.29.8"
fixture_sha='4f55dc066924bdc234a4b300c7330df4fbd89d42ba180176b6335d4a3c19759b'
mkdir -p "$fixture_dir"
# Mark generated artifacts as a nested module, outside go test ./... scans.
printf 'module enderlink.invalid/generated-artifacts\n' > "$helper_root/build/go.mod"
if [[ ! -f "$fixture_binary" ]]; then
    fixture_download="$(mktemp "$fixture_dir/download.XXXXXX")"
    trap 'rm -f -- "$fixture_download"' EXIT
    curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 \
        --connect-timeout 10 --max-time 120 \
        'https://github.com/juanfont/headscale/releases/download/v0.29.8/headscale_0.29.8_linux_amd64' \
        -o "$fixture_download"
    printf '%s  %s\n' "$fixture_sha" "$fixture_download" | sha256sum --check --status
    chmod 755 "$fixture_download"
    mv -- "$fixture_download" "$fixture_binary"
fi
printf '%s  %s\n' "$fixture_sha" "$fixture_binary" | sha256sum --check --status
printf '%s\n' "$fixture_binary"
