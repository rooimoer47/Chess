#!/bin/bash
# Bot tournament: starts local chess server(s) the way host-local.sh does
# (docker-compose.local.yml, built from this checkout), has every pair of bots
# play each other, and writes the results to an HTML report.
#
# The servers run as their own compose project (chess-tournament) with a
# throwaway database and game review switched off, so the dev stack's data,
# ports and logs are left alone. They are removed again when the run ends.
#
#   ./tournament.sh                      100 games per pair, all four bots
#   ./tournament.sh --games 10 --bots random,alan
#   ./tournament.sh --instances 2 --parallel 8
#
# Options:
#   --instances N   chess servers to start (default 1)
#   --keep          leave the servers running afterwards
#   --games N       games per pair (default 100)
#   --bots a,b,...  bots to enter (default random,alan,barbara,claude)
#   --parallel N    games played at once, spread over the servers (default 6)
#   --out FILE      report path (default tournament-results/tournament-<time>.html);
#                   the raw results go next to it as .json
# Other options are passed to tournament/tournament.mjs.
set -euo pipefail
cd "$(dirname "$0")"

instances=1
keep=false
out="tournament-results/tournament-$(date +%Y%m%d-%H%M%S).html"
client_args=()
while [ $# -gt 0 ]; do
    case "$1" in
        --instances) instances="$2"; shift 2 ;;
        --keep) keep=true; shift ;;
        --out) out="$2"; shift 2 ;;
        -h|--help) sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) client_args+=("$1"); shift ;;
    esac
done

[ -f .env ] || { echo "No .env file: docker-compose.local.yml needs one (see README)." >&2; exit 1; }

compose=(docker compose -p chess-tournament -f docker-compose.local.yml -f docker-compose.tournament.yml)

cleanup() {
    if $keep; then
        echo "Servers left running; stop them with: ${compose[*]} down -v"
    else
        echo "Stopping the tournament servers..."
        "${compose[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT

echo "Starting $instances chess server(s)..."
"${compose[@]}" up -d --build --scale "chess=$instances" db chess

urls=()
for i in $(seq 1 "$instances"); do
    port=$("${compose[@]}" port --index "$i" chess 8080)
    url="http://${port}"
    printf 'Waiting for %s' "$url"
    for _ in $(seq 1 180); do
        if curl -s -o /dev/null "$url/api/auth/me"; then break; fi
        printf '.'
        sleep 1
    done
    if ! curl -s -o /dev/null "$url/api/auth/me"; then
        echo " not up after 3 minutes. Its log:" >&2
        "${compose[@]}" logs --tail 50 chess >&2
        exit 1
    fi
    echo " up"
    urls+=(--url "$url")
done

node tournament/tournament.mjs "${urls[@]}" --out "$out" "${client_args[@]}"
echo "Open it with: xdg-open $out"
