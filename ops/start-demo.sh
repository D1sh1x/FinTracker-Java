#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
root=$PWD
set -a
source runtime.env
set +a
exec 8>start.lock
flock -n 8 || exit 0
pg="$root/pg-bin/usr/lib/postgresql/16/bin/pg_ctl"
if ! "$pg" -D "$root/pg-data" status >/dev/null; then
    "$pg" -D "$root/pg-data" -l "$root/postgres.log" -w start
fi
if [ -x "$root/ocr/usr/bin/tesseract" ]; then
    export FINTRACK_TESSERACT="$root/ocr/usr/bin/tesseract"
    export TESSDATA_PREFIX="$root/ocr/usr/share/tesseract-ocr/5/tessdata"
    export LD_LIBRARY_PATH="$root/ocr/usr/lib/x86_64-linux-gnu"
fi
nohup flock -n "$root/app.lock" "$root/java/bin/java" -Xms64m -Xmx384m \
    -jar "$root/fintracker.jar" </dev/null >>"$root/application.log" 2>&1 8>&- &
