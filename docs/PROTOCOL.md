# Protocol: Fabric mod ↔ Velocity plugin

This document is the single source of truth for the plugin-messaging wire
protocol between the Linked Hardcore Fabric mod and the Linked Hardcore Velocity
plugin. Both codebases implement this byte layout **independently** (they have
zero compile-time coupling), so any change here MUST be mirrored in both:

- `fabric-mod/src/main/java/dev/linkedhardcore/fabric/net/Protocol.java`
- `velocity-plugin/src/main/java/dev/linkedhardcore/velocity/net/Protocol.java`

## Channel

| Field  | Value              |
|--------|--------------------|
| Name   | `linkedhardcore:main` |
| Identifier (Fabric) | `Identifier.fromNamespaceAndPath("linkedhardcore", "main")` |
| Identifier (Velocity) | `MinecraftChannelIdentifier.from("linkedhardcore:main")` |

The channel is registered on the proxy's `ChannelRegistrar`; without that the
proxy does not fire `PluginMessageEvent` for it.

## Transport & framing

- Direction is defined by Minecraft's custom-payload semantics:
  - **Mod → proxy** (`WORLD_PLAYER_DIED`, `DRAGON_VICTORY`, `RESET_COMPLETE`, `TRANSFER_READY`): clientbound
    custom payload (registered in `PayloadTypeRegistry.clientboundPlay()`).
  - **Proxy → mod** (`PREPARE_TRANSFER`, `WAIT_FOR_SERVER`, `WORLD_ACK`, `COMPLETION_ACK`, `DEATH_COUNTERS`, `RUN_TIMER`): serverbound custom
    payload (registered in `PayloadTypeRegistry.serverboundPlay()`).
- The proxy intercepts these at `PluginMessageEvent`; `getData()` returns the
  raw frame bytes exactly as described below. On the Fabric side the payload is a
  raw-byte passthrough (`LinkedHardcorePayload`) so the frame bytes are untouched.
- The proxy sets `ForwardResult.handled()` for any message on this channel so
  nothing leaks onward to the actual client, and it only accepts messages whose
  source is a backend `ServerConnection` (a client can't impersonate the proxy).

## Common encoding

| Type   | Encoding |
|--------|----------|
| opcode | 1 byte |
| UUID   | 16 raw bytes, big-endian: 8-byte most-significant half then 8-byte least-significant half |
| string | Minecraft varint (7 bits/byte, high bit = continuation) length, then UTF-8 bytes |

Fixed-width integers are big-endian. Use canonical nonnegative VarInts, strict
UTF-8, nonblank strings and exact frame lengths. Duplicate counter UUIDs are
invalid. The shared examples in `v4-frames.txt` exercise all three readers.
Legacy unscoped PREPARE (0x02) and READY (0x05) have no gameplay effect.

## Messages

> All players on both backends form a **single linked life pool** — there are no
> groups, so the messages carry no group identifier.

### `PLAYER_DIED` — opcode `0x01` (mod → proxy)

Legacy unscoped death. The decoder still recognizes this layout, but the proxy
message listener refuses it without ACK, counting, transfer, or reset. A delayed
frame cannot prove which world ended. Update old senders; current mods send
`WORLD_PLAYER_DIED` below.

```
byte[1]   opcode = 0x01
byte[16]  playerUuid (the player who died)
```

Proxy behaviour for **world-scoped** deaths (`TransferHandler#onPlayerDied`):
1. Checkpoints the ended world, pending transfer, and accepted death before replying `WORLD_ACK`.
   A rejected checkpoint or missing world identity receives no ACK and can be retried.
2. Records the proxy-authoritative death total and broadcasts `DEATH_COUNTERS`. The
   accepted record stays in the lifecycle journal until the counter store is durable.
3. Includes every occupied backend in one transfer; if no empty `READY` backend exists,
   sends `WAIT_FOR_SERVER` and holds the transfer pending.
4. After matching replies from the occupied sources, durably capture the players
   on those sources and reserve the exact destination under `HOLD`.
5. Confirm arrivals, empty sources, counters, timer and final lifecycle checkpoint
   before opening the new world. The [reset contract](RESET_CONTRACT.md) requires
   separate retirement evidence before any wipe.

### `PREPARE_TRANSFER` — opcode `0x0d` (proxy → backend)

```
byte[1]   opcode = 0x0d
byte[16]  transferToken
```

Every reservation gets a new UUID, including retargets and countdown recovery.
The proxy retries with the same UUID at two-second intervals. A duplicate keeps
the original deadline. Each backend requires its current `ENDED` assignment
and matching UUID before spectating the group and starting the countdown.
The retired one-byte opcode `0x02` has no authority.

### Shared assignment

Velocity atomically publishes `modifier.json` beside the heartbeat. It contains
`protocolVersion: 5`, `generationId`, `runId`, `modifier` (one of `none`, `manhunt`,
`sharedvitals` or `deathswap`), `state` and an optional
UUID `transferToken` only for `ENDED` during a countdown. The run ID is stable
for a world generation. Only `ACTIVE` permits play. `HOLD` protects arrivals,
`ENDED` freezes sources and `RETIRED` follows durable group commit. A backend
must already have recorded the run before it can attest retirement.
Each backend advertises `protocolVersion: 5` in its heartbeat. Fabric lists
`installedModifiers` there and validates the assignment at login. An absent or
mismatched protocol version blocks routing or admission. Upgrade all components together. The optional server plugin never authorizes
a reset and reports `resetSupported: false`.

### `RESET_COMPLETE` — opcode `0x03` (mod → proxy)

Legacy best-effort hint that asks the proxy to re-read the backend files. It
contains no generation identity and cannot independently prove reset completion.

```
byte[1]   opcode = 0x03
varint    serverId (e.g. "a" or "b")
```

The proxy resolves `serverId` → velocity server name and revalidates the backend's
files before accepting readiness.

> Note: this message is best-effort. When a freshly-reset server has zero players
> there is no live connection carrying our channel, so the message may not arrive.
> The proxy polls and validates the complete schema-2 reset/world identity as the
> reliable path (see `RESET_CONTRACT.md`).

### `ACK` — opcode `0x04` (proxy → mod)

Legacy reply to `PLAYER_DIED`. It cannot acknowledge a scoped event.

```
byte[1]   opcode = 0x04
byte[16]  playerUuid (the player from the PLAYER_DIED being acked)
```

### `WORLD_PLAYER_DIED` — opcode `0x09` (mod → proxy)

Updated mods report and retry a death with its world generation:

```
byte[1]   opcode = 0x09
byte[16]  playerUuid
varint    generationId UTF-8 byte length
byte[]    generationId UTF-8 bytes
```

The generation is nonblank, at most 32,767 characters, and must match the backend's
durable identity. Malformed or trailing data is rejected. Missing identity or a
failed lifecycle checkpoint leaves the event unacknowledged. Retries for an accepted
source world are acknowledged without recounting. Delayed events from retired or
replaced generations cannot end the new run, including after proxy restart.
An event from the destination while the previous handoff is still active waits
unacknowledged until that handoff commits.

### `WORLD_ACK` — opcode `0x0a` (proxy → mod)

```
byte[1]   opcode = 0x0a
byte[16]  playerUuid
varint    generationId UTF-8 byte length
byte[]    generationId UTF-8 bytes
```

Only an ACK matching both the pending player's UUID and generation, with that
generation still current on the receiving backend, removes a durable event.
Removal itself is atomic and precedes forgetting it. A legacy `ACK` cannot clear
a world-scoped event; an ACK for a retired generation cannot clear anything.

### Dragon victory and completion ACK

The optional companion API `LinkedHardcoreMod.prepareRunCompletion(UUID player, String reason)`
accepts `dragon_victory` on the server thread. It returns the current generation
after atomic persistence to `config/linkedhardcore/death-outbox.json` and throws
on failure. The first committed death or victory owns this generation. Later
hooks cannot change its type or owner, including after ACK and restart.
Fabric closes play locally before delivery and spectates players on the next tick.
A matching ACK stops retrying but retains the end marker for late joins. The backend sends
`0x0b` followed by the UUID and generation string, retrying over an available
carrier until the matching `0x0c` ACK with the same fields arrives. The durable
acknowledgement prevents duplicate preparation in that generation. The proxy
checkpoints the handoff before ACK and leaves death counters untouched.

### `TRANSFER_READY` — opcode `0x0e` (backend → proxy)

```
byte[1]   opcode = 0x0e
byte[16]  transferToken
```

A backend retries the matching reply after the deadline while the group is
protected. Velocity checks the current reservation, reporting source generation
and destination. Old tokens, legacy `0x05` replies and frames of any other length
are ignored. Admission at the destination remains gated until group commit.

### `WAIT_FOR_SERVER` — opcode `0x06` (proxy → mod)

Valid only for an `ENDED` assignment without a token. No destination is ready yet, so the mod should keep
everyone in spectator and show "Waiting for available server" until a server
becomes ready (the proxy then sends `PREPARE_TRANSFER`).

```
byte[1]   opcode = 0x06
```

### `DEATH_COUNTERS` — opcode `0x07` (proxy → mod)

Broadcast after an accepted death and sent when a player joins a backend. The proxy
persists these totals outside resettable world directories; the Fabric mod renders
the snapshot in the sidebar. The proxy sends at most 128 rows, reserving
up to 112 slots for online players, even though the decoder accepts larger lists.

```
byte[1]   opcode = 0x07
varint    counterCount (0–10,000)
repeat counterCount times:
  byte[16] playerUuid
  varint   playerName UTF-8 length
  byte[]   playerName UTF-8 bytes
  varint   deaths
```

### `RUN_TIMER` — opcode `0x08` (proxy → mod)

Sent once per second to occupied configured backends and immediately on joins,
disconnects, accepted deaths or victories, and successful transfers. The Fabric mod displays
the shared run time above the player death totals without using the action bar.

```
byte[1]   opcode = 0x08
byte[8]   elapsedMillis (non-negative signed long, big-endian)
byte[1]   ended (0 = current run, 1 = ended by a death or victory)
```

The frame must be exactly ten bytes, with an ended flag of 0 or 1. The proxy
measures elapsed play with a monotonic clock, pauses when no linked players are
online, and persists snapshots in `run-timer.json`. A restored timer stays paused
until a player joins; downtime is excluded. A death or victory freezes the duration, and only
a successfully completed transfer resets it to zero. Duplicate deaths and failed
transfers do not reset the timer.

## Reliability / failure detection

`ServerPlayNetworking#send` does **not** verify the receiving side registered the
channel — a misconfigured channel fails silently. To avoid a silent black hole:

- Before sending, the mod atomically commits the deceased UUID and generation to
  `config/linkedhardcore/death-outbox.json`, outside resettable worlds. Schema 1
  records `protocolVersion: 5`, `serverId`, and a `deaths` list of
  `{playerUuid, generationId}`. The event identity is `(backend, generation, player)`;
  encoding it again produces exactly the same `0x09` bytes. A world generation has
  one linked-run termination, so repeated reports for a player in that world are
  the same event, rather than separate deaths to count.
- `LinkedHardcoreMod.preparePlayerDeath(UUID)` is the companion API. It returns the
  committed generation without sending. Manhunt calls it **before** saving its
  completed runner and transfer latch, in either death-listener order. If a
  companion death or victory write fails, the call throws without triggering
  spectator mode or automatic replay. The caller decides whether to retry.
  A successful proposal closes play locally before network delivery.
- An ordinary Fabric AFTER_DEATH event has already happened. The first such
  death closes play immediately. If its write fails, Fabric retains the victim
  in memory and retries once per second, sending only after the journal commits.
  Repair storage before restarting. A crash during the outage can lose the
  uncommitted event and requires manual reconciliation.
- The outbox is validated on construction. Its `terminal` field stores the event,
  victory flag and ACK flag. A single writer updates its cached event after atomic
  commits. The backend periodically revalidates the journal. Legacy `run-completion.json` is imported for the
  matching generation, retaining the old victory-first replay order if both old
  journals contain reports. Preserve both files and reconcile ambiguous upgrades.
  A fresh messenger after JVM restart immediately retries pending current-generation
  reports over a current player connection. The deceased player's replacement is
  preferred, but any connected player on that backend may carry the original frame.
  With no carrier, nothing is removed or marked sent; reconnect enables retry.
- After a send, tick retries wait `ackTimeoutSeconds` (default 10). Only send times
  are volatile. A matching ACK atomically marks the event acknowledged
  and removes pending deaths for that generation. The terminal record survives restart.
- Proxy acceptance checkpoints source generations and the absolute accepted death
  count in `current-world.json` before ACK or transfer. Pending-source replays ACK
  without recounting; recovery restores that absolute count, including when the
  separate counter save failed. Commit retains the journal until the count is saved.
  After commit, source cleanup/reset expectations or a different on-disk generation
  reject/ACK retired reports without ending the destination's run.
- Reports for retired generations remain quarantined in the backend journal and
  are never sent into the replacement world. Do not delete journals to force a reset.
  Invalid schema, missing identity, a foreign server ID, or persistence failure
  fails closed. The journal is limited to 1 MiB; refusing an additional intent
  preserves all committed entries and prevents its caller's completion latch/send.
  Unpublished temporary files are never used as recovery input.

### Failure model and upgrade

The guarantee covers backend/proxy **process crashes**, lost/duplicate plugin
messages, and ordinary restarts with completed file replacements retained. It
assumes one JVM owns each backend directory, matching world-generation metadata,
and local filesystems with atomic replacement. The outbox refuses non-atomic
replacement. File writes close before rename; neither this outbox nor the existing
proxy lifecycle/counter stores provides an end-to-end file+directory fsync
protocol. **Power loss, disk corruption, independent/partial backup rollback,
manual journal removal, and resetting a running world are outside this guarantee.**

Update the proxy, executor, backend and all companion mods together. First drain
handoffs and resets using the old stack. Back up all worlds and journals together.
Reconcile prior assignments offline against the generation, run ID, modifier,
admission pin and lifecycle. A legacy assignment cannot grant v5 admission.
Preserve ambiguous state for operator recovery. An old Manhunt runner-death latch without
`linked_death_generation` does not prove whether the report was lost or ACKed:
new Manhunt rejects startup, preserving the world for explicit operator
reconciliation of its completion and proxy lifecycle/counter journals. Never
invent a generation, clear the latch, or relabel the source fresh. Old standalone
saves without a pending linked runner death remain readable. A proxy lifecycle
missing source-generation identities is also rejected by its existing loader.

A single ack round-trip therefore proves **both** directions are healthy:
- mod→proxy (payload registered in `clientboundPlay`; channel in proxy `ChannelRegistrar`)
- proxy→mod (payload registered in `serverboundPlay`; proxy's send path works)

## Versioning

Opcodes are stable and must never be reused for a different message. If the
protocol changes incompatibly, bump a `PROTOCOL_VERSION` constant on both sides
and document it here.

All three implementations use **protocol 5**. Both previous variants called
themselves v4 but used different assignment and retirement rules. The version
appears in the heartbeat and assignment. The scoped v4 frame bytes stay the
same, including the UUID on PREPARE and READY. Legacy unscoped frames cannot
authorize a transfer. Schema-1 v3 and v4 death journals remain readable and
upgrade on the next successful write.
