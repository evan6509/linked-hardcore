#!/usr/bin/env bash
#
# Linked Hardcore container entrypoint.
#
# MODE=proxy  -> run the Velocity proxy (controller). Templates velocity.toml +
#                the plugin config, installs the plugin jar, then execs Velocity.
# MODE=server -> run a Fabric backend. Templates the mod's config.json and
#                server.properties, injects the forwarding secret via env, then
#                runs the server while watching for reset.request.json. On a reset
#                request the server JVM is stopped cleanly, the world is wiped, and
#                the entrypoint exits so the container orchestrator (docker
#                restart: unless-stopped) brings the container back fresh. This is
#                Sisyphus-in-a-container and keeps the bare-metal reset contract
#                (docs/RESET_CONTRACT.md) intact for external agents.
#
# The shared volume is mounted at /lh; each backend owns /lh/server-<SERVER_ID>.
set -euo pipefail

log() { printf '[linkedhardcore] %s\n' "$*"; }

# ---- environment (with sane defaults) ----
MODE="${MODE:-server}"
SERVER_ID="${SERVER_ID:-a}"
FORWARDING_SECRET="${FORWARDING_SECRET:-linkedhardcore-dev-secret-change-me}"
MC_MEMORY="${MC_MEMORY:-3G}"
TRANSFER_COUNTDOWN_SECONDS="${TRANSFER_COUNTDOWN_SECONDS-5}"
VELOCITY_PORT="${VELOCITY_PORT:-25577}"

INSTALL_DIR="${INSTALL_DIR:-/opt/linkedhardcore/server}"
PROXY_INSTALL_DIR="${PROXY_INSTALL_DIR:-/opt/linkedhardcore/proxy}"
PLUGIN_JAR="${PLUGIN_JAR:-/opt/linkedhardcore/velocity-plugin-0.1.0.jar}"
SHARED_DIR="${SHARED_DIR:-/lh}"
PROXY_DIR="${PROXY_DIR:-$SHARED_DIR/proxy}"

# ---------------------------------------------------------------------------
# server mode
# ---------------------------------------------------------------------------

# Directories listed in docs/RESET_CONTRACT.md that a wipe must remove.
world_dirs=(world world_nether world_the_end playerdata stats advancements)

# Proof files are flat except for the installed modifier list. A normal jq object parse silently keeps
# the last duplicate key (e.g. playerCount 1 followed by 0). Read the field
# events before jq merges them, excluding only the final end-of-object event.
reset_record() {
    [ -f "$1" ] && [ ! -L "$1" ] || return 1
    jq -cen --stream '
        [inputs] | select((.[-1] | length) == 1)
        | reduce .[:-1][] as $entry ({};
            $entry[0][0] as $key
            | if $key == "installedModifiers" and ($entry[0] | length) == 2 then
                if ($entry | length) == 1 then .
                elif (($entry[0][1] == 0 and (has($key) | not))
                    or ($entry[0][1] > 0 and $entry[0][1] == (.[$key] | length)))
                    and ($entry[1] == "manhunt" or $entry[1] == "sharedvitals" or $entry[1] == "deathswap")
                then .[$key] += [$entry[1]]
                else error("invalid or duplicate modifier list") end
              elif ($entry | length) != 2 or ($entry[0] | length) != 1
                or ($key | type) != "string" or has($key)
              then error("invalid or duplicate field")
              else .[$key] = $entry[1] end)
    ' "$1" 2>/dev/null
}

# Return the evidence we verified, so a different valid request cannot take
# over while the JVM stops. Only the heartbeat time may advance during stop.
# "completed" authorizes leftover request cleanup only, never a wipe.
reset_proof() {
    local dir="$1/config/linkedhardcore" phase="$2" expected="${3:-null}"
    local request pending world status=null modifier=null modified=0
    request=$(reset_record "$dir/reset.request.json") || return 1
    pending=$(reset_record "$dir/reset.pending.json") || return 1
    world=$(reset_record "$dir/world-generation.json") || return 1
    case "$phase" in
        live|stopped)
            modifier=$(reset_record "$dir/modifier.json") || return 1
            if [ "$phase" = live ]; then
                # GNU stat in the image, BSD stat for disposable macOS fixtures.
                modified=$(stat -c %Y "$dir/status.json" 2>/dev/null || stat -f %m "$dir/status.json" 2>/dev/null) || return 1
            fi
            status=$(reset_record "$dir/status.json") || return 1
            ;;
        completed) ;;
        *) return 1 ;;
    esac
    jq -cen --arg id "$SERVER_ID" --arg phase "$phase" --argjson expected "$expected" \
        --argjson modified "$modified" --argjson r "$request" --argjson pending "$pending" \
        --argjson w "$world" --argjson s "$status" --argjson m "$modifier" '
        def nonblank: type == "string" and test("\\S");
        def backend: .schemaVersion == 2 and .serverId == $id;
        def agrees($key; $value): (has($key) | not) or .[$key] == $value;
        # Java Instant emits UTC with optional fractional seconds. Reject
        # invalid calendar dates even on platforms where strptime rolls over.
        def instant:
            capture("^(?<whole>[0-9T:-]+)(?:\\.(?<frac>[0-9]{1,9}))?Z\\z")
            | (.whole + "Z") as $utc
            | ($utc | fromdateiso8601) as $seconds
            | select(($seconds | todateiso8601) == $utc)
            | $seconds + (("0." + (.frac // "0")) | tonumber);
        select($r == $pending and ($r | backend) and ($w | backend)
            and ([$id, $r.requestId, $r.previousGenerationId, $r.previousBootId, $r.previousRunId] | all(nonblank))
            and $r.requestId != $r.previousGenerationId
            and ($expected == null or $expected.request == $r))
        | ($r.requestedAt | instant) as $requested
        | select($requested <= now + 5)
        | if $phase == "completed" then
            select($w.generationId == $r.requestId and $w.completedResetId == $r.requestId
                and $w.used == false and ($w | agrees("ended"; false)))
            | {request: $r}
          else
            select($w.generationId == $r.previousGenerationId and $w.used == true
                and $w.ended == true and $w.runId == $r.previousRunId and ($w | agrees("completedResetId"; $w.generationId))
                and $m.generationId == $w.generationId and $m.runId == $r.previousRunId
                and $m.protocolVersion == 5 and $s.protocolVersion == 5
                and ($m.modifier == "none" or
                    (($m.modifier == "manhunt" or $m.modifier == "sharedvitals" or $m.modifier == "deathswap")
                    and ($s.installedModifiers | type == "array" and index($m.modifier) != null)))
                and $m.state == "RETIRED" and ($m | has("transferToken") | not)
                and ($s | backend) and $s.state == "resetting" and $s.playerCount == 0
                and ($s | agrees("resetSupported"; true))
                and $s.worldUsed == true and $s.completedResetId == $w.completedResetId
                and $s.generationId == $w.generationId and $s.bootId == $r.previousBootId
                and $s.retiredRunId == $r.previousRunId and $s.resettingRequestId == $r.requestId)
            | ($s.updatedAt | instant) as $updated
            | select($updated >= $requested and $updated <= now + 5
                and ($phase != "live" or ($updated > now - 5 and $modified > now - 5 and $modified <= now + 5)))
            | {request: $r, world: $w, modifier: $m, status: ($s | del(.updatedAt)), updated: $updated}
            | select($expected == null or (.updated >= $expected.updated and del(.updated) == ($expected | del(.updated))))
          end
    ' 2>/dev/null
}

reset_is_safe() {
    reset_proof "$1" live >/dev/null
}

stopped_reset_proof() {
    reset_proof "$1" completed || reset_proof "$1" stopped
}

wipe_world() {
    local data_dir="$1" proof="$2" d
    for d in "${world_dirs[@]}"; do
        if [ -e "$data_dir/$d" ]; then
            reset_proof "$data_dir" stopped "$proof" >/dev/null || return 1
            rm -rf -- "$data_dir/$d" || return 1
            log "wiped $data_dir/$d"
        fi
    done
}

# Only with the JVM stopped. Keep the pending expectation until the proxy
# observes this exact generation in the new JVM's heartbeat. Propagate every
# error explicitly, including when called from an if/|| guard.
complete_world_reset() {
    local data_dir="$1" proof="${2:-}" temporary
    local dir="$data_dir/config/linkedhardcore"
    if [ -z "$proof" ]; then
        proof=$(stopped_reset_proof "$data_dir") || return 1
    fi
    if jq -e 'has("status")' <<<"$proof" >/dev/null; then
        reset_proof "$data_dir" stopped "$proof" >/dev/null || return 1
        temporary=$(mktemp "$dir/world-generation.json.XXXXXX") || return 1
        if ! jq '.request | {schemaVersion: 2, serverId, generationId: .requestId,
                completedResetId: .requestId, used: false}' <<<"$proof" > "$temporary" \
            || ! wipe_world "$data_dir" "$proof" \
            || ! reset_proof "$data_dir" stopped "$proof" >/dev/null \
            || ! mv "$temporary" "$dir/world-generation.json"; then
            rm -f "$temporary"
            return 1
        fi
    fi
    # A crash after the atomic move must never wipe this generation again.
    reset_proof "$data_dir" completed "$proof" >/dev/null || return 1
    rm -f "$dir/status.json" || return 1
    reset_proof "$data_dir" completed "$proof" >/dev/null || return 1
    rm -f "$dir/reset.request.json"
}

initialize_world_identity() {
    [[ "$SERVER_ID" != change-me && "$SERVER_ID" =~ [^[:space:]] ]] || return 1
    local data_dir="$1" d
    local dir="$data_dir/config/linkedhardcore"
    mkdir -p "$dir" || return 1
    [[ ! -e "$dir/world-generation.json" && ! -L "$dir/world-generation.json" ]] || return 0
    local used=false
    for d in "${world_dirs[@]}"; do
        if [ -e "$data_dir/$d" ]; then used=true; fi
    done
    local generation
    generation=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n') || return 1
    jq -n --arg id "$SERVER_ID" --arg generation "$generation" --argjson used "$used" '{
        schemaVersion: 2, serverId: $id, generationId: $generation, used: $used
    }' > "$dir/world-generation.json.tmp" || return 1
    mv "$dir/world-generation.json.tmp" "$dir/world-generation.json"
}

ensure_eula() {
    local eula="$1/eula.txt"
    if [ ! -f "$eula" ]; then
        printf 'eula=true\n' > "$eula"
        log "wrote $eula (eula accepted)"
    fi
}

# server.properties: the backend must run offline-mode (Velocity does the auth /
# modern forwarding via FabricProxy-Lite) and listen on 25565 internally (the
# proxy reaches it by service name over the compose network).
ensure_server_properties() {
    local sp="$1/server.properties"
    touch "$sp"
    sed 's/^online-mode=.*/online-mode=false/; s/^server-port=.*/server-port=25565/; s/^level-name=.*/level-name=world/; s/^pause-when-empty-seconds=.*/pause-when-empty-seconds=0/' "$sp" > "$sp.tmp"
    mv "$sp.tmp" "$sp"
    grep -qx 'online-mode=false' "$sp" || printf 'online-mode=false\n' >> "$sp"
    grep -qx 'server-port=25565' "$sp" || printf 'server-port=25565\n' >> "$sp"
    grep -qx 'level-name=world' "$sp" || printf 'level-name=world\n' >> "$sp"
    # Readiness is refreshed from server ticks; an empty backend must keep ticking.
    grep -qx 'pause-when-empty-seconds=0' "$sp" || printf 'pause-when-empty-seconds=0\n' >> "$sp"
}

# config/linkedhardcore/config.json: the mod refuses to start without it. Create
# it if missing, then jq-update the env-driven fields while preserving anything
# else the operator has set (e.g. ackTimeoutSeconds).
ensure_mod_config() {
    local dir="$1/config/linkedhardcore"
    local cfg="$dir/config.json"
    if [[ ! "$TRANSFER_COUNTDOWN_SECONDS" =~ ^(0|[1-9][0-9]{0,9})$ ]] ||
            (( TRANSFER_COUNTDOWN_SECONDS > 2147483647 )) ||
            [[ "$SERVER_ID" == change-me || ! "$SERVER_ID" =~ [^[:space:]] ]]; then
        log "Invalid server ID or countdown" >&2
        return 1
    fi
    mkdir -p "$dir" || return 1
    local input=/dev/null tmp
    [[ ! -L "$cfg" ]] || return 1
    if [[ -e "$cfg" ]]; then
        [[ -f "$cfg" ]] || return 1
        input="$cfg"
    fi
    tmp=$(mktemp "$dir/config.XXXXXX") || return 1
    if ! jq -es --arg id "$SERVER_ID" --argjson cd "$TRANSFER_COUNTDOWN_SECONDS" --arg input "$input" \
        '(if $input == "/dev/null" then {} elif length == 1 and (.[0]|type) == "object" then .[0]
          else error("Invalid config") end) | .serverId = $id | .transferCountdownSeconds = $cd' "$input" > "$tmp" ||
            ! mv "$tmp" "$cfg"; then
        rm -f "$tmp"
        return 1
    fi
    log "mod config -> serverId=$SERVER_ID transferCountdownSeconds=$TRANSFER_COUNTDOWN_SECONDS ($cfg)"
}

# With no JVM running, a matching final heartbeat remains evidence even when
# old. Otherwise preserve the request and let Fabric report its replacement
# boot so the proxy can rebind it while keeping admission closed.
prepare_world_at_boot() {
    local data_dir="$1" proof
    local dir="$data_dir/config/linkedhardcore"
    if [ -f "$dir/reset.request.json" ]; then
        if proof=$(stopped_reset_proof "$data_dir"); then
            log "resuming verified reset at boot"
            complete_world_reset "$data_dir" "$proof" || return 1
        else
            log "reset proof incomplete at boot; preserving the world and request for reconciliation"
        fi
    fi
    # Never let the proxy act on a previous process's heartbeat.
    rm -f "$dir/status.json" || return 1
    initialize_world_identity "$data_dir"
}

run_server() {
    local data_dir="$SHARED_DIR/server-$SERVER_ID" proof
    local reset_file="$data_dir/config/linkedhardcore/reset.request.json"
    mkdir -p "$data_dir"

    # Populate the data dir from the baked install. First boot copies everything;
    # later boots merge (image wins for baked files only — server.properties,
    # config/ and world/ are not part of the bake and are never touched here).
    cp -a "$INSTALL_DIR/." "$data_dir/"

    ensure_mod_config "$data_dir" || exit 1
    prepare_world_at_boot "$data_dir" || exit 1
    ensure_eula "$data_dir"
    ensure_server_properties "$data_dir"

    # FabricProxy-Lite reads the forwarding secret straight from the environment
    # (its own FABRIC_PROXY_SECRET knob) — no toml post-editing needed.
    export FABRIC_PROXY_SECRET="$FORWARDING_SECRET"
    export FABRIC_PROXY_HACK_ONLINE_MODE="true"

    log "starting Fabric server '$SERVER_ID' (Xmx=$MC_MEMORY, port=25565)"
    cd "$data_dir"
    java -Xmx"$MC_MEMORY" -jar fabric-server-launch.jar nogui &
    local server_pid=$!
    log "server pid $server_pid"

    # Forward TERM/INT (e.g. `docker compose down`) to the JVM and exit cleanly.
    # Bound shutdown waits so a hung JVM cannot prevent a container restart.
    trap 'log "signal received; stopping server"; kill -TERM "$server_pid" 2>/dev/null || true; for _ in $(seq 1 30); do kill -0 "$server_pid" 2>/dev/null || break; sleep 1; done; if kill -0 "$server_pid" 2>/dev/null; then kill -KILL "$server_pid" 2>/dev/null || true; fi; wait "$server_pid" 2>/dev/null || true; exit 0' TERM INT

    # Watch for reset.request.json (written by the proxy's FileResetSignaller) and
    # for the server exiting on its own. Either way we exit; the docker restart
    # policy is the orchestrator that brings the container back.
    while true; do
        if [ -f "$reset_file" ] && proof=$(reset_proof "$data_dir" live); then
            log "reset requested; stopping server JVM"
            kill -TERM "$server_pid" 2>/dev/null || true
            # Allow up to 30 seconds for a clean stop, then force a hung JVM down.
            for _ in $(seq 1 30); do
                kill -0 "$server_pid" 2>/dev/null || break
                sleep 1
            done
            if kill -0 "$server_pid" 2>/dev/null; then
                log "JVM did not exit after TERM; sending SIGKILL"
                kill -KILL "$server_pid" 2>/dev/null || true
            fi
            wait "$server_pid" 2>/dev/null || true
            if ! complete_world_reset "$data_dir" "$proof"; then
                log "reset proof changed or reset failed after shutdown; retaining reset for recovery"
                exit 1
            fi
            log "world wiped; exiting for restart"
            exit 0
        elif [ -f "$reset_file" ]; then
            log "reset requested; waiting for matching retirement and an empty, fresh resetting heartbeat"
        fi
        if ! kill -0 "$server_pid" 2>/dev/null; then
            local code=0
            wait "$server_pid" 2>/dev/null || code=$?
            log "server exited on its own (code $code); exiting for restart"
            exit "$code"
        fi
        sleep 1
    done
}

# ---------------------------------------------------------------------------
# proxy mode
# ---------------------------------------------------------------------------

prepare_proxy_storage() {
    mkdir -p "$PROXY_DIR/plugins/linkedhardcore"
    if [ ! "$PROXY_INSTALL_DIR/velocity.jar" -ef "$PROXY_DIR/velocity.jar" ]; then
        cp -f "$PROXY_INSTALL_DIR/velocity.jar" "$PROXY_DIR/velocity.jar"
    fi
    # Preserve state from the old location when it is still available. For image
    # recreation, back up the old container's state before removing that container.
    if [ "$PROXY_INSTALL_DIR" != "$PROXY_DIR" ]; then
        for state in current-world.json run-timer.json death-counters.json; do
            local old="$PROXY_INSTALL_DIR/plugins/linkedhardcore/$state"
            local target="$PROXY_DIR/plugins/linkedhardcore/$state"
            if [ -f "$old" ] && [ ! -e "$target" ]; then
                cp -p "$old" "$target"
            fi
        done
    fi
}

run_proxy() {
    prepare_proxy_storage

    cat > "$PROXY_DIR/velocity.toml" <<EOF
# Generated by the linked-hardcore entrypoint from environment variables.
config-version = "2.8"
bind = "0.0.0.0:${VELOCITY_PORT}"
motd = "<#09add3>A Linked Hardcore proxy"
show-max-players = 500
online-mode = true
force-key-authentication = false
prevent-client-proxy-connections = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
announce-forge = false
kick-existing-players = false
ping-passthrough = "DISABLED"
sample-players-in-ping = false
enable-player-address-logging = true

[packet-limiter]
interval = 7
packets-per-second = -1
bytes-per-second = -1
decompressed-bytes-per-second = 5242880

[servers]
a = "server-a:25565"
b = "server-b:25565"
try = ["a", "b"]

[forced-hosts]

[advanced]
compression-threshold = 256
compression-level = -1
login-ratelimit = 3000
connection-timeout = 5000
read-timeout = 30000
haproxy-protocol = false
tcp-fast-open = false
bungee-plugin-message-channel = true
show-ping-requests = false
failover-on-unexpected-server-disconnect = true
announce-proxy-commands = true
log-command-executions = false
log-player-connections = true
accepts-transfers = false
enable-reuse-port = false
command-rate-limit = 50
forward-commands-if-rate-limited = true
kick-after-rate-limited-commands = 0
tab-complete-rate-limit = 10
kick-after-rate-limited-tab-completes = 0

[query]
enabled = false
port = ${VELOCITY_PORT}
map = "Linked Hardcore"
show-plugins = false
EOF
    log "wrote $PROXY_DIR/velocity.toml (bind 0.0.0.0:$VELOCITY_PORT)"

    # Velocity 4.x reads the modern-forwarding secret from a file, not inline.
    printf '%s\n' "$FORWARDING_SECRET" > "$PROXY_DIR/forwarding.secret"
    chmod 600 "$PROXY_DIR/forwarding.secret"

    cp -f "$PLUGIN_JAR" "$PROXY_DIR/plugins/velocity-plugin-0.1.0.jar"

    cat > "$PROXY_DIR/plugins/linkedhardcore/config.json" <<EOF
{
  "backendServers": {
    "a": { "serverId": "a", "statusFile": "/lh/server-a/config/linkedhardcore/status.json" },
    "b": { "serverId": "b", "statusFile": "/lh/server-b/config/linkedhardcore/status.json" }
  },
  "statusPollSeconds": 1,
  "statusStaleSeconds": 5
}
EOF
    log "wrote $PROXY_DIR/plugins/linkedhardcore/config.json"

    log "starting Velocity proxy (Xmx=$MC_MEMORY)"
    cd "$PROXY_DIR"
    exec java -Xmx"$MC_MEMORY" -jar velocity.jar
}

# ---------------------------------------------------------------------------

if [[ "${BASH_SOURCE[0]}" != "$0" ]]; then return 0; fi

case "$MODE" in
    proxy)  run_proxy ;;
    server) run_server ;;
    *)      log "unknown MODE '$MODE' (expected 'proxy' or 'server')"; exit 1 ;;
esac
