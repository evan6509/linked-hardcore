package dev.linkedhardcore.velocity.routing;

import com.google.gson.Gson;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import dev.linkedhardcore.velocity.config.PluginConfig;
import dev.linkedhardcore.velocity.death.DeathCounterBroadcaster;
import dev.linkedhardcore.velocity.death.DeathCounterState;
import dev.linkedhardcore.velocity.model.ServerState;
import dev.linkedhardcore.velocity.model.ServerStatus;
import dev.linkedhardcore.velocity.net.Protocol;
import dev.linkedhardcore.velocity.reset.FileResetSignaller;
import dev.linkedhardcore.velocity.reset.ResetRequest;
import dev.linkedhardcore.velocity.reset.ResetSignaller;
import dev.linkedhardcore.velocity.status.BackendSnapshot;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Routes the one shared life pool through a safe transfer lifecycle.
 *
 * <p>Only one linked-life transfer may be active at a time. A transfer is held
 * while no destination is ready, then every occupied backend is put into the
 * same spectator/countdown flow. The vacated worlds are reset only after every
 * requested Velocity connection succeeds and every source backend is empty.
 */
public final class TransferHandler {

    private static final Gson GSON = new Gson();
    private final ProxyServer proxy;
    private final PluginConfig config;
    private final Map<String, ServerStatus> servers;
    private final ResetSignaller resetSignaller;
    private final Logger logger;
    private final DeathCounterState deathCounters;
    private final Consumer<DeathCounterState> persistDeathCounters;
    private final Runnable onRunEnded;
    private final Consumer<String> onNewRun;

    private final Object transferLock = new Object();
    private PendingTransfer pending;
    private Map<String, BackendSnapshot> sweep;
    private boolean namesDirty;

    private final Map<String, ResetRequest> pendingResets = new HashMap<>();
    private final Set<String> publishingResets = new LinkedHashSet<>();
    private final Map<String, String> consumedGenerations = new HashMap<>();
    private final Map<String, String> retirementRuns = new LinkedHashMap<>();
    private final Map<String, String> resetAfterTransfer = new LinkedHashMap<>();
    private final Path currentWorldFile;
    private CurrentWorld currentWorld;
    private String currentRunId;
    private static final Set<String> MODIFIERS = Set.of("none", "manhunt", "sharedvitals", "deathswap");
    private String currentModifier;
    private String nextModifier;
    private record Assignment(String generationId, String runId, String modifier) { }

    public void refreshName(Player player) {
        synchronized (transferLock) {
            var previous = deathCounters.lookup(player.getUniqueId());
            if (previous == null || previous.playerName().equals(player.getUsername())) return;
            var updated = deathCounters.ensurePlayer(player.getUniqueId(), player.getUsername());
            if (pending != null && pending.deathCounter != null
                    && pending.deathCounter.playerUuid().equals(updated.playerUuid())) pending.deathCounter = updated;
            namesDirty = !saveDeathCountersLocked();
        }
        broadcastCounters();
    }

    private void captureAssignment(PendingTransfer transfer, String name, String generation) {
        Path path = Path.of(config.backendServers().get(name).statusFile()).resolveSibling("modifier.json");
        try {
            var raw = GSON.fromJson(Files.readString(path), com.google.gson.JsonObject.class);
            Assignment a = GSON.fromJson(raw, Assignment.class);
            if (a == null || !GSON.toJsonTree(a).equals(raw) || !generation.equals(a.generationId)
                    || a.runId == null || a.runId.isBlank() || a.modifier == null || !MODIFIERS.contains(a.modifier)
                    || (currentWorld != null && currentWorld.serverName.equals(name)
                        && !(currentRunId == null ? generation : currentRunId).equals(a.runId)))
                throw new IOException("Unmatched assignment");
            transfer.sourceRuns.put(name, a.runId);
        } catch (IOException | com.google.gson.JsonParseException e) {
            logger.warn("No verified run assignment for {}. Preserve source for operator recovery.", name, e);
        }
    }

    /** Selection changes share the connection lock, so a group always arrives with one choice. */
    public String modifier(String choice) {
        synchronized (transferLock) {
            if (!"status".equals(choice)) {
                if (!MODIFIERS.contains(choice)) return "Choose manhunt, sharedvitals, deathswap, none or status.";
                String previous = nextModifier;
                nextModifier = choice;
                try {
                    checkpointLifecycle();
                } catch (IllegalStateException e) {
                    nextModifier = previous;
                    throw e;
                }
            }
            String active = currentModifier == null ? "none" : currentModifier;
            String upcoming = nextModifier == null ? "automatic" : nextModifier;
            return "Current modifier: " + active + ". Next fresh run: " + upcoming + ".";
        }
    }

    private String resolveModifier(BackendSnapshot world, String requested) {
        Set<String> installed = world.installedModifiers();
        if (requested == null) {
            return installed != null && installed.size() == 1 ? installed.iterator().next() : "none";
        }
        return requested;
    }

    private boolean publishModifier(String name, BackendSnapshot world, String mode, String runId) {
        if (!MODIFIERS.contains(mode) || (!"none".equals(mode)
                && (world.installedModifiers() == null || !world.installedModifiers().contains(mode)))) {
            logger.error("[linkedhardcore] Modifier {} is unavailable on {}", mode, name);
            return false;
        }
        Path path = Path.of(config.backendServers().get(name).statusFile()).resolveSibling("modifier.json");
        String json = GSON.toJson(new Assignment(world.generationId(), runId == null ? world.generationId() : runId, mode));
        try {
            if (!Files.exists(path) || !Files.readString(path).equals(json)) FileResetSignaller.writeAtomic(path, json);
            return true;
        } catch (IOException e) {
            logger.error("[linkedhardcore] Cannot publish modifier for {}", name, e);
            return false;
        }
    }

    public TransferHandler(ProxyServer proxy, PluginConfig config,
                           Map<String, ServerStatus> servers, ResetSignaller resetSignaller, Logger logger) {
        this(proxy, config, servers, resetSignaller, logger, new DeathCounterState(), ignored -> { });
    }

    public TransferHandler(ProxyServer proxy, PluginConfig config,
                           Map<String, ServerStatus> servers, ResetSignaller resetSignaller, Logger logger,
                           DeathCounterState deathCounters, Consumer<DeathCounterState> persistDeathCounters) {
        this(proxy, config, servers, resetSignaller, logger, deathCounters, persistDeathCounters,
            () -> { }, () -> { });
    }

    public TransferHandler(ProxyServer proxy, PluginConfig config,
                           Map<String, ServerStatus> servers, ResetSignaller resetSignaller, Logger logger,
                           DeathCounterState deathCounters, Consumer<DeathCounterState> persistDeathCounters,
                           Runnable onRunEnded, Runnable onNewRun) {
        this(proxy, config, servers, resetSignaller, logger, deathCounters, persistDeathCounters,
            onRunEnded, onNewRun, null);
    }

    public TransferHandler(ProxyServer proxy, PluginConfig config,
                           Map<String, ServerStatus> servers, ResetSignaller resetSignaller, Logger logger,
                           DeathCounterState deathCounters, Consumer<DeathCounterState> persistDeathCounters,
                           Runnable onRunEnded, Runnable onNewRun, Path currentWorldFile) {
        this(proxy, config, servers, resetSignaller, logger, deathCounters, persistDeathCounters,
            onRunEnded, ignored -> onNewRun.run(), currentWorldFile);
    }

    public TransferHandler(ProxyServer proxy, PluginConfig config,
                           Map<String, ServerStatus> servers, ResetSignaller resetSignaller, Logger logger,
                           DeathCounterState deathCounters, Consumer<DeathCounterState> persistDeathCounters,
                           Runnable onRunEnded, Consumer<String> onNewRun, Path currentWorldFile) {
        this.currentWorldFile = currentWorldFile;
        this.proxy = proxy;
        this.config = config;
        this.servers = servers;
        this.resetSignaller = resetSignaller;
        this.logger = logger;
        this.deathCounters = deathCounters;
        this.persistDeathCounters = persistDeathCounters;
        this.onRunEnded = onRunEnded;
        this.onNewRun = onNewRun;
        loadLifecycle();
        if (pending != null) {
            if (pending.deathCounter != null) {
                deathCounters.restore(pending.deathCounter);
                saveDeathCountersLocked();
            }
            if (pending.phase != TransferPhase.COMMITTING) onRunEnded.run();
        }
    }

    /** Recover an ended timer from the previous flat current-world format during upgrade. */
    public void recoverEndedRun(boolean ended) {
        recoverRunState(ended, null);
    }

    public void recoverRunState(boolean ended, String timerRunId) {
        synchronized (transferLock) {
            if (pending != null) return;
            if (currentRunId != null && !currentRunId.equals(timerRunId)) {
                // A crash can leave the timer checkpoint behind the committed world.
                // Repair that epoch; do not interpret the old source's ended timer as a death in this world.
                onNewRun.accept(currentRunId);
                return;
            }
            if (!ended) return;
            if (currentWorld == null) throw new IllegalStateException("Ended run has no world identity; restore its current-world.json before routing");
            pending = new PendingTransfer(Set.of(currentWorld.serverName));
            pending.sourceGenerations.put(currentWorld.serverName, currentWorld.generationId);
            captureAssignment(pending, currentWorld.serverName, currentWorld.generationId);
            checkpointLifecycle();
            onRunEnded.run();
        }
    }

    /** ACKs a death and starts one serialized transfer for the shared life pool. */
    public void onPlayerDied(ServerConnection source, UUID playerUuid) {
        onPlayerDied(source, playerUuid, null);
    }

    public void onPlayerDied(ServerConnection source, UUID playerUuid, String generationId) {
        acceptRunEnd(source, playerUuid, generationId, true);
    }

    public void onDragonVictory(ServerConnection source, UUID playerUuid, String generationId) {
        if (generationId == null || generationId.isBlank()) throw new IllegalArgumentException("Missing victory generation");
        acceptRunEnd(source, playerUuid, generationId, false);
    }

    private void acceptRunEnd(ServerConnection source, UUID playerUuid, String generationId, boolean death) {
        String fromServerName = source.getServerInfo().getName();
        logger.info("[linkedhardcore] {} from '{}': player={}", death ? "PLAYER_DIED" : "DRAGON_VICTORY", fromServerName, playerUuid);

        boolean deathRecorded = false;
        synchronized (transferLock) {
            if (!servers.containsKey(fromServerName)) {
                logger.warn("[linkedhardcore] Ignoring death from unconfigured backend '{}'", fromServerName);
                return;
            }
            if (pending != null) {
                // An arrival can die in the destination while the preceding run is still committing.
                // Leave that new-world event unacknowledged so it can retry after commit.
                if (generationId != null && !generationId.equals(pending.sourceGenerations.get(fromServerName))) return;
                source.sendPluginMessage(Protocol.CHANNEL, Protocol.encodeEventAck(playerUuid, generationId, death));
                logger.info("[linkedhardcore] Ignoring PLAYER_DIED from '{}'; transfer already active for {}",
                    fromServerName, pending.sourceNames);
                return;
            }
            if (generationId != null) {
                if (retiredGenerationLocked(fromServerName, generationId)) {
                    source.sendPluginMessage(Protocol.CHANNEL, Protocol.encodeEventAck(playerUuid, generationId, death));
                    return;
                }
                BackendSnapshot identity = BackendSnapshot.readIdentity(config.backendServers().get(fromServerName));
                if (identity == null) return; // A transient identity read failure must leave the event retryable.
                if (!generationId.equals(identity.generationId())) {
                    source.sendPluginMessage(Protocol.CHANNEL, Protocol.encodeEventAck(playerUuid, generationId, death));
                    return;
                }
            }

            // Before the first pointer exists, a connected source can bootstrap a shared cohort.
            // Once committed, only that exact world can end this run.
            if (currentWorld != null && (!currentWorld.serverName.equals(fromServerName)
                    || (generationId != null && !currentWorld.generationId.equals(generationId)))) return;
            Set<String> sourceNames = activeBackendServers();
            if (currentWorld == null && !sourceNames.contains(fromServerName)) return;
            if (currentWorld != null && sourceNames.stream().anyMatch(n -> !n.equals(fromServerName))) {
                logger.error("Unenrolled occupied backend. Reconcile the linked cohort before transferring.");
                return;
            }
            sourceNames.add(fromServerName);
            if (!markSourcesTransferringLocked(sourceNames)) {
                logger.warn("[linkedhardcore] Cannot start transfer from '{}'; a source is resetting", fromServerName);
                restoreSourceStatesLocked(sourceNames);
                return;
            }

            PendingTransfer accepted = new PendingTransfer(sourceNames);
            for (String name : sourceNames) {
                BackendSnapshot identity = BackendSnapshot.readIdentity(config.backendServers().get(name));
                if (identity == null || (name.equals(fromServerName) && generationId != null
                        && !generationId.equals(identity.generationId()))) {
                    restoreSourceStatesLocked(sourceNames);
                    logger.error("[linkedhardcore] Cannot record the ended world's identity for '{}'", name);
                    return;
                }
                accepted.sourceGenerations.put(name, identity.generationId());
                captureAssignment(accepted, name, identity.generationId());
            }
            if (death) {
                Player player = proxy.getPlayer(playerUuid).orElse(null);
                var prior = deathCounters.lookup(playerUuid);
                String playerName = player != null ? player.getUsername()
                    : prior != null ? prior.playerName() : playerUuid.toString();
                accepted.deathCounter = new DeathCounterState.DeathRecord(playerUuid, playerName,
                    Math.incrementExact(deathCounters.count(playerUuid)));
            }
            try {
                // Publish in-memory acceptance only after the prospective transfer is durable.
                checkpointLifecycle(accepted);
            } catch (IllegalStateException e) {
                restoreSourceStatesLocked(sourceNames);
                throw e;
            }
            pending = accepted;
            if (death) {
                deathCounters.restore(accepted.deathCounter);
                saveDeathCountersLocked();
            }
            source.sendPluginMessage(Protocol.CHANNEL, Protocol.encodeEventAck(playerUuid, generationId, death));
            deathRecorded = death;
            onRunEnded.run();
            attemptTransferLocked();
        }

        if (deathRecorded) {
            broadcastCounters();
        }
    }

    private boolean retiredGenerationLocked(String name, String generationId) {
        if (generationId.equals(resetAfterTransfer.get(name))) return true;
        ResetRequest reset = pendingResets.get(name);
        if (reset == null) {
            try {
                reset = GSON.fromJson(Files.readString(Path.of(config.backendServers().get(name).statusFile())
                    .resolveSibling("reset.pending.json")), ResetRequest.class);
            } catch (IOException | com.google.gson.JsonParseException ignored) {
                return false;
            }
        }
        return reset != null && reset.validFor(config.backendServers().get(name).serverId())
            && generationId.equals(reset.previousGenerationId());
    }

    /**
     * Start connections when every occupied source approves the current token.
     * Responses from stale or unrelated countdowns are ignored.
     */
    public void onTransferReady(ServerConnection source) {
        onTransferReady(source, null);
    }

    public void onTransferReady(ServerConnection source, UUID token) {
        String fromServerName = source.getServerInfo().getName();
        synchronized (transferLock) {
            if (pending == null || pending.phase != TransferPhase.COUNTDOWN
                    || (token != null && !token.equals(pending.countdownToken))
                    || !pending.sourceNames.contains(fromServerName)) return;
            pending.ready.add(fromServerName);
        }
        resumeReadyCohort();
    }

    private boolean allOccupiedReady() {
        return pending.sourceNames.stream().allMatch(name -> pending.ready.contains(name) || isServerEmpty(name));
    }

    public void pollServers() {
        synchronized (transferLock) {
            if (namesDirty) namesDirty = !saveDeathCountersLocked();
            processResetCleanupLocked();
            sweep = new HashMap<>();
            try {
                for (String name : servers.keySet()) refreshServerLocked(name);
                advancePendingLocked();
            } finally {
                sweep = null;
            }
        }
        resumeReadyCohort();
    }

    private void resumeReadyCohort() {
        PendingTransfer transfer;
        synchronized (transferLock) {
            if (pending == null || pending.phase != TransferPhase.COUNTDOWN
                    || pending.ready.isEmpty() || !allOccupiedReady()) return;
            BackendSnapshot world = snapshot(pending.destinationName);
            if (world == null || !world.generationId().equals(pending.destinationGenerationId)
                    || !isPreparedDestinationLocked(pending.destinationName)) {
                pending.phase = TransferPhase.WAITING_FOR_DESTINATION;
                attemptTransferLocked();
                return;
            }
            try {
                checkpointPhaseLocked(TransferPhase.CONNECTING);
            } catch (IllegalStateException failure) {
                pending.phase = TransferPhase.WAITING_FOR_DESTINATION;
                throw failure;
            }
            transfer = pending;
        }
        beginConnections(transfer, transfer.destinationName);
    }

    /** All readiness paths, including legacy protocol hints, validate the same durable evidence. */
    public void onServerReady(String serverName) {
        synchronized (transferLock) {
            processResetCleanupLocked();
            refreshServerLocked(serverName);
            advancePendingLocked();
        }
        resumeReadyCohort();
    }

    /** The old message carries no generation identity; it is only a request to re-read the files. */
    public void onResetComplete(String serverId) {
        config.velocityNameForServerId(serverId).ifPresent(this::onServerReady);
    }

    private void refreshServerLocked(String name) {
        ServerStatus status = servers.get(name);
        PluginConfig.BackendServer backend = config.backendServers().get(name);
        if (status == null || backend == null || status.is(ServerState.TRANSFERRING)) return;
        if (resetAfterTransfer.containsKey(name) && !pendingResets.containsKey(name)) {
            status.tryTransition(ServerState.RESETTING, logger);
            return;
        }
        Path dir = Path.of(backend.statusFile()).getParent();
        Path pendingFile = dir.resolve("reset.pending.json");
        ResetRequest expected = pendingResets.get(name);
        if (Files.exists(pendingFile)) {
            try {
                ResetRequest durable = GSON.fromJson(Files.readString(pendingFile), ResetRequest.class);
                if (durable == null || !durable.validFor(backend.serverId())
                    || (expected != null && !expected.equals(durable))) throw new IOException("Invalid or conflicting reset expectation");
                expected = durable;
                pendingResets.put(name, expected);
            } catch (Exception e) {
                status.tryTransition(ServerState.UNAVAILABLE, logger);
                return;
            }
        }
        BackendSnapshot snapshot = snapshot(name);
        if (snapshot == null) {
            status.tryTransition(ServerState.UNAVAILABLE, logger);
            return;
        }
        boolean requestPresent = Files.exists(dir.resolve("reset.request.json"));
        if (expected != null) {
            if (requestPresent || !snapshot.completes(expected) || !isServerEmpty(name)) {
                status.tryTransition(ServerState.RESETTING, logger);
                if (requestPresent && !publishingResets.contains(name)) {
                    reconcileResetBootLocked(name, expected, snapshot);
                }
                // Retry a failed publication with the same identity. Never replace a
                // newer on-disk request, or interrupt an executor that has acknowledged it.
                if (!requestPresent && !snapshot.generationId().equals(expected.requestId()) && !publishingResets.contains(name)) {
                    publishResetLocked(name, expected);
                }
                return;
            }
            try {
                Files.deleteIfExists(pendingFile);
            } catch (IOException e) {
                logger.error("[linkedhardcore] Could not acknowledge reset for '{}'", name, e);
                return;
            }
            pendingResets.remove(name);
        } else if (requestPresent || "resetting".equals(snapshot.state())) {
            status.tryTransition(ServerState.RESETTING, logger);
            return;
        }
        if (snapshot.prepared() && !snapshot.generationId().equals(consumedGenerations.get(name)) && isServerEmpty(name)) {
            status.tryTransition(ServerState.READY, logger);
        } else {
            // A used empty world stays resumable. Logging out never prepares or wipes it.
            status.tryTransition(ServerState.LIVE, logger);
        }
    }

    private boolean isPreparedDestinationLocked(String name) {
        if (sweep == null) refreshServerLocked(name);
        ServerStatus status = servers.get(name);
        BackendSnapshot snapshot = snapshot(name);
        return status != null && status.is(ServerState.READY) && snapshot != null && snapshot.prepared()
            && (nextModifier == null || "none".equals(nextModifier)
                || (snapshot.installedModifiers() != null && snapshot.installedModifiers().contains(nextModifier)))
            && !snapshot.generationId().equals(consumedGenerations.get(name)) && isServerEmpty(name)
            && !resetAfterTransfer.containsKey(name)
            && !pendingResets.containsKey(name) && !resetFileExists(name, "reset.pending.json")
            && !resetFileExists(name, "reset.request.json");
    }

    private BackendSnapshot snapshot(String name) {
        PluginConfig.BackendServer backend = config.backendServers().get(name);
        if (sweep != null && sweep.containsKey(name)) return sweep.get(name);
        BackendSnapshot value = backend == null ? null : BackendSnapshot.read(backend, config.statusStaleSeconds());
        if (sweep != null) sweep.put(name, value);
        return value;
    }

    private boolean resetFileExists(String name, String file) {
        return Files.exists(Path.of(config.backendServers().get(name).statusFile()).resolveSibling(file));
    }

    private void scheduleResetLocked(String name) {
        if (pendingResets.containsKey(name) || resetFileExists(name, "reset.pending.json")
            || resetFileExists(name, "reset.request.json")) return;
        PluginConfig.BackendServer backend = config.backendServers().get(name);
        BackendSnapshot old = BackendSnapshot.readIdentity(backend);
        if (old == null) {
            servers.get(name).tryTransition(ServerState.UNAVAILABLE, logger);
            logger.error("[linkedhardcore] Cannot identify the old world/boot for reset of '{}'", name);
            return;
        }
        String completedRun = retirementRuns.get(name);
        if (completedRun == null || !old.generationId().equals(resetAfterTransfer.get(name))) return;
        ResetRequest request = ResetRequest.create(backend.serverId(), old.generationId(), old.bootId(), completedRun);
        // Install the latch BEFORE state changes or publication. The poller uses
        // this same lock, and the durable copy survives UNAVAILABLE and restarts.
        pendingResets.put(name, request);
        servers.get(name).tryTransition(ServerState.RESETTING, logger);
        publishResetLocked(name, request);
    }

    private void publishResetLocked(String name, ResetRequest request) {
        publishingResets.add(name);
        try {
            resetSignaller.signalReset(request);
        } catch (IOException e) {
            logger.error("[linkedhardcore] Failed to publish reset for '{}'; backend remains ineligible", name, e);
        } finally {
            publishingResets.remove(name);
        }
    }

    /** Repair a publication racing a restart, without changing the reset or world being retired. */
    private void reconcileResetBootLocked(String name, ResetRequest expected, BackendSnapshot snapshot) {
        if (!"resetting".equals(snapshot.state()) || snapshot.playerCount() != 0 || !isServerEmpty(name)
            || !snapshot.generationId().equals(expected.previousGenerationId())) return;
        Path dir = Path.of(config.backendServers().get(name).statusFile()).getParent();
        try {
            ResetRequest durable = GSON.fromJson(Files.readString(dir.resolve("reset.pending.json")), ResetRequest.class);
            ResetRequest published = GSON.fromJson(Files.readString(dir.resolve("reset.request.json")), ResetRequest.class);
            if (!expected.equals(durable) || published == null || !published.validFor(expected.serverId())
                || !expected.withPreviousBootId(published.previousBootId()).equals(published)) return;
            ResetRequest rebound = expected.withPreviousBootId(snapshot.bootId());
            if (expected.equals(rebound) && published.equals(rebound)) return;
            // Persist first so a failed request write (or proxy restart between writes) can retry the same reset.
            FileResetSignaller.writeAtomic(dir.resolve("reset.pending.json"), GSON.toJson(rebound));
            pendingResets.put(name, rebound);
            if (!published.equals(rebound)) publishResetLocked(name, rebound);
        } catch (IOException | com.google.gson.JsonParseException e) {
            logger.warn("[linkedhardcore] Could not reconcile reset boot for '{}'; retaining the reset latch", name, e);
        }
    }

    public boolean onBackendJoined(String name) {
        synchronized (transferLock) {
            // A login approved before a death can finish after the handoff commits.
            // It must not replace the committed pointer with the retired source.
            if (resetAfterTransfer.containsKey(name) || pendingResets.containsKey(name)
                || (config.backendServers().containsKey(name) && (resetFileExists(name, "reset.pending.json")
                    || resetFileExists(name, "reset.request.json")))
                || (pending == null && currentWorld != null && !currentWorld.serverName.equals(name))) return false;
            // Connection futures are fixed once fan-out starts; later source arrivals cannot join them.
            if (pending != null && pending.sourceNames.contains(name)
                && pending.phase != TransferPhase.WAITING_FOR_DESTINATION
                && pending.phase != TransferPhase.COUNTDOWN) return false;
            if (pending != null && !pending.sourceNames.contains(name)
                && !(name.equals(pending.destinationName) && (pending.phase == TransferPhase.CONNECTING
                    || pending.phase == TransferPhase.RECOVERING
                    || pending.phase == TransferPhase.COMMITTING))) return false;
            ServerStatus status = servers.get(name);
            PluginConfig.BackendServer backend = config.backendServers().get(name);
            BackendSnapshot snapshot = backend == null ? null : BackendSnapshot.readIdentity(backend);
            if (status == null || snapshot == null) return false;
            String expected = currentWorld == null ? null : currentWorld.generationId;
            if (pending != null) {
                expected = pending.sourceNames.contains(name)
                    ? pending.sourceGenerations.get(name) : pending.destinationGenerationId;
            }
            if (expected != null && !expected.equals(snapshot.generationId())) return false;
            consumedGenerations.put(name, snapshot.generationId());
            if (pending == null && currentWorld == null) saveCurrentWorld(name, snapshot.generationId());
            if (!status.is(ServerState.RESETTING) && !status.is(ServerState.TRANSFERRING)) {
                status.tryTransition(ServerState.LIVE, logger);
            }
            if (pending != null && pending.sourceNames.contains(name)) {
                pending.ready.remove(name);
                byte[] frame = pending.phase == TransferPhase.COUNTDOWN
                    ? Protocol.encodePrepareTransfer(pending.countdownToken) : Protocol.encodeWaitForServer();
                proxy.getServer(name).ifPresent(server -> server.sendPluginMessage(Protocol.CHANNEL, frame));
            }
            return true;
        }
    }

    /** Resume the persisted current run, including after everybody logs out or the proxy restarts. */
    public Optional<RegisteredServer> initialServer() {
        synchronized (transferLock) {
            processResetCleanupLocked();
            advancePendingLocked();
            if (pending != null) return Optional.empty();
            for (String name : config.backendServers().keySet()) refreshServerLocked(name);
            if (currentWorld != null) {
                BackendSnapshot snapshot = snapshot(currentWorld.serverName);
                ServerStatus status = servers.get(currentWorld.serverName);
                if (snapshot != null && status != null && (status.is(ServerState.LIVE) || status.is(ServerState.READY))
                    && snapshot.generationId().equals(currentWorld.generationId)) {
                    if (currentModifier == null) {
                        currentModifier = resolveModifier(snapshot, null);
                        checkpointLifecycle();
                    }
                    if (!publishModifier(currentWorld.serverName, snapshot, currentModifier, currentRunId)) return Optional.empty();
                    return proxy.getServer(currentWorld.serverName);
                }
                // Do not silently start elsewhere when the resumable world is temporarily offline.
                return Optional.empty();
            }
            for (String name : config.backendServers().keySet()) {
                if (servers.get(name).is(ServerState.LIVE) && !isServerEmpty(name)) return selectInitialServerLocked(name);
            }
            for (String name : config.backendServers().keySet()) {
                if (servers.get(name).is(ServerState.LIVE)) return selectInitialServerLocked(name);
            }
            return findReadyBackendExcept(Set.of())
                .flatMap(server -> selectInitialServerLocked(server.getServerInfo().getName()));
        }
    }

    private Optional<RegisteredServer> selectInitialServerLocked(String name) {
        BackendSnapshot snapshot = snapshot(name);
        Optional<RegisteredServer> server = proxy.getServer(name);
        if (snapshot == null || server.isEmpty()) return Optional.empty();
        String selected = resolveModifier(snapshot, snapshot.prepared() ? nextModifier : null);
        if (!publishModifier(name, snapshot, selected, currentRunId)) return Optional.empty();
        String previous = currentModifier;
        currentModifier = selected;
        try {
            saveCurrentWorld(name, snapshot.generationId());
        } catch (IllegalStateException error) {
            currentModifier = previous;
            throw error;
        }
        return server;
    }

    /** Gate every new backend connection so resetting worlds cannot acquire players. */
    public Optional<RegisteredServer> connectionServer(boolean initialConnection, String requestedName) {
        synchronized (transferLock) {
            if (initialConnection) return initialServer();
            if (pending != null) {
                if (pending.phase == TransferPhase.CONNECTING && !pending.retryCommit && requestedName.equals(pending.destinationName)
                    && !pendingResets.containsKey(requestedName)
                    && !resetFileExists(requestedName, "reset.pending.json")
                    && !resetFileExists(requestedName, "reset.request.json")) {
                    BackendSnapshot destination = BackendSnapshot.readContinuation(config.backendServers().get(requestedName), config.statusStaleSeconds());
                    if (destination != null && !"resetting".equals(destination.state())
                        && destination.generationId().equals(pending.destinationGenerationId)) {
                        return proxy.getServer(requestedName);
                    }
                }
                return Optional.empty();
            }
            // Ordinary reconnects/server commands stay in the current run.
            return initialServer().filter(server -> requestedName.equals(server.getServerInfo().getName()));
        }
    }

    private void saveCurrentWorld(String name, String generationId) {
        CurrentWorld previous = currentWorld;
        currentWorld = new CurrentWorld(name, generationId);
        try {
            checkpointLifecycle();
        } catch (IllegalStateException error) {
            currentWorld = previous;
            throw error;
        }
    }

    private void checkpointLifecycle() {
        checkpointLifecycle(pending);
    }

    private void checkpointPhaseLocked(TransferPhase next) {
        if (next == TransferPhase.CONNECTING) {
            BackendSnapshot world = snapshot(pending.destinationName);
            if (world == null || !world.prepared() || !world.generationId().equals(pending.destinationGenerationId)) {
                throw new IllegalStateException("Destination changed before modifier assignment");
            }
            pending.modifier = resolveModifier(world, nextModifier);
            if (!publishModifier(pending.destinationName, world, pending.modifier, pending.runId)) {
                throw new IllegalStateException("Cannot prepare modifier on destination");
            }
        }
        TransferPhase previous = pending.phase;
        pending.phase = next;
        try {
            checkpointLifecycle();
        } catch (IllegalStateException e) {
            pending.phase = previous;
            throw e;
        }
    }

    private boolean saveDeathCountersLocked() {
        try {
            persistDeathCounters.accept(deathCounters);
            return true;
        } catch (UncheckedIOException e) {
            logger.warn("[linkedhardcore] Keeping the accepted death journal until its counter can be saved", e);
            return false;
        }
    }

    private void checkpointLifecycle(PendingTransfer transfer) {
        if (currentWorldFile == null) return;
        SavedLifecycle body = new SavedLifecycle(1, currentWorld == null ? null : currentWorld.serverName,
            currentWorld == null ? null : currentWorld.generationId,
            transfer == null ? null : transfer.save(), Map.copyOf(resetAfterTransfer), currentRunId, Map.copyOf(retirementRuns), currentModifier, nextModifier);
        writeLifecycle(body);
    }

    private void writeLifecycle(SavedLifecycle body) {
        if (currentWorldFile == null) return;
        try {
            FileResetSignaller.writeAtomic(currentWorldFile, GSON.toJson(body));
        } catch (IOException e) {
            throw new IllegalStateException("Could not checkpoint linked-run lifecycle; routing must wait", e);
        }
    }

    private void loadLifecycle() {
        if (currentWorldFile == null || Files.notExists(currentWorldFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try {
            SavedLifecycle saved = GSON.fromJson(Files.readString(currentWorldFile), SavedLifecycle.class);
            if (saved == null || (saved.schemaVersion != 0 && saved.schemaVersion != 1)) throw new IOException("Invalid lifecycle schema");
            if (saved.serverName != null || saved.generationId != null) {
                if (!config.backendServers().containsKey(saved.serverName) || saved.generationId == null
                    || saved.generationId.isBlank()) throw new IOException("Invalid current world identity");
                currentWorld = new CurrentWorld(saved.serverName, saved.generationId);
            }
            currentModifier = saved.currentModifier;
            nextModifier = saved.nextModifier;
            if ((currentModifier != null && !MODIFIERS.contains(currentModifier))
                    || (nextModifier != null && !MODIFIERS.contains(nextModifier))) throw new IOException("Invalid modifier");
            currentRunId = saved.runId;
            if (currentRunId != null && currentRunId.isBlank()) throw new IOException("Invalid current run ID");
            if (saved.pendingTransfer != null) {
                SavedTransfer transfer = saved.pendingTransfer;
                if (transfer.runId == null || transfer.runId.isBlank() || transfer.sourceGenerations == null
                    || transfer.sourceGenerations.isEmpty() || !validGenerations(transfer.sourceGenerations)
                    || transfer.phase == null) throw new IOException("Invalid pending transfer");
                if (transfer.phase != TransferPhase.WAITING_FOR_DESTINATION
                    && (transfer.destinationName == null || !config.backendServers().containsKey(transfer.destinationName)
                        || transfer.sourceGenerations.containsKey(transfer.destinationName)
                        || transfer.destinationGenerationId == null || transfer.destinationGenerationId.isBlank())) {
                    throw new IOException("Invalid saved destination");
                }
                if (transfer.phase == TransferPhase.COMMITTING && (currentWorld == null
                    || !currentWorld.serverName.equals(transfer.destinationName)
                    || !currentWorld.generationId.equals(transfer.destinationGenerationId))) {
                    throw new IOException("Committed destination does not match the current world");
                }
                if (transfer.phase == TransferPhase.COMMITTING) {
                    if (currentRunId != null && !currentRunId.equals(transfer.runId)) throw new IOException("Committed run ID disagrees with current run");
                    currentRunId = transfer.runId;
                }
                pending = new PendingTransfer(transfer.sourceGenerations.keySet());
                pending.runId = transfer.runId;
                pending.sourceGenerations.putAll(transfer.sourceGenerations);
                if (transfer.sourceRuns != null) {
                    if (!validGenerations(transfer.sourceRuns) || !pending.sourceNames.containsAll(transfer.sourceRuns.keySet()))
                        throw new IOException("Invalid source assignments");
                    pending.sourceRuns.putAll(transfer.sourceRuns);
                } else if (transfer.sourceGenerations.size() == 1 && transfer.completedRunId != null) {
                    pending.sourceRuns.put(pending.sourceNames.iterator().next(), transfer.completedRunId);
                } else if (transfer.phase != TransferPhase.COMMITTING) {
                    transfer.sourceGenerations.forEach((name, generation) -> captureAssignment(pending, name, generation));
                }
                pending.destinationName = transfer.destinationName;
                pending.destinationGenerationId = transfer.destinationGenerationId;
                pending.deathCounter = transfer.deathCounter;
                pending.confirmed = transfer.phase == TransferPhase.COMMITTING
                    && (transfer.confirmed || transfer.completedRunId != null);
                pending.modifier = transfer.modifier;
                if (pending.modifier != null && !MODIFIERS.contains(pending.modifier)) throw new IOException("Invalid destination modifier");
                pending.phase = switch (transfer.phase) {
                    case COUNTDOWN -> TransferPhase.WAITING_FOR_DESTINATION;
                    case CONNECTING -> TransferPhase.RECOVERING;
                    default -> transfer.phase;
                };
            }
            if (saved.resetAfterTransfer != null) {
                if (!validGenerations(saved.resetAfterTransfer)) throw new IOException("Invalid reset cleanup");
                resetAfterTransfer.putAll(saved.resetAfterTransfer);
                if (saved.retirementRuns != null) {
                    if (!validGenerations(saved.retirementRuns)
                            || !saved.resetAfterTransfer.keySet().containsAll(saved.retirementRuns.keySet())) {
                        throw new IOException("Invalid retirement runs");
                    }
                    retirementRuns.putAll(saved.retirementRuns);
                }
            }
            if (currentWorld == null && pending == null && nextModifier == null) throw new IOException("Missing current run");
        } catch (Exception e) {
            throw new IllegalStateException("Could not restore linked-run lifecycle " + currentWorldFile, e);
        }
    }

    private boolean validGenerations(Map<String, String> generations) {
        return generations.entrySet().stream().allMatch(entry -> config.backendServers().containsKey(entry.getKey())
            && entry.getValue() != null && !entry.getValue().isBlank());
    }

    /** Replay the same token so an active countdown keeps its original deadline. */
    void retryCountdown(long nowNanos) {
        synchronized (transferLock) {
            if (pending != null && pending.phase == TransferPhase.COUNTDOWN
                    && nowNanos - pending.lastPrepareNanos >= java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) {
                pending.lastPrepareNanos = nowNanos;
                sendToSourcesLocked(Protocol.encodePrepareTransfer(pending.countdownToken), "PREPARE_TRANSFER retry");
            }
        }
    }

    private void advancePendingLocked() {
        if (pending == null) return;
        if (pending.retryCommit) {
            commitDestinationLocked(pending, pending.destinationName);
            return;
        }
        if (pending.retryFailure) {
            checkpointLifecycle();
            pending.retryFailure = false;
        }
        if (pending.phase == TransferPhase.COMMITTING) {
            finishCommitLocked();
            return;
        }
        if (pending.phase == TransferPhase.FAILED) return; // Logout cannot turn an observed failure into success.
        if (pending.phase == TransferPhase.CONNECTING) return; // Active connection futures own completion.
        if (pending.phase == TransferPhase.WAITING_FOR_DESTINATION) attemptTransferLocked();
        if (pending == null || pending.phase == TransferPhase.WAITING_FOR_DESTINATION) return;
        if (!activeBackendServers().isEmpty()) {
            retryCountdown(System.nanoTime());
            return;
        }
        if (pending.phase == TransferPhase.COUNTDOWN) {
            BackendSnapshot destination = snapshot(pending.destinationName);
            if (!isPreparedDestinationLocked(pending.destinationName) || destination == null
                || !destination.generationId().equals(pending.destinationGenerationId)) {
                pending.phase = TransferPhase.WAITING_FOR_DESTINATION;
                pending.destinationName = null;
                pending.destinationGenerationId = null;
                checkpointLifecycle();
                attemptTransferLocked();
                if (pending == null) return;
                destination = pending.phase == TransferPhase.COUNTDOWN ? snapshot(pending.destinationName) : null;
            }
            if (destination != null && destination.prepared()
                && destination.generationId().equals(pending.destinationGenerationId)) {
                checkpointPhaseLocked(TransferPhase.CONNECTING);
                completeTransfer(pending, pending.destinationName, true);
            }
        } else if (pending.phase == TransferPhase.RECOVERING) {
            BackendSnapshot destination = snapshot(pending.destinationName);
            if (destination != null && destination.playerCount() == 0 && !"resetting".equals(destination.state())
                && destination.generationId().equals(pending.destinationGenerationId)
                && !resetFileExists(pending.destinationName, "reset.pending.json")
                && !resetFileExists(pending.destinationName, "reset.request.json")) {
                // An interrupted fan-out has no durable proof that every connection succeeded.
                // Resume the destination, but leave the source quarantined for reconciliation.
                commitDestinationLocked(pending, pending.destinationName);
            }
        }
    }

    private void finishCommitLocked() {
        PendingTransfer completed = pending;
        if (completed.deathCounter != null && !saveDeathCountersLocked()) return;
        // Idempotent timer start prevents a restart in this commit window from zeroing an active new run.
        if (!completed.timerStarted) {
            onNewRun.accept(completed.runId);
            completed.timerStarted = true;
        }
        var cleanup = new LinkedHashMap<>(resetAfterTransfer);
        cleanup.putAll(completed.sourceGenerations);
        var retirements = new LinkedHashMap<>(retirementRuns);
        if (completed.confirmed) retirements.putAll(completed.sourceRuns);
        writeLifecycle(new SavedLifecycle(1, currentWorld.serverName, currentWorld.generationId, null,
            cleanup, currentRunId, retirements, currentModifier, nextModifier));
        consumedGenerations.put(completed.destinationName, completed.destinationGenerationId);
        resetAfterTransfer.putAll(cleanup);
        retirementRuns.putAll(retirements);
        pending = null;
        processResetCleanupLocked();
    }

    private void processResetCleanupLocked() {
        boolean changed = false;
        for (String name : List.copyOf(resetAfterTransfer.keySet())) {
            if (!isServerEmpty(name)) continue;
            BackendSnapshot identity = BackendSnapshot.readIdentity(config.backendServers().get(name));
            if (identity == null) continue; // A booting source is retried when it publishes its actual boot identity.
            if (!identity.generationId().equals(resetAfterTransfer.get(name))) {
                retirementRuns.remove(name);
                resetAfterTransfer.remove(name); // The old generation has already been retired.
                changed = true;
                continue;
            }
            scheduleResetLocked(name);
            if (resetFileExists(name, "reset.pending.json")) {
                retirementRuns.remove(name);
                resetAfterTransfer.remove(name);
                changed = true;
            }
        }
        if (changed) checkpointLifecycle();
    }

    private record CurrentWorld(String serverName, String generationId) { }
    private record SavedLifecycle(int schemaVersion, String serverName, String generationId,
                                  SavedTransfer pendingTransfer, Map<String, String> resetAfterTransfer, String runId,
                                  Map<String, String> retirementRuns, String currentModifier, String nextModifier) { }
    private record SavedTransfer(String runId, TransferPhase phase, Map<String, String> sourceGenerations,
                                 String destinationName, String destinationGenerationId,
                                 DeathCounterState.DeathRecord deathCounter, String completedRunId, String modifier,
                                 Map<String, String> sourceRuns, boolean confirmed) { }

    /** Chooses a ready destination and sends a message to every occupied source backend. */
    private void attemptTransferLocked() {
        if (pending == null) {
            return;
        }

        Set<String> newlyActive = activeBackendServers();
        newlyActive.removeAll(pending.sourceNames);
        if (!newlyActive.isEmpty()) {
            logger.warn("Waiting for unexpected arrivals to leave {}", newlyActive);
            return;
        }

        Optional<RegisteredServer> ready = findReadyBackendExcept(pending.sourceNames);
        BackendSnapshot candidate = ready.map(server -> snapshot(server.getServerInfo().getName())).orElse(null);
        if (candidate != null && candidate.prepared()) {
            pending.destinationName = ready.get().getServerInfo().getName();
            pending.destinationGenerationId = candidate.generationId();
            pending.ready.clear();
            pending.lastWait = null;
            pending.countdownToken = UUID.randomUUID();
            pending.lastPrepareNanos = System.nanoTime();
            checkpointPhaseLocked(TransferPhase.COUNTDOWN);
            sendToSourcesLocked(Protocol.encodePrepareTransfer(pending.countdownToken), "PREPARE_TRANSFER");
        } else {
            // An empty used world may still be resumable. Only a committed handoff authorizes retirement.
            boolean retarget = pending.destinationGenerationId != null;
            pending.destinationName = null;
            pending.destinationGenerationId = null;
            pending.phase = TransferPhase.WAITING_FOR_DESTINATION;
            if (retarget) checkpointLifecycle();
            long now = System.nanoTime();
            if (pending.lastWait == null || now - pending.lastWait >= java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) {
                pending.lastWait = now;
                sendToSourcesLocked(Protocol.encodeWaitForServer(), "WAIT_FOR_SERVER");
            }
        }
    }

    CompletableFuture<Void> withDeadline(CompletableFuture<Void> connections) {
        return connections.orTimeout(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    private void beginConnections(PendingTransfer transfer, String destinationName) {
        try {
            RegisteredServer destination = proxy.getServer(destinationName).orElseThrow();
            List<CompletableFuture<Boolean>> outcomes = new ArrayList<>();
            for (Player player : proxy.getAllPlayers()) {
                String current = player.getCurrentServer().map(c -> c.getServerInfo().getName()).orElse(null);
                if (current == null || !transfer.sourceNames.contains(current)) continue;
                var result = player.createConnectionRequest(destination).connect()
                    .handle((value, error) -> error == null && value != null && value.isSuccessful());
                outcomes.add(result);
            }
            var all = CompletableFuture.allOf(outcomes.toArray(CompletableFuture[]::new));
            for (var outcome : outcomes) {
                outcome.whenComplete((ok, error) -> {
                    if (!Boolean.TRUE.equals(ok)) all.completeExceptionally(
                        new IllegalStateException("Connection failed", error));
                });
            }
            withDeadline(all)
                .whenComplete((ignored, error) -> completeTransfer(transfer, destinationName,
                    error == null && outcomes.stream().allMatch(outcome -> Boolean.TRUE.equals(outcome.getNow(false)))))
                .exceptionally(error -> {
                    logger.error("Connection deadline or lifecycle checkpoint failed", error);
                    return null;
                });
        } catch (RuntimeException failure) {
            logger.error("Could not launch all connections", failure);
            completeTransfer(transfer, destinationName, false);
        }
    }

    private void completeTransfer(PendingTransfer transfer, String destinationName, boolean connectionsSucceeded) {
        synchronized (transferLock) {
            if (pending != transfer || transfer.retryCommit || pending.phase != TransferPhase.CONNECTING) {
                return;
            }

            boolean sourcesEmpty = transfer.sourceNames.stream().allMatch(this::isServerEmpty);
            BackendSnapshot destination = BackendSnapshot.readContinuation(
                config.backendServers().get(destinationName), config.statusStaleSeconds());
            boolean sameDestination = destination != null && !"resetting".equals(destination.state())
                && transfer.destinationGenerationId.equals(destination.generationId())
                && !resetFileExists(destinationName, "reset.pending.json")
                && !resetFileExists(destinationName, "reset.request.json");
            if (!connectionsSucceeded || !sourcesEmpty || !sameDestination) {
                logger.error("[linkedhardcore] Transfer to '{}' did not complete safely (connectionsSucceeded={}, sourcesEmpty={}, sameDestination={}). "
                    + "No reset will be signalled; operator intervention may be required.",
                    destinationName, connectionsSucceeded, sourcesEmpty, sameDestination);
                restoreSourceStatesLocked(transfer.sourceNames);
                pending.phase = TransferPhase.FAILED;
                pending.retryFailure = true;
                try {
                    checkpointLifecycle();
                    pending.retryFailure = false;
                } finally {
                    proxy.getServer(destinationName).ifPresent(server -> {
                        for (Player arrival : List.copyOf(server.getPlayersConnected())) {
                            try {
                                arrival.disconnect(net.kyori.adventure.text.Component.text("Transfer failed. Contact an operator."));
                            } catch (RuntimeException e) {
                                logger.error("Failed to disconnect arrival", e);
                            }
                        }
                    });
                }
                return;
            }

            transfer.confirmed = true;
            commitDestinationLocked(transfer, destinationName);
        }
    }

    private void commitDestinationLocked(PendingTransfer transfer, String destinationName) {
        transfer.retryCommit = true;
        writeLifecycle(new SavedLifecycle(1, destinationName, transfer.destinationGenerationId,
            transfer.save(TransferPhase.COMMITTING), resetAfterTransfer, transfer.runId, retirementRuns,
            transfer.modifier, nextModifier));
        currentWorld = new CurrentWorld(destinationName, transfer.destinationGenerationId);
        currentRunId = transfer.runId;
        currentModifier = transfer.modifier;
        transfer.phase = TransferPhase.COMMITTING;
        transfer.retryCommit = false;
        ServerStatus destinationStatus = servers.get(destinationName);
        if (destinationStatus != null) destinationStatus.tryTransition(ServerState.LIVE, logger);
        finishCommitLocked();
    }

    private Set<String> activeBackendServers() {
        LinkedHashSet<String> active = new LinkedHashSet<>();
        for (String name : config.backendServers().keySet()) {
            proxy.getServer(name).filter(server -> !server.getPlayersConnected().isEmpty()).ifPresent(server -> active.add(name));
        }
        return active;
    }

    private boolean markSourcesTransferringLocked(Set<String> sourceNames) {
        for (String sourceName : sourceNames) {
            ServerStatus status = servers.get(sourceName);
            if (status == null || status.is(ServerState.RESETTING) || pendingResets.containsKey(sourceName)
                || resetFileExists(sourceName, "reset.pending.json") || resetFileExists(sourceName, "reset.request.json")) {
                return false;
            }
            if (!status.is(ServerState.TRANSFERRING)) {
                status.tryTransition(ServerState.LIVE, logger);
                if (!status.is(ServerState.LIVE) || !status.tryTransition(ServerState.TRANSFERRING, logger)) {
                    return false;
                }
            }
        }
        return true;
    }

    private void restoreSourceStatesLocked(Set<String> sourceNames) {
        for (String sourceName : sourceNames) {
            ServerStatus status = servers.get(sourceName);
            if (status != null && status.is(ServerState.TRANSFERRING)) {
                status.tryTransition(ServerState.LIVE, logger);
            }
        }
    }

    private boolean isServerEmpty(String serverName) {
        return proxy.getServer(serverName).map(server -> server.getPlayersConnected().isEmpty()).orElse(false);
    }

    private void broadcastCounters() {
        for (String name : config.backendServers().keySet()) {
            proxy.getServer(name).ifPresent(server -> DeathCounterBroadcaster.send(server, deathCounters));
        }
    }

    /** First configured backend that is READY and does not currently host linked players. */
    private Optional<RegisteredServer> findReadyBackendExcept(Set<String> excludedNames) {
        for (String name : config.backendServers().keySet()) {
            if (excludedNames.contains(name)) {
                continue;
            }
            ServerStatus status = servers.get(name);
            if (status != null && isPreparedDestinationLocked(name)) {
                Optional<RegisteredServer> server = proxy.getServer(name);
                if (server.isPresent()) {
                    return server;
                }
            }
        }
        return Optional.empty();
    }

    private void sendToSourcesLocked(byte[] frame, String messageName) {
        int sent = 0;
        for (String sourceName : pending.sourceNames) {
            Optional<RegisteredServer> source = proxy.getServer(sourceName);
            if (source.isPresent() && !source.get().getPlayersConnected().isEmpty()) {
                source.get().sendPluginMessage(Protocol.CHANNEL, frame);
                sent++;
            }
        }
        if (sent == 0) {
            logger.warn("[linkedhardcore] {} could not be delivered: no source backend has a player connection", messageName);
        } else {
            logger.info("[linkedhardcore] {} sent to {} source backend(s); destination={}",
                messageName, sent, pending.destinationName);
        }
    }

    private enum TransferPhase {
        WAITING_FOR_DESTINATION,
        COUNTDOWN,
        CONNECTING,
        RECOVERING,
        FAILED,
        COMMITTING
    }

    private static final class PendingTransfer {
        private final LinkedHashSet<String> sourceNames;
        private final Map<String, String> sourceGenerations = new LinkedHashMap<>();
        private String runId = UUID.randomUUID().toString();
        private final Set<String> ready = new LinkedHashSet<>();
        private final Map<String, String> sourceRuns = new LinkedHashMap<>();
        private boolean retryCommit;
        private boolean retryFailure;
        private boolean timerStarted;
        private Long lastWait;
        private UUID countdownToken;
        private long lastPrepareNanos;
        private boolean confirmed;
        private String modifier;
        private DeathCounterState.DeathRecord deathCounter;
        private String destinationName;
        private String destinationGenerationId;
        private TransferPhase phase;

        private SavedTransfer save() { return save(phase); }

        private SavedTransfer save(TransferPhase phase) {
            return new SavedTransfer(runId, phase, Map.copyOf(sourceGenerations), destinationName,
                destinationGenerationId, deathCounter, null, modifier, Map.copyOf(sourceRuns), confirmed && phase == TransferPhase.COMMITTING);
        }

        private PendingTransfer(Set<String> sourceNames) {
            this.sourceNames = new LinkedHashSet<>(sourceNames);
            this.phase = TransferPhase.WAITING_FOR_DESTINATION;
        }
    }
}
