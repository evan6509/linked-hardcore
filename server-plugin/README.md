# Linked Hardcore server plugin

One Java 25 JAR for Spigot, Paper, Purpur and Folia. All players in all
dimensions on a server share one life. **The default installation is idle.**
Standalone play requires an operator to start a run. The optional Velocity
backend supports one generation per installation. The plugin has no world
management, reset executor, shutdown or reset acknowledgement code.

## Build and install

From the repository root with JDK 25 on the path, run

```sh
./gradlew -p server-plugin --no-daemon --max-workers=1 clean build
```

The separate Gradle build uses the repository wrapper. Its default maximum
Gradle heap is 768 MiB. Use `jar` instead of `clean build` for packaging alone.
The default version is `0.1.0`. Set `-Pmod_version=0.1.123` to test another
version. Pull requests and pushes to `codex/development` and `main` run
the full check once alongside the four Fabric builds. On a successful push
to main, the release workflow publishes that tested server JAR with the
same version as the Fabric and Velocity artifacts.

The companion tests compile four files from the adjacent Velocity project as
test fixtures. The server JAR includes neither those classes nor any API.

1. Stop a disposable test server. Use ordinary survival with
   `hardcore=false` so the plugin can control respawn and spectator mode.
2. Copy `linked-hardcore-server-<version>.jar` from the release or
   `server-plugin/build/libs/` into `plugins/`. Use the same file on all four
   platforms. Clients need no mod.
3. Start normally and run `/linkedlives status`. Avoid hot reloads. The data
   directory is `plugins/LinkedHardcore/`. Leave the generated config alone
   for standalone play.

| Command | Effect |
| --- | --- |
| `/linkedlives status` | Show the run state. Velocity mode also shows the latest timer and your death total when received. |
| `/linkedlives start` | Activate one shared life, or begin another after a death in the same world. |
| `/linkedlives stop` | Return to idle and release plugin-managed spectators. |

Start and stop require `linkedhardcore.admin` (operators by default).
The console can omit the slash. There are no teams or exclusions. The first
uncancelled player death ends the run. Dead players are asked to respawn on
their entity thread. Everyone spectates, including reconnects and late joins.
A blocked spectator change causes a kick. The normal server rules for items,
experience, spawn and damage still apply. Starting again preserves world
progress and inventories as left by those rules.

Keep `life.json` with the installation. Its atomic replacements persist the
first death and standalone mode restoration by UUID before changing players.
Start or stop restores prior modes when players are available, including on
later joins or respawns. Existing spectators stay spectators. If another
plugin cancels or redirects a restoration, the saved entry survives until
the exact original mode is confirmed and player data is saved. A restart
retries outstanding entries. Players on a shared tick thread have their
modes recorded together. Separate regions record each mode on its owner
before changing it. Completed restorations are cleared in batches.
Stop and allow restoration to finish before removing the plugin.

## Optional Velocity backend

Use the protocol v4 Velocity companion from the same release. Use an isolated
network and fresh disposable backends. **Do not attach the Docker entrypoint,
Sisyphus or another reset executor.** This plugin advertises
`resetSupported: false` and never accepts or acknowledges a reset request.
A retired source stays parked with its files intact.
Plan for one handoff per available fresh destination.

1. Before first boot, provision a new server directory per backend with no
   world or player data. Install the JAR. Set `pause-when-empty-seconds=0` in
   `server.properties` to keep the heartbeat running. Arrange authenticated
   Velocity forwarding appropriate to the platform and block direct backend
   connections. The plugin trusts the proxy to intercept client frames on
   `linkedhardcore:main`. Channel registration alone does not authenticate
   the sender. Use standalone mode if these conditions cannot be met.
2. Create `plugins/LinkedHardcore/config.yml` as below, using a distinct ID
   per backend. Countdown accepts 1 through 60 seconds at 20 ticks per second.

   ```yaml
   mode: velocity
   server-id: "a"
   countdown-seconds: 5
   ```

3. The first-boot provisioner must supply `world-generation.json` beside
   the config **before the world exists**. Use the same server ID and a
   different newly generated UUID for every new installation. The following
   template requires replacing the placeholder. Never label an existing
   world unused, copy another identity or clear a use flag.

   ```json
   {"schemaVersion":2,"serverId":"a","generationId":"<new UUID>","used":false}
   ```

4. In the companion's `backendServers` entry set `serverId` to the matching
   ID and `statusFile` to the shared absolute path of this backend's
   `plugins/LinkedHardcore/status.json`. Give the proxy access to the
   sibling metadata. Choose modifier `none`. Verify the companion sees
   the prepared standby before admitting players. The proxy must publish
   `modifier.json` for the matching generation and run before admission.
   Velocity owns routing, counters and elapsed time. Local start and stop
   are unavailable.

The backend publishes schema-2 ready/live heartbeats every 20 ticks. First
arrival permanently consumes readiness before play. The proxy owns
`modifier.json` beside the status file. It must specify the exact
`generationId`, a nonblank `runId`, `"modifier":"none"` and a `state`.

| State | Backend behavior |
| --- | --- |
| `HOLD` | Put arriving players into spectator mode immediately, including reconnects. Keep them protected until the proxy commits. |
| `ACTIVE` | Release held spectators to survival on the next heartbeat. Spectators arriving in an active run also return to survival. |
| `ENDED` | Keep players spectating. Accept WAIT only without a token, or PREPARE only with the exact `transferToken` UUID. |
| `RETIRED` | Keep the source parked. Never start another life in this installation. |

The first admitted run ID is saved in the schema-2 backend `life.json`.
Every restart, arrival, heartbeat (including empty servers), death and
transfer checks the same generation and run. Schema-1 standalone journals
and unused standbys remain readable. A used backend with an older, unbound
journal, or a crash between the use latch and initial run binding, requires
offline reconciliation. The plugin preserves the original files and refuses
to guess which run to use. Never relabel a pending death.

Missing or inconsistent identity, an unexpected return to an earlier state,
unknown journal state, unsupported modifiers, persistence errors and reset
markers lock admission and stop heartbeat refresh. Review the log, preserve
all evidence and reconcile offline before restarting. A failed write cannot
guarantee recovery of the uncommitted event. One JVM must own the directory
on a filesystem with atomic replacement. Power loss and partial backup
rollback are outside the recovery model.

A pending death is part of `life.json`. The backend retries the exact
generation and victim over a player connection advertising the channel every
200 ticks until a matching world ACK commits. With no carrier the record
waits. Neither waiting, transfer preparation nor retirement clears a pending
death. Repeated tokens keep their deadline. The backend checks current
transfer authority again before sending READY, even if the replacement
message has yet to arrive. Readiness requires spectator confirmation for
every current session and no pending death ACK. The proxy must replay
preparation after a restart. Scoped PREPARE (0x0d) and READY (0x0e) carry the same
16-byte transfer UUID in big-endian order.

**Limits.** No Fabric journal import, modifier APIs, dragon victory reports,
legacy unscoped transfer, reset completion, world recycling or bundled proxy.
The countdown uses chat. Timer and counters are available through status
instead of a sidebar. Backend transport depends on correct proxy interception,
channel advertisement and player forwarding. These require a separate
connected-client check, especially on Spigot.

## Automated verification

The build uses JDK 25 and the repository's Gradle wrapper. The common classes
compile against Spigot 26.2 and the optional adapter against Folia 26.2. Each API
suite loads the built JAR in a separate JVM with one server API.

| API | Minecraft 26.2 | Minecraft 26.3 |
| --- | --- | --- |
| Spigot | 26.2-R0.1-SNAPSHOT | 26.3-R0.1-SNAPSHOT |
| Paper | 26.2.build.135-stable | 26.3.build.278-stable |
| Purpur | 26.2.build.2633-stable | 26.3.build.2662-stable |
| Folia | 26.2.build.7-beta | 26.3.build.31-stable |

The Spigot API JAR SHA-256 fingerprints identify the snapshots used.

- 26.2 `8c7bd2071d8fb85afa1331b3aa240a8507a73b5f661fa7084edcd06a2d9725f8`
- 26.3 `41f378819cdcac9cdb773d5573e6cac5f2ad4db93bdd14a4ba9f4575ac0cd4d5`

Tests cover descriptor and API linkage, both Spigot JavaPluginLoader
versions against a mocked server, death and respawn, delayed restoration,
session replacement, restart, malformed data and protocol compatibility
with the checkout's shared Velocity messages and heartbeat reader. Tests
check scoped transfers against v4 byte sequences and the proxy codec,
including stale messages, protected arrivals, conflicting run IDs and
unacknowledged deaths across restarts.
The Folia suites drive global and entity schedulers from each matching
development bundle on simulated entity handles and region threads. They
exercise ownership changes, retirement, concurrent deaths and stale tasks.
No player access is scheduled by a fixed location. Test reports are under
`server-plugin/build/reports/tests/`.

No live servers, clients, network transfers, deployment or release were
tested. For a disposable client check, join two players in different regions,
start a life, die, reconnect and restart. Check that both remain spectators
until an operator stops the run. Separately verify Velocity channel
registration, world ACK, countdown and arrival on a fresh disposable
destination with all reset executors absent.
