# Linked-run recovery

The proxy checkpoints the current world and the pending handoff together in
`plugins/linkedhardcore/current-world.json`. This proxy-owned file uses lifecycle
schema 2. The backend files retain reset schema 2 with required retirement and
request acknowledgements.
The old flat `{serverName, generationId}` format remains readable.

The lifecycle records:

- The current Velocity server name, world generation, and committed run ID.
- A pending next-run ID, phase, source generations, selected destination generation,
  source run IDs, the accepted death-counter record and outstanding participant UUIDs.
- Committed source generations and run IDs awaiting retirement acknowledgement.

An accepted death or dragon victory is checkpointed before the proxy publishes its pending transfer,
updates any death counter, ACKs it, or starts a countdown. Victory leaves totals unchanged. If that initial write
fails, the source state is restored and the death can be retried without double counting.
The source remains an ended run until a handoff commits. A proxy restart restores
that pending handoff and the accepted counter record instead of reopening the
source world in survival.

| Phase | Recovery |
|-------|----------|
| Waiting | Re-evaluate unused destinations. Preserve unrelated used standbys. |
| Countdown | On proxy restart, return to waiting and replay preparation. If everybody is offline, commit a verified fresh destination without requiring a plugin-message carrier. An unavailable reservation is released so another fresh destination can be selected. |
| Connecting | On restart, enter recovery and retain the exact reserved destination generation; players may already have entered it. |
| Recovering | Admit only expected reconnects to the held destination. Persist each confirmed session arrival. Even when everyone logs out, any missing participant blocks commit and source retirement. |
| Committing | Restore the accepted counter even if its separate store is unavailable. Retain the journal and retry until the counter is durable, then start the same timer run ID idempotently and persist source-reset cleanup. |

The proxy allows 30 seconds for the connection requests. On partial failure it
retains confirmed arrivals, disconnects players on the held destination and
retries any failed arrival checkpoint. Only outstanding UUIDs need to return
to finish the handoff. A crash before that checkpoint can require more reconnects.

An unreadable, nonregular or invalid timer or counter file blocks startup.
Restore the complete snapshot from a consistent backup before restarting.
Only a verified absent file initializes an empty store.

Only the committed server and generation can end an established run. During
bootstrap the occupied cohort is recorded together with each verified source
assignment. Missing evidence quarantines that source after transfer. Each occupied
source must approve the current token. Arrivals invalidate its approval. A source
that empties no longer holds the group. The proxy checkpoints success before
starting the next timer and persists final cleanup before opening admission.

The timer checkpoint also carries the run ID. Replaying a commit for that same ID
preserves elapsed time. If the timer file belongs to the previous source run, the
committed lifecycle identifies the new epoch and repairs the timer without treating
the source's old ended flag as a death in the new world. During upgrade, an ended
legacy timer with a known current-world pointer is converted into a pending handoff;
an ended run with no world identity blocks routing until its pointer is restored.

Both commit checkpoints must succeed before cleanup can start. Assignment
publication and timer transitions are retryable. Fabric binds the source run
before receiving `RETIRED`. The proxy then waits for a fresh empty heartbeat
with that exact `retiredRunId`. The executor separately requires an empty
`resetting` heartbeat for the exact `resettingRequestId`. Missing/booting status is retried when the source publishes its actual boot
identity. Cleanup remains durable until `reset.pending.json` is published; a source
already changed to another generation is not wiped again.

A connection approved just before a death may finish after connection fan-out starts.
The post-connect handler rejects that late source arrival, with a message to reconnect
into the current run, because it is outside the captured connection futures. Source
arrivals remain rejected during recovery and after retirement; they cannot change
the saved pointer back to the ended world. Before fan-out, source arrivals are put
back into the wait/countdown flow.

The first arrival receives counters through its active `ServerConnection` after
`ServerPostConnectEvent`, avoiding the earlier event where the backend had no
registered carrier. WAIT/PREPARE respawns a dead player through Minecraft's vanilla
`PERFORM_RESPAWN` handler, then spectates the replacement entity. Iteration uses a
snapshot because respawn replaces the player in the server's player list.

## Modifier selection

Velocity persists `currentModifier` and `nextModifier` in `current-world.json`.
A command received before the first login may create this file with only the
next choice. The transfer journal pins a destination modifier when connecting.
A later choice applies to the following fresh world. Backends list selector IDs
in `installedModifiers` in their heartbeats. Velocity atomically writes the
generation, run ID and modifier to `config/linkedhardcore/modifier.json` before routing
players. Fabric reads the assignment during initialization and again during the
login query, before gameplay callbacks. Standbys may initialize without assignments. Login requires a matching generation
and nonblank run ID. Fabric pins the admitted assignment in
`admitted-modifier.json` across restarts until the generation changes.

Modifier hooks query `LinkedHardcoreMod.isModifierActive(String)` dynamically.
The IDs are `manhunt`, `sharedvitals` (Fabric ID `shared_vitals`) and `deathswap`.
The API returns false for all three in vanilla linked mode.

## Backend death-report recovery

The backend's `config/linkedhardcore/death-outbox.json` survives ordinary restarts
and executor world replacement. A companion completion latch is saved only after
its death or victory intent commits. An observed death interrupted by a storage
failure retries in memory. A failed companion proposal must be retried by the caller. Restart replays that exact UUID/generation report when
a player connection is available; ACK loss is safe across proxy restart because
the accepted transfer and counter record were checkpointed before ACK. Retired
backend reports are quarantined, and unscoped legacy wire deaths are refused.
See [protocol durability and upgrade rules](PROTOCOL.md#failure-model-and-upgrade),
including process-crash versus power-loss limits and legacy Manhunt latch recovery.

## Container persistence and upgrade

The default proxy runtime directory is now `/lh/proxy`, inside the named volume.
The image's Velocity install remains `/opt/linkedhardcore/proxy`; startup copies
its executable into the runtime directory. Ordinary restart, image rebuild, and
container recreation therefore retain the lifecycle, timer, and death totals.
Backend reset routines never delete this proxy directory.

**Before recreating an older proxy container**, copy its three state files from
`/opt/linkedhardcore/proxy/plugins/linkedhardcore/` into the volume's
`/lh/proxy/plugins/linkedhardcore/`:

- `current-world.json`
- `run-timer.json`
- `death-counters.json`

Copy a consistent snapshot with the old proxy stopped. Keep the old container until
the backup has been verified. The entrypoint imports old-location state when it is
still available and no volume copy exists; a fresh replacement image cannot recover
the removed container's writable layer. Existing volume state always takes precedence.
Do not delete the volume during this upgrade. If no current-world file exists and
multiple used worlds are preserved, select the intended resumable backend as described
in [the reset contract](RESET_CONTRACT.md).

Update the proxy, all backend components and the executor together. Preserve
backups of all worlds, proxy state, assignment and journal files. Stop older
versions only after outstanding transfers and resets finish. The schema-1
modifier journal with `retirementRuns` can be imported only after all transfers
and cleanup have drained. Check existing assignments against the persisted
generation, run and modifier with the stack stopped. Protocol 5 rejects
unversioned assignments. Preserve any inconsistent history for reconciliation. A schema-1
`CONNECTING` or `RECOVERING` record lacks participant evidence and blocks
startup until reconciled. Legacy cleanup without a source run ID remains
parked. Invalid history or conflicting metadata requires repair from verified
state. Never erase the journals to force a restart.

A participant whose original connection failed must reconnect with the same
account. An interrupted proxy may require all participants to reconnect.
Players already on the destination stay protected. If an account is unavailable,
preserve both worlds and investigate the outstanding UUIDs in `current-world.json`.

```sh
bash docker/tests/proxy_persistence_test.sh
bash docker/tests/reset_contract_test.sh
./gradlew --no-daemon --max-workers=1 build
```

The storage fixture models replacement of the image directory while retaining the
same volume. It does not claim a real Docker recreation or live multiplayer test.
