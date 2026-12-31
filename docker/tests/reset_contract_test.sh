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

fail() { echo "Reset fixture failed: $*" >&2; exit 1; }

# Build once, refresh the heartbeat on every case, and mutate one file at a time.
valid="$fixture/valid"
mkdir "$valid"
jq '.used = true | .runId = "old-run" | .ended = true' "$dir/world-generation.json" > "$valid/world-generation.json"
jq -n --arg old "$first" '{schemaVersion:2, serverId:"a", requestId:"next-generation",
    requestedAt:"2000-01-01T00:00:00.123456789Z", previousGenerationId:$old,
    previousBootId:"old-boot", previousRunId:"old-run"}' > "$valid/reset.request.json"
cp "$valid/reset.request.json" "$valid/reset.pending.json"
jq -n --arg old "$first" '{protocolVersion:5, generationId:$old, runId:"old-run", modifier:"none", state:"RETIRED"}' > "$valid/modifier.json"
fresh_proof() {
    cp "$valid"/*.json "$dir/"
    jq -n --arg old "$first" '{schemaVersion:2, serverId:"a", protocolVersion:5, installedModifiers:[], state:"resetting",
        playerCount:0, updatedAt:(now | todateiso8601), generationId:$old, bootId:"old-boot",
        worldUsed:true, retiredRunId:"old-run", resettingRequestId:"next-generation"}' > "$dir/status.json"
}
edit_record() {
    jq "$2" "$dir/$1.json" > "$dir/test.tmp"
    mv "$dir/test.tmp" "$dir/$1.json"
}
reject_reset() {
    if reset_is_safe "$data"; then fail "allowed stop for $1"; fi
    if complete_world_reset "$data"; then fail "allowed wipe for $1"; fi
    [ -f "$data/world/sentinel" ] || fail "lost world for $1"
}

while IFS=' ' read -r file change; do
    fresh_proof
    if [ "$file" = pair ]; then
        edit_record reset.request "$change"
        cp "$dir/reset.request.json" "$dir/reset.pending.json"
    else
        edit_record "$file" "$change"
    fi
    reject_reset "$file $change"
done <<'CASES'
pair .schemaVersion=1
pair .serverId="other"
pair .requestId=.previousGenerationId
pair .requestId=" "
pair del(.requestedAt)
pair .requestedAt="bad"
pair del(.previousRunId)
pair .previousRunId=" \t"
pair .previousRunId=null
pair .previousRunId=42
pair .previousRunId="different-run"
pair .previousBootId="different-boot"
pair .previousGenerationId="different-generation"
reset.pending .requestId="stale-request"
reset.pending .previousRunId="stale-run"
reset.pending .previousBootId="different-boot"
reset.pending .requestedAt="1999-01-01T00:00:00Z"
world-generation .schemaVersion=1
world-generation .serverId="other"
world-generation .ended=false
world-generation del(.ended)
world-generation .used=false
world-generation .used="true"
world-generation .generationId="replaced"
world-generation .runId="another-run"
world-generation .runId=null
world-generation del(.runId)
world-generation .completedResetId="unrelated"
modifier .generationId="another-world"
modifier .runId="another-run"
modifier del(.runId)
modifier .protocolVersion=4
status .protocolVersion=4
status del(.protocolVersion)
modifier .modifier="manhunt"
modifier .state="ENDED"
modifier .modifier="unknown"
modifier .transferToken="unexpected"
status .schemaVersion=1
status .serverId="other"
status .playerCount=1
status .playerCount="0"
status del(.playerCount)
status .worldUsed=false
status .resetSupported=false
status .completedResetId="another-world"
status .state="live"
status .state="ready"
status .generationId="another-world"
status .bootId="another-boot"
status del(.resettingRequestId)
status .resettingRequestId="different-request"
status del(.retiredRunId)
status .retiredRunId="different-run"
status .retiredRunId=12
status del(.updatedAt)
status .updatedAt="2000-02-31T12:00:00Z"
status .updatedAt="1999-01-01T00:00:00Z"
status .updatedAt="2999-01-01T00:00:00Z"
CASES

fresh_proof
edit_record status '.installedModifiers=["sharedvitals","deathswap","manhunt"]'
edit_record modifier '.modifier="manhunt"'
reset_is_safe "$data" || fail "matching modifier list"
sed '1s/^{/{"installedModifiers":["deathswap"],/' "$dir/status.json" > "$dir/test.tmp"
mv "$dir/test.tmp" "$dir/status.json"
reject_reset "duplicate modifier list"

for file in reset.pending reset.request modifier status world-generation; do
    fresh_proof
    rm "$dir/$file.json"
    reject_reset "missing $file"
    printf '{broken\n' > "$dir/$file.json"
    reject_reset "malformed $file"
    fresh_proof
    printf '{}\n' >> "$dir/$file.json"
    reject_reset "multiple documents in $file"
done

fresh_proof
sed '1s/^{/{"playerCount":1,/' "$dir/status.json" > "$dir/test.tmp"
mv "$dir/test.tmp" "$dir/status.json"
reject_reset "duplicate occupancy field"
fresh_proof
sed '1s/^{/{"runId":"another-run",/' "$dir/modifier.json" > "$dir/test.tmp"
mv "$dir/test.tmp" "$dir/modifier.json"
reject_reset "duplicate retirement run"

fresh_proof
touch -t 200101010000 "$dir/status.json"
if reset_is_safe "$data"; then fail "stale heartbeat file"; fi
edit_record status '.updatedAt="2001-01-01T00:00:00Z"'
if reset_is_safe "$data"; then fail "stale heartbeat timestamp"; fi

# A leftover request by itself is never permission to delete. Boot must leave
# it in place while a replacement JVM publishes its own identity for rebind.
for condition in missing live occupied stale-pending replaced; do
    fresh_proof
    case "$condition" in
        missing) rm "$dir/status.json" ;;
        live) edit_record status '.state="live"' ;;
        occupied) edit_record status '.playerCount=1' ;;
        stale-pending) edit_record reset.pending '.requestId="stale"' ;;
        replaced) edit_record world-generation '.generationId="different-world"' ;;
    esac
    cp "$dir/world-generation.json" "$fixture/before"
    prepare_world_at_boot "$data" >/dev/null
    cmp "$fixture/before" "$dir/world-generation.json"
    [[ -f "$data/world/sentinel" && -f "$dir/reset.pending.json" && -f "$dir/reset.request.json" \
        && ! -e "$dir/status.json" ]] || fail "boot recovery for $condition"
done
fresh_proof
edit_record status '.bootId="replacement-boot"'
reject_reset "unrebound boot"
edit_record reset.pending '.previousBootId="replacement-boot"'
reject_reset "interrupted rebind"
cp "$dir/reset.pending.json" "$dir/reset.request.json"
reset_is_safe "$data"

# Pin evidence across TERM/wait. Neither disappearing proof nor a coherent
# replacement request can take over a shutdown that started for another reset.
fresh_proof
proof=$(reset_proof "$data" live)
rm "$dir/status.json"
if complete_world_reset "$data" "$proof"; then fail "lost final status"; fi
fresh_proof
edit_record reset.request '.requestId="replacement-request"'
cp "$dir/reset.request.json" "$dir/reset.pending.json"
if reset_is_safe "$data"; then fail "old heartbeat authorized swapped request"; fi
if complete_world_reset "$data" "$proof"; then fail "request swapped during shutdown"; fi
[ -f "$data/world/sentinel" ]

# An advancing heartbeat is harmless at shutdown.
fresh_proof
# Gson writes files without a trailing newline.
printf '%s' "$(cat "$dir/reset.request.json")" > "$dir/reset.request.json"
proof=$(reset_proof "$data" live)
edit_record status '.updatedAt |= sub("Z$";".123456789Z")'
for d in "${world_dirs[@]}"; do mkdir -p "$data/$d"; touch "$data/$d/sentinel"; done
complete_world_reset "$data" "$proof"
for d in "${world_dirs[@]}"; do [ ! -e "$data/$d" ] || fail "left behind $d"; done
[ ! -e "$dir/status.json" ]
[ ! -e "$dir/reset.request.json" ]
cmp "$valid/reset.pending.json" "$dir/reset.pending.json"
cmp "$valid/modifier.json" "$dir/modifier.json"
cmp "$fixture/committed-death.json" "$dir/death-outbox.json"
jq -e '.generationId == "next-generation" and .completedResetId == "next-generation" and .used == false' "$dir/world-generation.json" >/dev/null

# Model a crash after the identity commit, before request consumption. Even
# a newly created world with the completed identity must survive re-entry.
mkdir "$data/world"
touch "$data/world/sentinel"
cp "$valid/reset.request.json" "$dir/reset.request.json"
edit_record reset.pending '.requestId="unrelated"'
reject_reset "completion with a conflicting pending record"
cp "$valid/reset.pending.json" "$dir/reset.pending.json"
prepare_world_at_boot "$data"
[[ -f "$data/world/sentinel" && ! -e "$dir/reset.request.json" && -e "$dir/reset.pending.json" ]]
cp "$valid/reset.request.json" "$dir/reset.request.json"
edit_record world-generation '.used=true'
reject_reset "replayed request on a used generation"

# Run the real boot/watch/TERM/wait path with a bounded shell stub instead
# of a JVM. A coherent request swap during TERM must preserve the old world.
fresh_proof
rm "$dir/status.json"
if (
    SHARED_DIR="$fixture"
    INSTALL_DIR="$fixture/empty-install"
    mkdir "$INSTALL_DIR"
    java() {
        trap 'edit_record reset.request ".requestId=\"swapped-on-term\""
              cp "$dir/reset.request.json" "$dir/reset.pending.json"
              touch "$fixture/stopped"
              exit 0' TERM
        fresh_proof
        for _ in {1..50}; do sleep 0.1; done
        exit 42
    }
    run_server
); then fail "accepted swapped request in runtime watcher"; fi
[[ -f "$fixture/stopped" && -f "$data/world/sentinel" && -f "$dir/reset.request.json" ]]
prepare_world_at_boot "$data" >/dev/null
[[ -f "$data/world/sentinel" && -f "$dir/reset.request.json" ]] || fail "swapped request survived restart"
cmp "$valid/world-generation.json" "$dir/world-generation.json"

# Stop before the next directory if the durable identity changes under us.
fresh_proof
mkdir "$data/world_nether"
touch "$data/world_nether/keep"
if (
    rm() {
        command rm "$@" || return 1
        if [ "${3:-}" = "$data/world" ]; then
            edit_record world-generation '.generationId="replaced-mid-wipe"'
        fi
    }
    complete_world_reset "$data"
); then fail "committed after world identity changed"; fi
[[ ! -e "$data/world" && -f "$data/world_nether/keep" && -f "$dir/reset.request.json" ]]
jq -e '.generationId == "replaced-mid-wipe" and .used == true' "$dir/world-generation.json" >/dev/null

# Fail the commit after deletion. Keep all proof for a stopped retry, including
# a valid final status that has naturally aged past the live heartbeat window.
fresh_proof
mkdir "$data/world"
edit_record status '.updatedAt="2001-01-01T00:00:00.123Z"'
if (mv() { return 1; }; complete_world_reset "$data"); then fail "ignored failed generation commit"; fi
[[ ! -e "$data/world" && -f "$dir/status.json" && -f "$dir/reset.request.json" ]]
cmp "$valid/world-generation.json" "$dir/world-generation.json"
prepare_world_at_boot "$data"
[[ ! -e "$dir/reset.request.json" && ! -e "$dir/status.json" && -e "$dir/reset.pending.json" ]]
jq -e '.completedResetId == "next-generation" and .used == false' "$dir/world-generation.json" >/dev/null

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
