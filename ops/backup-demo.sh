#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
export PGPASSFILE="$PWD/pgpass"
backup="backups/fintracker-$(date -u +%F).dump"
mkdir -p backups
exec 8>backups/backup.lock
flock 8
pending=$(mktemp backups/.pending-XXXXXXXX)
trap 'rm -f -- "$pending"' EXIT
/usr/bin/pg_dump -Fc -h 127.0.0.1 -p 15476 -U fintrack_demo -d fintrack_java -f "$pending"
/usr/bin/pg_restore -l "$pending" >/dev/null
mv -f -- "$pending" "$backup"
find backups -maxdepth 1 -type f -name 'fintracker-????-??-??.dump' -mtime +6 -delete
