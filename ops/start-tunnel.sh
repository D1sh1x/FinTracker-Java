#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
source runtime.env
[[ "$FINTRACK_DEMO_ACCESS_KEY" =~ ^[0-9a-f]{48,128}$ ]]
[[ "$FINTRACK_BIND" = 127.0.0.1 ]]
[[ "$FINTRACK_PORT" =~ ^[0-9]{1,5}$ ]]
code=$(curl -sS --max-time 5 -o /dev/null -w '%{http_code}' \
    "http://127.0.0.1:$FINTRACK_PORT/api/v1/profiles")
[[ "$code" = 401 ]]
cloudflared="$HOME/bin/cloudflared"
if [[ -v FINTRACK_CLOUDFLARED ]]; then
    cloudflared="$FINTRACK_CLOUDFLARED"
fi
exec 8>tunnel.lock
flock -n 8 || exit 0
exec "$cloudflared" --no-autoupdate tunnel --protocol http2 --url \
    "http://127.0.0.1:$FINTRACK_PORT"
