#!/usr/bin/env bash
# Run only with the backend stopped. Fresh provisioning owns directory creation.
set -euo pipefail
repo=$(cd "$(dirname "$0")/.." && pwd)
source "$repo/docker/entrypoint.sh"
if [[ $# != 3 || ! "$3" =~ ^[a-zA-Z0-9._-]+$ || "$3" == change-me ]]; then
    echo "Usage: bash scripts/provision_backend.sh fresh|used SERVER_DIRECTORY SERVER_ID" >&2
    exit 2
fi
SERVER_ID=$3
data=$2
dir="$data/config/linkedhardcore"
case "$1" in
    fresh) mkdir -- "$data" ;;
    used)
        [[ -d "$data" && ! -e "$dir/reset.pending.json" && ! -e "$dir/reset.request.json" ]] || exit 1
        mkdir -p "$dir"
        world="$dir/world-generation.json"
        if [[ -e "$world" || -L "$world" ]]; then
            jq -se --arg id "$SERVER_ID" 'select(length==1) | .[0] |
                select(.schemaVersion==2 and .used==true and (.serverId=="change-me" or .serverId==$id)
                and (.generationId|type=="string" and length>0)) | .serverId=$id' "$world" > "$world.migrate"
            mv "$world.migrate" "$world"
        else
            jq -n --arg id "$SERVER_ID" --arg g "$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')" \
                '{schemaVersion:2,serverId:$id,generationId:$g,used:true}' > "$world.migrate"
            mv "$world.migrate" "$world"
        fi
        ;;
    *) exit 2 ;;
esac
ensure_mod_config "$data"
initialize_world_identity "$data"
