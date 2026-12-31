#!/usr/bin/env bash
# Exercises the actual executor functions using disposable directories only.
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
source "$repo/docker/entrypoint.sh"
fixture=$(mktemp -d "${TMPDIR:-/tmp}/linked-hardcore-reset-test.XXXXXX")
trap 'rm -rf "$fixture"' EXIT
SERVER_ID=a
data="$fixture/server-a"
mkdir -p "$data/config/linkedhardcore"
dir="$data/config/linkedhardcore"
initialize_world_identity "$data"
jq -e '.used == false and .schemaVersion == 2' "$dir/world-generation.json" >/dev/null
first=$(jq -r '.generationId' "$dir/world-generation.json")
mkdir -p "$data/world"
printf 'old world sentinel\n' > "$data/world/sentinel"
jq -n --arg generation "$first" '{schemaVersion:1, protocolVersion:3, serverId:"a",
    deaths:[{playerUuid:"12345678-1234-5678-9abc-def012345678", generationId:$generation}]}' > "$dir/death-outbox.json"
cp "$dir/death-outbox.json" "$fixture/committed-death.json"
initialize_world_identity "$data"
[ "$(jq -r '.generationId' "$dir/world-generation.json")" = "$first" ]
[ -f "$data/world/sentinel" ]
cmp "$fixture/committed-death.json" "$dir/death-outbox.json"

printf 'pause-when-empty-seconds=60\nlevel-seed=\n' > "$data/server.properties"
ensure_server_properties "$data"
[ "$(grep -c '^pause-when-empty-seconds=0$' "$data/server.properties")" = 1 ]
ensure_server_properties "$data"
[ "$(grep -c '^pause-when-empty-seconds=0$' "$data/server.properties")" = 1 ]

jq -n --arg old "$first" '{schemaVersion:2, serverId:"a", requestId:"next-generation",
    completedRunId:"run-a", previousGenerationId:$old, previousBootId:"old-boot"}' > "$dir/reset.request.json"
cp "$dir/reset.request.json" "$dir/reset.pending.json"
jq -n --arg old "$first" --arg now "$(date -u +%Y-%m-%dT%H:%M:%SZ)" '{schemaVersion:2,
    serverId:"a", state:"resetting", acknowledgedRunId:"run-a", acknowledgedResetId:"next-generation", playerCount:1, updatedAt:$now, generationId:$old, bootId:"old-boot"}' > "$dir/status.json"
if reset_is_safe "$data"; then echo 'occupied world accepted for reset' >&2; exit 1; fi
jq '.playerCount=0 | .bootId="different-boot"' "$dir/status.json" > "$dir/test.tmp"
mv "$dir/test.tmp" "$dir/status.json"
if reset_is_safe "$data"; then echo 'wrong boot accepted for reset' >&2; exit 1; fi
jq '.bootId="old-boot" | .updatedAt="2000-01-01T00:00:00Z"' "$dir/status.json" > "$dir/test.tmp"
mv "$dir/test.tmp" "$dir/status.json"
if reset_is_safe "$data"; then echo 'stale heartbeat accepted for reset' >&2; exit 1; fi
jq --arg now "$(date -u +%Y-%m-%dT%H:%M:%SZ)" '.updatedAt=$now' "$dir/status.json" > "$dir/test.tmp"
mv "$dir/test.tmp" "$dir/status.json"
cp "$dir/status.json" "$fixture/current.json"
for invalid in 2099-01-01T00:00:00Z bogus; do
    jq --arg t "$invalid" '.updatedAt=$t' "$fixture/current.json" > "$dir/status.json"
    if reset_is_safe "$data"; then exit 1; fi
done
cat "$fixture/current.json" "$fixture/current.json" > "$dir/status.json"
if reset_is_safe "$data"; then exit 1; fi
cp "$fixture/current.json" "$dir/status.json"
authorization=$(reset_is_safe "$data")
# A stale request must never wipe another generation, even with a previously valid heartbeat.
cp "$dir/world-generation.json" "$fixture/world.json"
jq '.generationId="other"' "$fixture/world.json" > "$dir/world-generation.json"
if complete_world_reset "$data" "$authorization"; then exit 1; fi
[ -f "$data/world/sentinel" ]
cp "$fixture/world.json" "$dir/world-generation.json"
cp "$dir/status.json" "$fixture/ack.json"
jq '.acknowledgedRunId="wrong"' "$fixture/ack.json" > "$dir/status.json"
if complete_world_reset "$data" "$authorization"; then exit 1; fi
[ -f "$data/world/sentinel" ]
cp "$fixture/ack.json" "$dir/status.json"
if complete_world_reset "$data"; then exit 1; fi
[ -f "$data/world/sentinel" ]
complete_world_reset "$data" "$authorization"
[ ! -e "$data/world/sentinel" ]
[ ! -e "$dir/status.json" ]
[ ! -e "$dir/reset.request.json" ]
[ -e "$dir/reset.pending.json" ]
# Even an unacknowledged old-world report survives replacement for quarantine.
cmp "$fixture/committed-death.json" "$dir/death-outbox.json"
jq -e '.generationId == "next-generation" and .completedResetId == "next-generation" and .used == false' "$dir/world-generation.json" >/dev/null

# Legacy existing worlds must remain resumable through an ordinary boot.
data="$fixture/legacy"
mkdir -p "$data/world"
printf 'keep this world\n' > "$data/world/sentinel"
initialize_world_identity "$data"
jq -e '.used == true' "$data/config/linkedhardcore/world-generation.json" >/dev/null
[ -f "$data/world/sentinel" ]
dir="$data/config/linkedhardcore"
for invalid in five -1 1.5 2147483648 ""; do
    if TRANSFER_COUNTDOWN_SECONDS="$invalid" ensure_mod_config "$fixture/fresh"; then exit 1; fi
    [ ! -e "$fixture/fresh/config/linkedhardcore/config.json" ]
    ensure_mod_config "$data"
    cp "$dir/config.json" "$fixture/old-config"
    if TRANSFER_COUNTDOWN_SECONDS="$invalid" ensure_mod_config "$data"; then exit 1; fi
    cmp "$dir/config.json" "$fixture/old-config"
done
printf '{broken' > "$dir/config.json"
if ensure_mod_config "$data"; then exit 1; fi
[ "$(cat "$dir/config.json")" = '{broken' ]
for id in a b; do
    bash "$repo/scripts/provision_backend.sh" fresh "$fixture/$id" "$id"
    backend="$fixture/$id/config/linkedhardcore"
    jq -e --arg id "$id" '.serverId==$id and .used==false' "$backend/world-generation.json"
    cp "$backend/world-generation.json" "$fixture/first"
    SERVER_ID="$id" initialize_world_identity "$fixture/$id"
    cmp "$fixture/first" "$backend/world-generation.json"
    if bash "$repo/scripts/provision_backend.sh" fresh "$fixture/$id" "$id"; then exit 1; fi
done
if SERVER_ID=change-me initialize_world_identity "$fixture/invalid"; then exit 1; fi
[ ! -e "$fixture/invalid/config/linkedhardcore/world-generation.json" ]
mkdir -p "$fixture/existing/world"
bash "$repo/scripts/provision_backend.sh" used "$fixture/existing" a
existing="$fixture/existing/config/linkedhardcore/world-generation.json"
jq -e '.used==true' "$existing"
generation=$(jq -r '.generationId' "$existing")
jq '.serverId="change-me"' "$existing" > "$fixture/placeholder"
mv "$fixture/placeholder" "$existing"
bash "$repo/scripts/provision_backend.sh" used "$fixture/existing" a
jq -e --arg generation "$generation" '.used==true and .serverId=="a" and .generationId==$generation' "$existing"
printf 'Reset executor fixture tests passed.\n'
