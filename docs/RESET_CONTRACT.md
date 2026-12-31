# Reset contract (schema 2)

The external executor stops the backend and wipes only a verified retired run.
Java reports world use, retirement and readiness. It never deletes worlds.
All backend files below live in `<server>/config/linkedhardcore/`, outside the
resettable world directories.

| File | Owner | Purpose |
|------|-------|---------|
| `death-outbox.json` | Fabric | Durable death and victory intents with ACK state preserved across boot and reset |
| `admitted-modifier.json` | Fabric | Generation, run ID and modifier pinned at admission |
| `world-generation.json` | Executor and Fabric | Persistent world identity, use latch and assigned run |
| `modifier.json` | Proxy | Generation-specific assignment and retirement of a particular run |
| `status.json` | Fabric | Heartbeat, real player count, boot, world and retirement acknowledgement |
| `reset.pending.json` | Proxy | Durable expected reset, retained until verified completion |
| `reset.request.json` | Proxy publishes; executor consumes | Request to stop, wipe and prepare a specific generation |

The proxy also persists `plugins/linkedhardcore/current-world.json`, containing
`serverName` and `generationId`, plus the committed run ID and any pending handoff.
Reconnects resume the current run after logout. A proxy restart recovers an ended
run's handoff and keeps its source closed. See [lifecycle recovery](LIFECYCLE_RECOVERY.md).

## World identity and use

```json
{
  "schemaVersion": 2,
  "serverId": "a",
  "generationId": "912df9d6-246a-407f-ac1d-23e9f058a319",
  "completedResetId": "912df9d6-246a-407f-ac1d-23e9f058a319",
  "used": false
}
```

For a reset, `generationId` and `completedResetId` both equal the request ID.
Only the executor creates an unused generation, after completing the wipe with
the JVM stopped. On the first join, Fabric atomically sets `used: true` before
respawning the player. This latch survives logout and ordinary restarts. Java
never clears it. Fabric records the assigned `runId` and remembers when the run
ends. Never copy identity files between worlds.

On a genuinely first container boot, with none of the world/player-data directories
present, the entrypoint creates a unique unused generation without wiping anything.
`completedResetId` is absent. Existing worlds missing metadata are preserved and
classified as used. A non-container executor must establish initial preparation
under the same conditions. Fabric alone conservatively treats missing identity as
an existing used world. Invalid metadata cannot advertise readiness.

## Heartbeat

```json
{
  "schemaVersion": 2,
  "serverId": "a",
  "protocolVersion": 5,
  "installedModifiers": [],
  "state": "ready",
  "playerCount": 0,
  "updatedAt": "2026-10-13T05:00:00Z",
  "bootId": "da2c7322-644f-44fc-9384-3d46019852a2",
  "generationId": "912df9d6-246a-407f-ac1d-23e9f058a319",
  "completedResetId": "912df9d6-246a-407f-ac1d-23e9f058a319",
  "worldUsed": false
}
```

Fabric chooses a new `bootId` for each JVM. Status capture and publication run on
the server thread in order. Atomic replacement uses unique temporary
files. The heartbeat refreshes every second. Both `updatedAt` and file modification
time must be fresh (default maximum age five seconds), and the identity and use
flag must agree with `world-generation.json`.

| State | Meaning |
|-------|---------|
| `ready` | An unused prepared world, with zero players |
| `live` | A used world, possibly empty or awaiting a reset request |
| `resetting` | A request exists and `playerCount` remains the actual online count |

**Set `pause-when-empty-seconds=0` in every backend's `server.properties`.** The
container entrypoint enforces this setting on every boot. Manual installations
must set it too so empty servers continue to publish tick-based heartbeats.

## Retiring a run

After successful transfer and confirmed source evacuation, the proxy publishes
the retirement in `modifier.json`. Logout alone never schedules a wipe.

```json
{
  "generationId": "fc11920a-40c1-439f-a78e-686f9bb51c2f",
  "runId": "dd1f1976-b27a-481a-845b-88860c8950ee",
  "modifier": "none",
  "protocolVersion": 5,
  "state": "RETIRED"
}
```

Fabric acknowledges the assignment with `retiredRunId` only while empty and
only for the generation and run it recognizes. A retirement cannot establish
its own run identity. The proxy waits for a fresh acknowledgement on a used
world before requesting a reset. This first heartbeat is normally `live`.
Once the request exists, Fabric must confirm the same retirement again in
`resetting`. The following example authorizes stopping the old JVM only while
fresh and consistent with all four other records.

```json
{
  "schemaVersion": 2,
  "serverId": "a",
  "protocolVersion": 5,
  "installedModifiers": [],
  "state": "resetting",
  "playerCount": 0,
  "updatedAt": "2026-10-13T04:59:01.123Z",
  "bootId": "7015912b-07d5-4e88-90fa-598e312244f3",
  "generationId": "fc11920a-40c1-439f-a78e-686f9bb51c2f",
  "worldUsed": true,
  "retiredRunId": "dd1f1976-b27a-481a-845b-88860c8950ee",
  "resettingRequestId": "912df9d6-246a-407f-ac1d-23e9f058a319"
}
```

## Reset request and durable expectation

Each proof file contains one JSON object with unique keys. All fields are scalar
except the heartbeat's optional `installedModifiers` array of distinct selector IDs.
Require protocol 5 in both the heartbeat and assignment.
`reset.pending.json` and `reset.request.json` must contain the same object.
All seven fields are mandatory. IDs must be nonblank strings and `requestId`
must differ from `previousGenerationId`. Timestamps use UTC ISO 8601 with `Z`.

```json
{
  "schemaVersion": 2,
  "serverId": "a",
  "requestId": "912df9d6-246a-407f-ac1d-23e9f058a319",
  "requestedAt": "2026-10-13T04:59:00Z",
  "previousGenerationId": "fc11920a-40c1-439f-a78e-686f9bb51c2f",
  "previousBootId": "7015912b-07d5-4e88-90fa-598e312244f3",
  "previousRunId": "dd1f1976-b27a-481a-845b-88860c8950ee"
}
```

The proxy installs its in-memory reset latch under the transfer lock, atomically
writes the durable expectation, then atomically publishes the request. An old
heartbeat cannot cancel the latch during this gap, while the backend is unavailable,
or after a proxy restart. Failed request publication is retried with the same ID.
A conflicting or malformed durable expectation prevents readiness.

If a backend restarts between identity capture and request publication, the proxy
may rebind only `previousBootId` to its replacement boot. This requires a fresh,
empty `resetting` heartbeat confirming retirement of the same previous generation
and run, an empty proxy-side backend, and pending/request files agreeing on every
field except the boot ID. The request ID, previous generation, previous run and
request time stay unchanged. The proxy writes the pending expectation first
and retries interrupted publication with that same reset identity.
Changed worlds, occupied or stale backends, and conflicting
requests never qualify. The executor still requires an exact boot match.

## Executor sequence

1. Check both requests, the current world, assignment and status together.
   Require schema 2 and this server ID on both requests, world and status.
   The used world must have `ended: true` and match `previousGenerationId`. Its durable `runId` must
   match `previousRunId`. Require the exact retirement above, an empty
   `resetting` heartbeat, `worldUsed: true`, matching generation, boot,
   `retiredRunId`, the exact `resettingRequestId` and any `completedResetId`. Reject `resetSupported: false`.
   The heartbeat must be at or after `requestedAt`. To stop a running JVM,
   both heartbeat time and file modification time must be within five seconds
   of the executor clock. Keep clocks synchronized.
2. Save this evidence, stop the JVM and wait for it to exit. Read and validate
   all five files again before deleting anything. Only the heartbeat time may
   advance. An absent status, changed generation, replaced request or conflicting
   assignment blocks deletion even after shutdown. A slow shutdown may age a
   valid final heartbeat past the live freshness window.
3. Delete `world/`, `world_nether/`, `world_the_end/`, `playerdata/`, `stats/`, and
   `advancements/`. Preserve `config/linkedhardcore/`, including `death-outbox.json`,
   and the proxy's persisted state. Retired death reports remain quarantined by generation.
4. Atomically write `world-generation.json` with `used: false` and both identity
   fields equal to the request ID. Remove the previous `status.json`, then remove
   `reset.request.json`. **Retain `reset.pending.json`.**
5. Start the JVM. Fabric loads the identity and publishes its new boot's heartbeat
   only after `SERVER_STARTED`. With `level-seed=` empty, Minecraft chooses a new
   random seed. A deliberately configured fixed seed remains respected.
6. The proxy requires a fresh, empty, unused `ready` snapshot that matches the
   durable world identity, exactly matches the expected request, differs from the
   previous boot and world, and has no remaining request file. It then removes
   `reset.pending.json`, promotes the backend to `READY`, and resumes the wait.

The container implements steps 1–4 in `docker/entrypoint.sh`. Its restart policy
performs step 5. An ID-only `RESET_COMPLETE` message merely triggers file validation.

## Crash recovery

Run one executor and at most one JVM per backend. Each metadata writer must
publish by atomic replacement. Keep admission closed while reset files exist.

| State at startup | Executor action |
|---|---|
| No request, including a pending-only publication | Preserve the world and pending file. Clear stale status before starting Fabric. |
| Leftover request without matching final proof | Preserve the world and both reset files. Clear stale status and let Fabric report its new boot for possible proxy reconciliation. |
| Matching final proof, possibly after a partial wipe | With the old JVM stopped, repeat the checks and finish the wipe. Keep the proof until the new identity commits. |
| Unused world with both generation and completion IDs equal to the agreed request ID | Remove leftover status and request only. Never wipe that generation again. |

For stopped, disposable fixtures, `complete_world_reset "$data_dir"` reads the
same on-disk proof. Running integrations must capture `reset_proof "$data_dir" live`
before shutdown and pass its result as the second argument after the JVM exits.
These checks assume exclusive ownership of the backend directory. They do not
provide a transaction against concurrent manual edits or a power-loss guarantee.

## Upgrading and custom executors

Update the proxy, every backend mod, and the executor together. **Schema 2 now
requires run-specific retirement proof.** Before upgrading, close admission,
back up the worlds and metadata together, and verify any outstanding resets
against the actual ended runs. Resolve old schema-1 requests and earlier schema-2
requests lacking `previousRunId` under their matching versions before cutover.
If ownership is uncertain, preserve the files and investigate with the backend
stopped. Never invent run IDs, delete pending files or mark an existing world
unused to bypass the gate. Ordinary startup preserves existing worlds.
If an upgrade preserves multiple used worlds and has no saved current-world
pointer, choose the intended resumable backend before reopening the proxy.
Write `plugins/linkedhardcore/current-world.json` with its Velocity `serverName`
and the actual `generationId` from its `world-generation.json`. Without that
pointer, bootstrap prefers an occupied backend, then the first used backend in
configured order. After the first join/transfer the pointer is saved automatically.

For different hosts, a future webhook implementation must carry this same request
identity and durable expectation, and expose equivalent verified completion.

## Isolated validation

```sh
./gradlew --no-daemon --max-workers=1 build
bash docker/tests/reset_contract_test.sh
bash docker/tests/proxy_persistence_test.sh
# Optional live check using a cached Fabric installation and a disposable localhost backend
python3 scripts/reset_smoke.py --runtime /path/to/cached/fabric-install
```

The shell tests use temporary files and cover conflicting records, occupancy,
shutdown races, boot rebinding and interrupted completion. The separate smoke
test checks restart preservation, heartbeat freshness after 65 empty seconds,
recovery from a killed disposable JVM with a pending death and no carrier, both
retirement acknowledgements, outbox preservation, sentinel removal, a new boot
and generation, and a changed Minecraft-generated seed. It models prior world
use with the JVM stopped. Unit tests cover player-arrival use persistence,
A-to-B-to-new-A routing, pending-reset races, stale completion, reconnect routing
and concurrent writes.
These checks do not substitute for an in-game player transfer test.
