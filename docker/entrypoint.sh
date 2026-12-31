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

wipe_world() {
    local data_dir="$1"
    for d in "${world_dirs[@]}"; do
        if [ -e "$data_dir/$d" ]; then
            log "wiping $data_dir/$d"
            rm -rf "$data_dir/$d"
        fi
    done
}

reset_is_safe() {
    local data_dir="$1"
    local dir="$data_dir/config/linkedhardcore"
    jq -ser --arg id "$SERVER_ID" --arg stopped "${2:-}" \
        --slurpfile request "$dir/reset.request.json" --slurpfile pending "$dir/reset.pending.json" \
        --slurpfile world "$dir/world-generation.json" '
        select(length == 1) | .[0] | $request[0] as $r | $world[0] as $w |
        select(($request | length) == 1 and $request == $pending and ($world | length) == 1
        and .schemaVersion == 2 and .serverId == $id and .state == "resetting" and .playerCount == 0
        and $w.schemaVersion == 2 and $w.serverId == $id and $w.generationId == .generationId
        and $r.schemaVersion == 2 and $r.serverId == $id
        and ([$r.requestId,$r.previousGenerationId,$r.previousBootId,$r.completedRunId] | all(type == "string" and test("[^[:space:]]")))
        and $r.requestId != $r.previousGenerationId and .generationId == $r.previousGenerationId
        and .bootId == $r.previousBootId and .acknowledgedResetId == $r.requestId
        and .acknowledgedRunId == $r.completedRunId
        and (if $stopped == "" then ((.updatedAt | sub("\\.[0-9]+Z$"; "Z") | fromdateiso8601) as $t | now as $n | $t > ($n - 5) and $t <= ($n + 5))
             else ($r | @base64) == $stopped end)) | $r | @base64
    ' "$dir/status.json" 2>/dev/null
}

# Recheck the exact authorized request after shutdown, even if TERM took over five seconds.
complete_world_reset() {
    local data_dir="$1" authorization="${2:-}"
    local dir="$data_dir/config/linkedhardcore"
    local request="$dir/reset.request.json"
    local generation
    [ -n "$authorization" ] && reset_is_safe "$data_dir" "$authorization" >/dev/null || return 1
    generation=$(printf '%s' "$authorization" | base64 -d | jq -er '.requestId') || return 1
    wipe_world "$data_dir"
    jq -n --arg id "$SERVER_ID" --arg generation "$generation" '{
        schemaVersion: 2, serverId: $id, generationId: $generation,
        completedResetId: $generation, used: false
    }' > "$dir/world-generation.json.tmp"
    mv "$dir/world-generation.json.tmp" "$dir/world-generation.json"
    rm -f "$dir/status.json"
    rm -f "$request"
}

initialize_world_identity() {
    [[ "$SERVER_ID" != change-me && "$SERVER_ID" =~ [^[:space:]] ]] || return 1
    local data_dir="$1"
    local dir="$data_dir/config/linkedhardcore"
    mkdir -p "$dir"
    [[ ! -e "$dir/world-generation.json" && ! -L "$dir/world-generation.json" ]] || return 0
    local used=false
    for d in "${world_dirs[@]}"; do
        if [ -e "$data_dir/$d" ]; then used=true; fi
    done
    local generation
    generation=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
    jq -n --arg id "$SERVER_ID" --arg generation "$generation" --argjson used "$used" '{
        schemaVersion: 2, serverId: $id, generationId: $generation, used: $used
    }' > "$dir/world-generation.json.tmp"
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
    if [[ -e "$cfg" ]]; then input="$cfg"; fi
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

run_server() {
    local data_dir="$SHARED_DIR/server-$SERVER_ID"
    local reset_file="$data_dir/config/linkedhardcore/reset.request.json"
    mkdir -p "$data_dir"

    # Populate the data dir from the baked install. First boot copies everything;
    # later boots merge (image wins for baked files only — server.properties,
    # config/ and world/ are not part of the bake and are never touched here).
    cp -a "$INSTALL_DIR/." "$data_dir/"

    # A leftover request alone never authorizes deletion. Boot the same generation
    # so the proxy can rebind its request and Fabric can acknowledge this boot.
    # If the new identity was already committed, only finish consuming the request.
    if [ -f "$reset_file" ] && jq -e --arg id "$SERVER_ID" --slurpfile request "$reset_file" '
        .serverId == $id and $request[0].serverId == $id and .used == false
        and .generationId != null and .generationId == .completedResetId
        and .generationId == $request[0].requestId' "$data_dir/config/linkedhardcore/world-generation.json" >/dev/null; then
        rm -f "$reset_file"
    fi

    # Never boot with a stale status: the proxy's poller must not act on a state
    # from a previous process. The mod rewrites status.json on SERVER_STARTED.
    rm -f "$data_dir/config/linkedhardcore/status.json"

    ensure_mod_config "$data_dir"
    initialize_world_identity "$data_dir"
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
        if [ -f "$reset_file" ] && authorization=$(reset_is_safe "$data_dir"); then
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
            complete_world_reset "$data_dir" "$authorization"
            log "world wiped; exiting for restart"
            exit 0
        elif [ -f "$reset_file" ]; then
            log "reset requested but players are still present; waiting for a safe status"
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
