#!/usr/bin/env bash
# A per-user, loopback-only SSH forward. Requires access to the application host.
set -euo pipefail
host=${1:?请提供 SSH 主机别名}
[[ "$host" =~ ^[a-zA-Z0-9_][a-zA-Z0-9_@.-]*$ ]] || exit 2
umask 077
state="$HOME/.ssh/aspen-edit"
mkdir -p "$state"
socket="$state/pi-$host-43219"
if [[ "${2:-}" == "--stop" ]]; then
  ssh -S "$socket" -O exit "$host"
  exit
fi
if ! ssh -S "$socket" -O check "$host" >/dev/null 2>&1; then
  ssh -S "$socket" -M -fNT -o ExitOnForwardFailure=yes -o ServerAliveInterval=30 \
    -o ServerAliveCountMax=3 -L 127.0.0.1:43219:127.0.0.1:3218 "$host"
fi
url='http://127.0.0.1:43219/'
curl --noproxy '*' --max-time 8 --fail --silent "${url}api/health" |
  python3 -c 'import json, sys
features=json.load(sys.stdin)["features"]
if not features.get("ai_edit_online"):
    sys.exit("服务器未启用 Pi，请检查服务配置。")
print("Pi +", features["ai_edit_pi_model"])'
echo "$url"
if [[ "${2:-}" != "--no-open" ]]; then
  if [[ "$(uname)" == Darwin ]]; then open "$url"
  elif command -v xdg-open >/dev/null; then xdg-open "$url"; fi
fi
