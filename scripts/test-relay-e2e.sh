#!/usr/bin/env bash
# Box-only relay send smoke: one machine runs the pairer and both peers with
# separate identities. SIM-HARN at most; no DEVICE row, no second phone.
set -u

repo="$(cd "$(dirname "$0")/.." && pwd)"
source "$repo/env.sh"
port="${FLIT_RELAY_SMOKE_PORT:-53411}"
stage="$(mktemp -d)"
trap 'kill "$relay" "$receiver" 2>/dev/null || true; rm -rf "$stage"' EXIT

mkdir -p "$stage/recv" "$stage/send" "$stage/homeR" "$stage/homeS"
printf 'relay-crossing-payload\n' > "$stage/send/proof.txt"

FLIT_HARNESS_HOME="$stage/homeR" flit-cli relay --port "$port" > "$stage/relay.log" 2>&1 &
relay=$!
sleep 2
FLIT_HARNESS_HOME="$stage/homeR" flit-cli serve \
  --relay "127.0.0.1:$port" --dir "$stage/recv" > "$stage/recv.log" 2>&1 &
receiver=$!
sleep 3

fp="$(grep -oE '[0-9A-F]{64}' "$stage/recv.log" | head -1)"
if [[ -z "$fp" ]]; then
  echo "FAIL: receiver did not print a fingerprint"
  cat "$stage/recv.log"
  exit 1
fi

FLIT_HARNESS_HOME="$stage/homeS" flit-cli send "$fp" "$stage/send/proof.txt" \
  --relay "127.0.0.1:$port" > "$stage/send.log" 2>&1
rc=$?
tail -3 "$stage/send.log"

if [[ "$rc" -eq 0 ]] && [[ -f "$stage/recv/proof.txt" ]] &&
  cmp -s "$stage/send/proof.txt" "$stage/recv/proof.txt"; then
  echo "PASS: file crossed the relay and landed byte-exact"
  exit 0
fi
echo "FAIL: relay send rc=$rc"
exit 1
