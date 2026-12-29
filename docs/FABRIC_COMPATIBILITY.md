# Fabric compatibility validation

The recorded startup, GameTest and release evidence below predates the v4
recovery changes. Those checks need a fresh run before making any v4 runtime
claims. Use matching proxy and backend builds and configure the server ID
before booting.

## 26.4 and 26.4.1 ports, 2026-12-27

These ports retain the 26.2 default, 26.3 support and durable death delivery
from `f8c4b65`. The same production Java sources and Velocity plugin work across
the build matrix. The [installation table](../README.md#version-matrix) lists
the matching dependencies. The new JARs have exact Minecraft predicates so that
one cannot load in place of the other.

### Release evidence

Mojang's [manifest](https://piston-meta.mojang.com/mc/game/version_manifest_v2.json)
identifies both versions as releases for Java 25. Server downloads matched the
SHA-1 values below. The game JARs report different protocol numbers.

| Game metadata | Protocol | Server SHA-1 | Fabric API release |
|---------------|---------:|--------------|--------------------|
| [26.4](https://piston-meta.mojang.com/v1/packages/939140a66838424aa7b3e2e2457bdfba2577f29c/26.4.json) | 778 | `61082a6d523bb729ae1e775a0c3c74bdee576c27` | [0.169.4+26.4](https://modrinth.com/mod/fabric-api/version/7GNp109z) |
| [26.4.1](https://piston-meta.mojang.com/v1/packages/2e78ccd27d8b41f8450ba452a9d47689ee544578/26.4.1.json) | 779 | `20079a472e74225dc17f924ae69eb7710b372f58` | [0.170.1+26.4.1](https://modrinth.com/mod/fabric-api/version/PBs6hru1) |

Both [Fabric Maven](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml)
API JARs matched their published release hashes. Both declare Loader `>=0.20.0`,
Java `>=25` and Minecraft `~26.4-`. [FabricProxy-Lite 2.13.0](https://modrinth.com/mod/fabricproxy-lite/version/ghr5GlmJ)
requires Loader `>=0.20.1`, API `>=0.169.2+26.4` and Minecraft `>=26.4`.
Fabric lists Loader 0.20.1 as stable for both
[26.4](https://meta.fabricmc.net/v2/versions/loader/26.4) and
[26.4.1](https://meta.fabricmc.net/v2/versions/loader/26.4.1).
Loom warns about the leading `v` in Modrinth's Maven coordinates. The embedded
forwarders match the published SHA-512 hashes for 2.12.0 and 2.13.0 and declare
numeric versions in their own metadata.

Loom 1.17.21 failed parsing Minecraft 26.4's LWJGL version `3.4.3-mojang`.
The build uses [Loom 1.20.2](https://maven.fabricmc.net/net/fabricmc/fabric-loom/1.20.2/fabric-loom-1.20.2.module)
and Gradle 9.9.4. The wrapper pins the distribution SHA-256.

### Local checks

The package script runs Gradle with one worker and checks the installable JAR.
Run the [build commands](../README.md#building) sequentially. Local validation
used OpenJDK 25.0.5.1 and a private Gradle cache.

| Target | Fabric JUnit | JAR checks | Headless mod GameTests | Fabric JAR SHA-256 |
|--------|-------------:|-----------:|-----------------------:|--------------------|
| 26.2 | 33 | 5 | 3 | `17363c2724b23ed846b7756846512a13a130f814369f1e1fe24f0bdd22c0c4dc` |
| 26.3 | 33 | 5 | 3 | `0fc22e856df80b7a3f18304064e66b7df82c70b4869704c61235a8617c6eb1b5` |
| 26.4 | 33 | 5 | 3 | `7de4425e819bbfa7dbeef09baf836e4afaa689850a6aecbd6cdc3b348304d3f5` |
| 26.4.1 | 33 | 5 | 3 | `e8dfb3b6fa423c4719585662c3ac6dad174ec557e9ccf625d9d588ee4332ce1a` |

All listed checks passed. The shared Velocity suite passed 73 tests and
Gradle reused that result across targets. Both shell fixtures and all three
Python container checks passed. The JAR checker rejected all 12 incorrect
pairings of the four targets. Gradle rejected 26.4.2 and mismatched 26.4
overrides for the Loader, API and bundled forwarder. JUnit checked the
predicates against the actual game on
the classpath, exercised Velocity messages against Minecraft's scoreboard and
verified the waiting, spectator and transfer-ready sequence.

Fabric Installer 2.0.1 created disposable server installations with the
packaged JARs and matching external Fabric API. Each ordinary launch initialized
the mod and stopped at the EULA prompt with no world. Separate headless
GameTest runs used disposable worlds and the Fabric GameTest API from each
matching API POM. The local fixture covered an embedded player's death, durable
outbox deduplication, vanilla respawn, spectator waiting, one transfer signal
and return to survival. It also checked the sidebar, timer, stale score cleanup
and a byte-for-byte payload round trip. The counts exclude vanilla's control
test. These extra fixtures and reports are local under `.test-server/compat/`
and are outside the CI workflow.

[Velocity 4.4.1 build 1](https://fill.papermc.io/v3/projects/velocity/versions/4.4.1/builds)
matched PaperMC's stable build SHA-256. Its protocol table includes 776 through
779. A disposable loopback proxy loaded the plugin, initialized two unavailable
test backends, answered `lh status` and shut down cleanly. Velocity 4.0.0's
protocol table ends at 26.2. The existing Docker image remains pinned to that
pair.

No live servers, real client joins, end-to-end proxy transfers, Docker
deployments or release workflows were exercised.

### Release packaging follow-up

For the release workflow, the same four targets were rebuilt with a local
sample version of `0.1.42`. All 33 Fabric tests per target and the 73 shared
Velocity tests passed. A sixth package check now verifies the Velocity plugin
entry point and version against the Fabric JAR. The five staged JARs contained
matching descriptor and manifest versions. A disposable Velocity 4.4.1 proxy
loaded the versioned plugin and answered `lh status`. The default 26.2 build
still generated the original `0.1.0` paths used by Docker.

Local tests used a simulated GitHub CLI to exercise first publication, reruns,
interrupted draft uploads, conflicting tags, missing or corrupt assets and
the main-branch guard. These checks did not create a tag or GitHub Release.

## Historical validation for 26.2 and 26.3, 2026-10-24

Validated locally on 2026-10-24 with the exported JDK 25.0.5+8. This extends
`1cfea6be9fe04cc2b24765b33ec333382f936a21` on `codex/development`.

### Targets and source evidence

| Minecraft | Fabric API | Loader | Java | Artifact Minecraft predicate |
|-----------|------------|--------|------|------------------------------|
| 26.2 (default) | 0.156.0+26.2 | 0.19.3 | 25 | `~26.2` |
| 26.3 | 0.165.0+26.3 | 0.19.3 | 25 | `~26.3` |

The [official Fabric Maven metadata](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml)
contains stable `0.165.0+26.3`. Inspection of the downloaded API JARs' own
`fabric.mod.json` found:

- [0.165.0+26.3](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/0.165.0+26.3/fabric-api-0.165.0+26.3.jar):
  Loader `>=0.19.3`, Java `>=25`, Minecraft `~26.3-`.
- [0.156.0+26.2](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/0.156.0+26.2/fabric-api-0.156.0+26.2.jar):
  Loader `>=0.18.4`, Java `>=25`, Minecraft `~26.2-`.

The existing Loader 0.19.3 pin satisfies both minima and is listed for 26.3 by
[Fabric's loader metadata](https://meta.fabricmc.net/v2/versions/loader/26.3).
Mojang's official release metadata for
[26.2](https://piston-meta.mojang.com/v1/packages/bdfd9856166b7171857c491f15479762f3abda99/26.2.json)
and [26.3](https://piston-meta.mojang.com/v1/packages/61fff1316bd50312624a858bbb5eb18fa45208ed/26.3.json)
requires Java 25. No separate mappings dependency is needed.

Inspection with `javap` of the actual Loom 26.3 mapped game JAR and Fabric API
nested modules verified `ServerPlayer.gameMode`/`setGameMode`, scoreboard APIs,
`ServerLivingEntityEvents.AfterDeath`, lifecycle/tick events, payload registries
and `ServerPlayNetworking` signatures used here. Inspection of the 26.3 vanilla
`handleClientCommand` bytecode confirmed that the dead-player respawn path
replaces `connection.player`, resets position and restarts the client load timer.
Both target compilations then checked all production and test API references.
No production Java, Velocity, protocol, FabricProxy-Lite, or Docker change was
required. Bundled FabricProxy-Lite 2.12.0 declares Minecraft `>=26.1`, Loader
`>=0.18.5`, API `>=0.144.3+26.1`, and Java `>=25`.

### Regression sequence and results

Before implementation, `scripts/check_fabric_jar.py` ran against the existing
built JAR: the 26.3 contract failed its Minecraft predicate and API minimum
checks (2 failures of 5 tests); the 26.2 contract failed its Minecraft range
check (1 failure of 5). The implementation selects a complete tuple and expands
target-specific metadata. JUnit additionally evaluates these predicates using
Fabric Loader against the actual mapped Minecraft version on the classpath,
rejecting the other target, older targets, future minor lines and dependencies
below the minima.

Final commands ran sequentially in this checkout:

```sh
bash scripts/package_target.sh 26.3
bash scripts/package_target.sh 26.2
bash docker/tests/reset_contract_test.sh
bash docker/tests/proxy_persistence_test.sh
python3 docker/tests/proxy_config_test.py
python3 docker/tests/build_prerequisites_test.py
```

Each package command invokes Gradle `build --no-daemon --max-workers=1` with its
Minecraft property, then checks the installable JAR and its nested forwarder.
26.3 has separate Fabric outputs under `fabric-mod/build/26.3/`. The default
26.2 path is retained for Docker. Both builds resolved Loom 1.17.21 from the
existing 1.17-SNAPSHOT declaration.

| Check | Tests | Failures / errors / skipped |
|-------|------:|----------------------------|
| Fabric 26.2 JUnit | 31 | 0 / 0 / 0 |
| Fabric 26.3 JUnit | 31 | 0 / 0 / 0 |
| Velocity JUnit | 73 | 0 / 0 / 0 |
| 26.2 installable JAR | 5 | 0 / 0 / 0 |
| 26.3 installable JAR | 5 | 0 / 0 / 0 |
| Docker proxy configuration Python | 2 | 0 / 0 / 0 |
| Docker build prerequisites Python | 1 | 0 / 0 / 0 |
| GameTests | 0 | Not configured or run |

Velocity tests executed in the initial full 26.3 build; subsequent builds reused
the successful unchanged result. The two shell fixture suites passed on disposable
directories. Gradle configuration also correctly rejected unsupported target
26.4 and a 26.3 target paired explicitly with API 0.156.0+26.2. Shell syntax,
workflow YAML parsing and `git diff --check` passed.

### Installable artifacts and EULA-gated loading

| Artifact | SHA-256 |
|----------|---------|
| `fabric-mod/build/libs/fabric-mod-0.1.0.jar` | `7425e9ed22b6cf7082fc179129d418c15d8ed663c8088b5be6befeda3bb422da` |
| `fabric-mod/build/26.3/libs/fabric-mod-mc26.3-0.1.0.jar` | `4f33831d3ea1af3d8743ac6b44630e3b82388282dec11b0f10e1f5cbc57be308` |
| `velocity-plugin/build/libs/velocity-plugin-0.1.0.jar` | `d592933404ab49011a0f2c390278b0011222f89a76b38b22c19f0cf50323d269` |

Fabric installer 1.1.2 created two disposable installations under
`.test-server/compat/install-26.2` and `install-26.3`, each with Loader 0.19.3,
the matching packaged JAR and matching external Fabric API. Both launched with
`java -Xmx1G -jar fabric-server-launch.jar nogui`, resolved the nested forwarder,
initialized Linked Hardcore and exited successfully at Minecraft's EULA gate.
Both retained `eula=false` and created no world directory. This checks loading,
mod initialization and startup mixin application; it is not a running-server
or connected-client test.

Local build logs, red-test evidence, official metadata, API inspection output,
installer/launch logs and disposable installations are retained under the
ignored `.test-server/compat/`. JUnit XML is in each module's build directory.

No deployment, live server/world access, reset smoke, connected-client gameplay,
multiplayer transfer or client display validation was performed. GitHub Actions
has not been observed running this new workflow. No release is published by it.
