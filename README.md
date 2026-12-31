# Linked Hardcore

Two or more Minecraft servers behind a Velocity proxy. All players share one
**linked life pool**: when any player dies, everyone on the configured backends
is set to spectator and transferred to whichever server is currently ready. If no other
server is ready yet, players wait (spectating, "Waiting for available server")
until one becomes available. Arrivals remain spectators until Velocity confirms
the whole group has arrived and commits the new run. A reset executor can then
regenerate the empty Fabric source once it acknowledges its exact world and run.
The proxy configuration supports more than two backends; the supplied Compose stack
contains two. Transfers require a healthy unused destination.

This is a server-side mod and proxy plugin; clients do not need Linked Hardcore.
Client display and multiplayer transfer behavior still require connected-client
validation (see [verification status](#verification-status)).

- **Velocity plugin** (`velocity-plugin/`): transfer routing, server lifecycle
  state machine, `/linkedhardcore status`.
- **Fabric mod** (`fabric-mod/`): death detection, spectator + on-screen transfer
  countdown, respawn-on-arrival, status file reporting. Installed identically on
  both servers.
- The optional [server plugin](server-plugin/README.md) runs on Spigot, Paper,
  Purpur or Folia for 26.2 and 26.3. It supports standalone runs and the v5
  Velocity companion. It parks retired worlds permanently. Never attach a reset
  executor to that backend.

Use `/lh status <page>` for the full ranking in pages of 20. The backend receives
up to 128 rows, reserving space for up to 112 connected players with totals.
The Fabric sidebar uses UUIDs for identity, leaves other objectives alone and
can be disabled by setting `"sidebar": false` in the backend config.

The in-game death-counter sidebar also shows **Run: HH:MM:SS** for the shared
current run. It starts when the first player joins a configured backend, pauses
while everyone is offline, and resumes on reconnect. An accepted death or victory freezes
the final time as **Run ended** throughout the wait and transfer countdown. The
timer resets only after the group successfully transfers into the next world;
a failed transfer leaves the final time frozen.

The proxy saves the timer in `plugins/linkedhardcore/run-timer.json`, outside the
resettable worlds. Ordinary server/proxy restarts preserve the elapsed time and
exclude downtime; active play is checkpointed every second. Backend death and dragon victory reports
are saved in `config/linkedhardcore/death-outbox.json`
before send and recover after a JVM restart, waiting for a connected carrier when
necessary. Matching ACKs stop retries and retain the run end marker. Replays do
not recount an accepted death. Upgrade the proxy and every backend together; unscoped legacy reports are
refused. See the [durability and upgrade contract](docs/PROTOCOL.md#failure-model-and-upgrade).
Pending transfers are checkpointed with their world identities and recover after a proxy restart.
If everyone leaves **before** connection requests start, an offline handoff can
commit a fresh world. After requests start, missing participants must reconnect
to the reserved destination. Logout cannot resolve a failed transfer. Install the updated
proxy plugin and Fabric mod on all backends to enable the display. When first
installed, timing begins at the first join; earlier play time cannot be recovered.

See `docs/LIFECYCLE_RECOVERY.md` for transfer recovery and container-state migration,
`docs/ARCHITECTURE.md` for the full picture, `docs/PROTOCOL.md` for the wire
protocol, and `docs/RESET_CONTRACT.md` for the reset-agent contract.

## Installing and selecting modifiers

Install selector-aware builds of the desired modifiers in each Fabric backend's
persistent `mods/` directory, including standbys. Compose uses
`/lh/server-<id>/mods/`. Manhunt, Shared Vitals and Death Swap can be installed
together. Match the Minecraft and Fabric API versions on every backend.
Keep Linked Hardcore in charge of routing and resets. Disable the modifiers'
own network modes, proxies and reset services. On Minecraft 26.3, Shared Vitals
requires Loader **0.19.5 or newer**, including when installing all three mods.

Before upgrading, finish pending transfers and resets, stop the stack and back
up worlds, backend configuration and proxy state. Update the proxy, all backend
JARs and the executor together. Start with an unused destination available.

Run these commands from the Velocity console (omit the slash) or as a player
granted the **Velocity** permission `linkedhardcore.modifier`. Backend operator
status alone does not grant that permission.

| Command | Effect |
| --- | --- |
| `/linkedhardcore modifier status` | Show the current selection and the choice for fresh runs. |
| `/linkedhardcore modifier manhunt` | Hunters respawn. Runner death counts once. Dragon victory ends the run without a death. |
| `/linkedhardcore modifier sharedvitals` | Share health and hunger. The first real death ends the run. |
| `/linkedhardcore modifier deathswap` | Run timed swaps with Linked Hardcore handling the first death and world reset. |
| `/linkedhardcore modifier none` | Play ordinary Linked Hardcore. |

Manhunt owns runner detection. Its companion must call `preparePlayerDeath`
for the runner and handle hunter respawns. The generic death hook defers while
Manhunt is active. An absent mod blocks that selection. A legacy build without
the companion hook cannot report runner deaths and must be upgraded.

Before the first login, select the mode for the first fresh world. With multiple
modifiers installed the default is **none**. A sole installed modifier is selected
automatically. Once routing starts, changes apply at the next fresh handoff.
The choice repeats across rotations until changed. Reconnecting or restarting
keeps the existing run's selection. The proxy skips standbys missing the selected
modifier. Check `/linkedhardcore status` and verify two consecutive handoffs on
a disposable stack before using player worlds.

## Version matrix

Use **Java 25** and the same Minecraft version on every backend. Install the
matching Fabric API separately. Each Linked Hardcore JAR bundles the listed
FabricProxy-Lite version.

| Minecraft | Fabric Loader | Fabric API | FabricProxy-Lite | Minecraft predicate |
|-----------|---------------|------------|------------------|---------------------|
| 26.2 (Docker default) | 0.19.3 | `0.156.0+26.2` | 2.12.0 | `~26.2` |
| 26.3 | 0.19.3 | `0.165.0+26.3` | 2.12.0 | `~26.3` |
| 26.4 | 0.20.1 | `0.169.4+26.4` | 2.13.0 | `26.4` |
| 26.4.1 | 0.20.1 | `0.170.1+26.4.1` | 2.13.0 | `26.4.1` |

**26.4 and 26.4.1 use different network protocols.** Choose the exact JAR for
the server and use Velocity **4.4.1 build 1** for manual installs. That build
recognizes all four protocols. The plugin compiles against Velocity API 4.0.0.
The supplied Docker image still pairs Minecraft 26.2 with Velocity 4.0.0.

Gradle 9.9.4 and Fabric Loom 1.20.2 compile the shared sources against the
official game JAR for each target. These versions need no separate mappings.

## Releases and verification

After a merge or other push to `main`, the [workflow](.github/workflows/build.yml)
publishes a [GitHub Release](https://github.com/evan6509/linked-hardcore/releases)
only after all four Fabric targets, the shared Velocity plugin and the separate
server plugin pass their build and test jobs. Pull requests,
`codex/development` pushes and manual workflow runs only validate the build.

Download one `linked-hardcore-fabric-mc<game>-<version>.jar` for your Minecraft
version and the shared `linked-hardcore-velocity-<version>.jar` for the proxy.
Install both from the same release. The backend also requires the Fabric API
shown in the [version matrix](#version-matrix).

Release tags use `v0.1.<workflow run number>`. A retry keeps the same version
and commit. Validation runs can leave gaps in the numbering. The release job
checks the published tag and the SHA-256 digest of each downloadable JAR.
Each release includes four Fabric JARs, Velocity, the optional server plugin
and a SHA256SUMS file.
Local builds and Docker retain the default project version `0.1.0`.

### Verification status

The [historical Fabric compatibility checks](docs/FABRIC_COMPATIBILITY.md)
predate protocol v4. They cover local builds,
JUnit tests, headless GameTests with an embedded player, and a separate Velocity
startup check. [Earlier validation](docs/BUG_FIX_VALIDATION.md) includes a
disposable 26.2 reset smoke test. Production deployment, live multiplayer
transfers, death-screen respawn on a connected client and client display remain
unverified.

## Building

Install Java 25, Python 3 and `jq` before packaging. The Java regression suite invokes the
shell reset executor on disposable fixtures, so `jq` is required for tests too.

```sh
# Default 26.2 (also used by Docker):
./gradlew --no-daemon --max-workers=1 build
# Separate server plugin and platform tests
./gradlew -p server-plugin --no-daemon --max-workers=1 build
# Select another target directly, for example 26.4:
./gradlew --no-daemon --max-workers=1 -Pminecraft_version=26.4 build
# Build and check the installable JAR and nested FabricProxy-Lite for each target:
bash scripts/package_target.sh 26.2
bash scripts/package_target.sh 26.3
bash scripts/package_target.sh 26.4
bash scripts/package_target.sh 26.4.1
```

Run builds sequentially in one checkout. The default 26.2 outputs remain in
`fabric-mod/build/`. Other targets use `fabric-mod/build/<version>/` for both
artifacts and test reports. Unsupported targets and mismatched overrides of
`fabric_api_version`, `loader_version` or `fabricproxy_lite_version` fail configuration.

Additional container configuration and storage checks (Python 3.11+ and PyYAML
are required for the proxy configuration check):

```sh
bash docker/tests/reset_contract_test.sh
bash docker/tests/proxy_persistence_test.sh
python3 docker/tests/proxy_config_test.py
python3 docker/tests/build_prerequisites_test.py
```

The packaging script stages installable JARs under
`build/release/<version>/<game>/`. The default Gradle output paths are below.

| Artifact | Path |
|----------|------|
| Fabric mod for 26.2 (bundles FabricProxy-Lite) | `fabric-mod/build/libs/fabric-mod-0.1.0.jar` |
| Fabric mod for 26.3 (bundles FabricProxy-Lite) | `fabric-mod/build/26.3/libs/fabric-mod-mc26.3-0.1.0.jar` |
| Fabric mod for 26.4 (bundles FabricProxy-Lite) | `fabric-mod/build/26.4/libs/fabric-mod-mc26.4-0.1.0.jar` |
| Fabric mod for 26.4.1 (bundles FabricProxy-Lite) | `fabric-mod/build/26.4.1/libs/fabric-mod-mc26.4.1-0.1.0.jar` |
| Velocity plugin | `velocity-plugin/build/libs/velocity-plugin-0.1.0.jar` |
| Optional server plugin | `server-plugin/build/libs/linked-hardcore-server-0.1.0.jar` |

## Setup

### 1. Install the mod (server A AND server B)

Before the first launch, create the backend directories **from the repository root**
with Bash and jq. Use paths that do not exist yet.

```sh
bash scripts/provision_backend.sh fresh /srv/server-a a
bash scripts/provision_backend.sh fresh /srv/server-b b
```

For a stopped existing world missing metadata or bound to the old placeholder,
back up the full installation and run
`bash scripts/provision_backend.sh used /srv/server-a a` with the correct path and ID.
This preserves a used generation and never marks it fresh. Resolve outstanding
transfers and mismatched journals before migration. Keep the desired countdown
in `TRANSFER_COUNTDOWN_SECONDS` (default 5) or edit the generated config before launch.
An existing installation needs a separately provisioned fresh standby.

For **each** backend server, in its own directory:

1. Set up a Fabric server with Java 25 and the Loader from the [version matrix](#version-matrix).
2. Install the matching Fabric API and Linked Hardcore JAR in `mods/`. Remove any
   previous Linked Hardcore JAR. FabricProxy-Lite is bundled and needs no separate install.
3. Keep the backend private behind authenticated Velocity forwarding. Set
   `online-mode=false` and `pause-when-empty-seconds=0` in `server.properties`.
4. **Before starting**, create `config/linkedhardcore/config.json` with this
   backend's distinct ID. Use `"b"` on the second server.

   ```json
   {"serverId":"a","ackTimeoutSeconds":10,"transferCountdownSeconds":5,"sidebar":true}
   ```

   A missing file generates a template and stops initialization. Replace
   `change-me` before retrying. If an older installation already saved that
   placeholder in world metadata, preserve its data and reconcile the identity
   with a verified backup before use.
5. Provision a unique [first-boot identity](docs/RESET_CONTRACT.md#world-identity-and-use)
   before Minecraft creates a fresh world. Missing metadata is conservatively
   classified as used. Never label an existing world unused.
6. Set `secret` in `config/FabricProxy-Lite.toml` to the proxy's
   `forwarding.secret` value. Keep direct connections blocked.
7. Start the backend. Verify `config/linkedhardcore/status.json` reports
   `ready` for a prepared unused standby and `live` for a used world.

### 2. Install the Velocity plugin (the proxy)

1. Run a Velocity 4.4.1 build 1 proxy (Java 25), and configure both backends in
   `velocity.toml`:
   ```toml
   # Top-level settings, before any [table] header:
   player-info-forwarding-mode = "modern"
   forwarding-secret-file = "forwarding.secret"

   [servers]
   a = "127.0.0.1:25566"
   b = "127.0.0.1:25567"
   try = ["a", "b"]
   ```
   Write the shared secret into `forwarding.secret` next to `velocity.toml`;
   match every backend's FabricProxy-Lite secret. Keep manual offline-mode
   backends bound to loopback or otherwise restricted to the proxy.
2. Drop `velocity-plugin-0.1.0.jar` into `plugins/`.
3. Create `plugins/linkedhardcore/config.json`:
   ```json
   {
     "backendServers": {
       "a": { "serverId": "a", "statusFile": "/srv/server-a/config/linkedhardcore/status.json" },
       "b": { "serverId": "b", "statusFile": "/srv/server-b/config/linkedhardcore/status.json" }
     },
     "statusPollSeconds": 1,
     "statusStaleSeconds": 5
   }
   ```
   > Add one entry per backend under `backendServers` (any number of servers).
   > Give each backend a distinct ID and absolute status path in its own directory.
   > The `statusFile` path tells the plugin where each server's status file lives,
   > so it can poll for `ready` and write `reset.request.json` next to it. Adjust
   > for your directory layout. `statusPollSeconds` controls how often the proxy
   > checks server readiness (default 1). `statusStaleSeconds` is the maximum
   > permitted age of the mod's one-second status heartbeat before the backend is
   > treated as unavailable (default 5). The proxy needs shared-filesystem read/
   > write access to these directories; TCP connectivity alone is insufficient.
4. Restart the proxy.

### 3. Run Sisyphus (external reset agent)

For manual installations, supply an external executor implementing
`docs/RESET_CONTRACT.md`. The Docker entrypoint ships an executor for the Compose
layout; there is no standalone Sisyphus service. In
summary: validate the reset request and the backend's fresh empty `resetting`
heartbeat, stop the JVM, wipe the world/player-data directories, write the
request's new unused world identity, consume the request, then restart. Retain
`reset.pending.json` until the proxy verifies the new boot and generation. See
`docs/RESET_CONTRACT.md` for the complete schema-2 sequence.

## Local development: two servers + proxy on one machine

Recommended ports (all on `127.0.0.1`):

| Process   | Port  |
|-----------|-------|
| Velocity  | 25565 |
| Server A  | 25566 |
| Server B  | 25567 |

1. Build (`./gradlew --no-daemon --max-workers=1 build`), then make three directories:
   `dev-proxy/`, `dev-a/`, `dev-b/`.
2. **Proxy:** download Velocity 4.4.1 build 1, put it in `dev-proxy/velocity.jar`, drop
   `velocity-plugin-0.1.0.jar` into `dev-proxy/plugins/`, and create
   `dev-proxy/plugins/linkedhardcore/config.json` with
   absolute `statusFile` paths pointing at `dev-a/...` and `dev-b/...`. Run once to
   generate `velocity.toml`, then set ports 25566/25567, `modern` forwarding, and
   a secret.
3. **Servers:** for this default 26.2 example, install a Fabric server in `dev-a/` and another in
   `dev-b/`. Install Fabric API `0.156.0+26.2` and `fabric-mod-0.1.0.jar`
   into each `mods/`. Set
   `online-mode=false` and the server ports (25566/25567). Follow the setup
   above to provision IDs, initial generations and forwarding before playing.
4. Connect to `127.0.0.1:25565`. Use `/linkedhardcore status` (or `/lh status`)
   on the proxy console / in-game to see server states and who's online.
5. For iteration, follow the schema-2 executor sequence in
   `docs/RESET_CONTRACT.md`. Deleting a world and restarting without writing the
   matching generation identity is not sufficient to acknowledge a reset.

## Containers (Docker Compose)

The repo ships a `Dockerfile` and `docker-compose.yml` that run the whole stack —
one Velocity proxy plus two Fabric backends — with the reset loop handled by the
container orchestrator. A **single image** runs either role; `MODE=proxy|server`
decides at container start.

### Quickstart

```sh
# 1. Build the image (this runs ./gradlew build + Fabric/Velocity installs).
docker compose build

# 2. Set a unique long random forwarding secret (required).
cp .env.example .env      # then replace FORWARDING_SECRET before starting

# 3. Start the stack.
docker compose up -d

# 4. Connect to the proxy.
#    Minecraft server address: localhost:25577 (or ${VELOCITY_PORT})
```

The image build requires network access (gradle deps, Fabric installer + vanilla
server jar, fabric-api, and the Velocity jar are all downloaded at build time).
The proxy also needs access to Minecraft account authentication services at runtime.

### Environment variables

| Variable | Default | Used by | Meaning |
|----------|---------|---------|---------|
| `MODE` | `server` | entrypoint | `proxy` runs Velocity, `server` runs a backend |
| `SERVER_ID` | `a` | server | Logical id written to the mod's `config.json` (`a`/`b`) |
| `FORWARDING_SECRET` | `[REDACTED]` | proxy + servers | Velocity modern-forwarding secret; injected into Velocity's secret file and FabricProxy-Lite (`FABRIC_PROXY_SECRET`) |
| `TRANSFER_COUNTDOWN_SECONDS` | `5` | server | On-screen countdown before the group is transferred (mod `config.json`) |
| `PROXY_DIR` | `/lh/proxy` | proxy | Runtime directory on the persistent volume; the image install remains separate |
| `MC_MEMORY` | proxy `512M`, servers `3G` | both | JVM `-Xmx` |
| `VELOCITY_PORT` | `25577` | Compose | Host port published to the proxy's fixed container port `25577` |

`FORWARDING_SECRET` is read from `.env` (gitignored; see `.env.example`). Set a
unique, long random value shared by the proxy and every backend before starting;
the source includes a development fallback that is not safe for public exposure.

The generated proxy authenticates Minecraft accounts. Compose publishes the
selected `VELOCITY_PORT` on the host and keeps the container listener at `25577`.
The backends remain in offline mode for Velocity's authenticated forwarding.

### How the reset loop works in containers

The entrypoint performs world deletion after the JVM stops. The proxy writes a
unique reset request plus a durable expectation only after a committed
handoff and confirmation of the exact retired world and run by the empty source. The executor waits for the matching empty heartbeat, stops the JVM, wipes
its world/player-data directories, records the request's unused generation, and
exits. Docker restarts the container; the proxy accepts only the matching new
boot's fresh heartbeat. An unrelated used standby is preserved. If no unused
destination is available, provision a fresh backend or repair the pending
retirement. Ordinary restarts and logout preserve the current world.

Reconnects use `plugins/linkedhardcore/current-world.json` to resume the current
run, including a pending handoff for an ended run. Proxy state now lives at
`/lh/proxy` inside the named volume; see `docs/LIFECYCLE_RECOVERY.md` before
recreating an older container whose state was stored under `/opt`.
All reset/preparation metadata lives outside resettable worlds. Schema-2
changes require updating the proxy, mods, and executor together; see
`docs/RESET_CONTRACT.md` for upgrade and validation instructions.

### Playing / operating

- **Status:** run `/linkedhardcore status` (alias `/lh status`) in-game through
  the proxy to see server states, online players, and death totals.
  `docker compose logs -f proxy` only streams logs; the supplied Compose services
  do not enable an interactive stdin/TTY console.
- **Death:** when any player dies, everyone is spectated, counted down, and moved
  to the ready server. The vacated server resets itself automatically.
- **Stop/remove containers:** `docker compose down` retains the named volume.
  Adding `-v` deletes worlds, configs, and proxy history; it is not an ordinary
  restart or the world-reset procedure.
- **Worlds:** the world dirs live in the volume; the mod/config are re-templated
  on every boot. To apply changed Compose/`.env` variables, recreate the affected
  services with `docker compose up -d`; `restart` retains the old environment.
  Proxy TOML/plugin config are regenerated for the fixed a/b Compose layout.

### Notes & caveats

- The entrypoint writes `eula=true` when `eula.txt` is absent. Review Minecraft
  EULA acceptance before starting this distribution.
- `.env.example` sets `MC_MEMORY=3G`, overriding the Compose proxy default of
  `512M` as well as configuring each backend.

- Backends are only reachable on the internal compose network
  (`server-a:25565` / `server-b:25565`); only the proxy port is published.
- `depends_on: proxy` only orders the initial `docker compose up`; it does not
  gate the reset loop, which uses per-container restart policies.
- The runtime image uses a JDK (not a JRE) for maximum compatibility with the
  Fabric server; swap the base image to `eclipse-temurin:25-jre` if you want a
  smaller proxy-only image.
- Containers run as root for simplicity with the shared volume; hardening this
  to a non-root user is future work.

## Verifying the one-jar bundle

The built mod jar must contain FabricProxy-Lite nested:

```sh
unzip -l fabric-mod/build/libs/fabric-mod-0.1.0.jar | grep META-INF/jars
# -> META-INF/jars/fabricproxy-lite-v2.12.0.jar
```

## Known limitations / future work

- The sidebar implements death totals and the run timer. A separate shared-life
  indicator or remaining-lives HUD is not implemented.
- Manual/cross-host reset orchestration must implement the reset contract; the
  shipped executor is integrated into `docker/entrypoint.sh`.
- All players share one linked life pool; no per-player or per-pair life separation.
