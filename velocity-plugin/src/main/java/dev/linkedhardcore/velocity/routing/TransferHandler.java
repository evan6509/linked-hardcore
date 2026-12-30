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
import dev.linkedhardcore.common.CheckpointJson;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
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
    private final Map<String, ResetRequest> pendingResets = new HashMap<>();
    private final Set<String> publishingResets = new LinkedHashSet<>();
    private final Map<String, String> consumedGenerations = new HashMap<>();
    private final Map<String, String> resetAfterTransfer = new LinkedHashMap<>();
    private final Map<String, String> resetRunIds = new LinkedHashMap<>();
    private final Path currentWorldFile;
    private final java.util.function.LongSupplier nanoTime;
    private CurrentWorld currentWorld;
    private String currentRunId;
    private static final Gson GSON = new Gson();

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
        this(proxy, config, servers, resetSignaller, logger, deathCounters, persistDeathCounters,
            onRunEnded, onNewRun, currentWorldFile, System::nanoTime);
    }

    TransferHandler(ProxyServer proxy, PluginConfig config, Map<String, ServerStatus> servers,
                    ResetSignaller resetSignaller, Logger logger, DeathCounterState deathCounters,
                    Consumer<DeathCounterState> persistDeathCounters, Runnable onRunEnded,
                    Consumer<String> onNewRun, Path currentWorldFile, java.util.function.LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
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
            markSourcesTransferringLocked(pending.sourceNames);
            if (pending.deathCounter != null) {
                deathCounters.restore(pending.deathCounter);
                saveDeathCountersLocked();
            }

            if (pending.phase != TransferPhase.COMMITTING) endTimerLocked();
        }
    }

    public void recoverEndedRun(boolean ended) {
        recoverRunState(ended, null);
    }

    public void recoverRunState(boolean ended, String timerRunId) {
        synchronized (transferLock) {
            if (pending != null) return;
            if (currentRunId != null && !currentRunId.equals(timerRunId)) {
                onNewRun.accept(currentRunId);
                return;
            }
            if (!ended) return;
            if (currentWorld == null) throw new IllegalStateException("Ended timer needs a current world identity");
            PendingTransfer recovered = new PendingTransfer(Set.of(currentWorld.serverName));
            recovered.sourceGenerations.put(currentWorld.serverName, currentWorld.generationId);
            recovered.sourceRuns.put(currentWorld.serverName, activeRunId(currentWorld.generationId));
            checkpointLifecycle(recovered);
            pending = recovered;
            endTimerLocked();
        }
    }

    private String activeRunId(String generation) {
        // Older pointers had a running timer with no run ID. Preserve its elapsed time.
        return currentRunId == null ? "initial-" + generation : currentRunId;
    }

    private Path file(String name, String filename) {
        return Path.of(config.backendServers().get(name).statusFile()).resolveSibling(filename);
    }

    private void assign(String name, String generation, String runId, RunAssignment.State state, UUID token) {
        new RunAssignment(generation, runId, state, token).publish(file(name, "modifier.json"));
    }

    private boolean endTimerLocked() {
        if (!pending.timerEnded) {
            try {
                onRunEnded.run();
                pending.timerEnded = true;
            } catch (UncheckedIOException e) {
                logger.warn("[linkedhardcore] Could not save ended timer. Keeping transfer held for retry", e);
            }
        }
        return pending.timerEnded;
    }

    private void acknowledge(ServerConnection source, UUID playerUuid, String generationId) {
        try {
            source.sendPluginMessage(Protocol.CHANNEL, Protocol.encodeAck(playerUuid, generationId));
        } catch (RuntimeException e) {
            logger.warn("[linkedhardcore] Death ACK lost. A generation-scoped retry is safe", e);
        }
    }

    public void onPlayerDied(ServerConnection source, UUID playerUuid, String generationId) {
        String name = source.getServerInfo().getName();
        synchronized (transferLock) {
            if (!servers.containsKey(name) || generationId == null || generationId.isBlank()) return;
            if (pending != null) {
                if (generationId.equals(pending.sourceGenerations.get(name))) {
                    publishEndLocked();
                    acknowledge(source, playerUuid, generationId);
                }
                return;
            }
            BackendSnapshot actual = BackendSnapshot.readIdentity(config.backendServers().get(name));
            if (retiredGenerationLocked(name, generationId)
                || (actual != null && !actual.generationId().equals(generationId))) {
                acknowledge(source, playerUuid, generationId);
                return;
            }
            if (actual == null || "resetting".equals(actual.state()) || blocked(name)
                || (currentWorld != null && !currentWorld.equals(new CurrentWorld(name, generationId)))) return;

            Set<String> sources = activeBackendServers();
            sources.add(name);
            PendingTransfer accepted = new PendingTransfer(sources);
            for (String sourceName : sources) {
                BackendSnapshot identity = BackendSnapshot.readIdentity(config.backendServers().get(sourceName));
                if (identity == null || "resetting".equals(identity.state()) || blocked(sourceName)
                    || (sourceName.equals(name) && !generationId.equals(identity.generationId()))) return;
                String generation = identity.generationId();
                RunAssignment assignment = RunAssignment.read(file(sourceName, "modifier.json"));
                if (assignment != null && generation.equals(assignment.generationId())
                    && (assignment.state() != RunAssignment.State.ACTIVE
                    || !assignment.runId().equals(activeRunId(generation)))) return;
                accepted.sourceGenerations.put(sourceName, generation);
                accepted.sourceRuns.put(sourceName, activeRunId(generation));
            }
            Player player = proxy.getPlayer(playerUuid).orElse(null);
            String playerName = player == null ? deathCounters.snapshot().stream()
                .filter(record -> record.playerUuid().equals(playerUuid)).map(DeathCounterState.DeathRecord::playerName)
                .findFirst().orElse(playerUuid.toString()) : player.getUsername();
            accepted.deathCounter = new DeathCounterState.DeathRecord(playerUuid, playerName,
                deathCounters.count(playerUuid) + 1);

            checkpointLifecycle(accepted);
            pending = accepted;
            markSourcesTransferringLocked(sources);
            endTimerLocked();
            deathCounters.restore(accepted.deathCounter);
            saveDeathCountersLocked();
            publishEndLocked();
            acknowledge(source, playerUuid, generationId);
            advancePendingLocked();
        }
        broadcastCounters();
    }

    private void publishEndLocked() {
        for (String name : pending.sourceNames) {
            String generation = pending.sourceGenerations.get(name);
            BackendSnapshot identity = BackendSnapshot.readIdentity(config.backendServers().get(name));
            if (identity == null || !identity.generationId().equals(generation))
                throw new IllegalStateException("Cannot confirm ended world on " + name);
            assign(name, generation, pending.sourceRuns.get(name), RunAssignment.State.ENDED, pending.token);
        }
    }

    private boolean retiredGenerationLocked(String name, String generationId) {
        if (generationId.equals(resetAfterTransfer.get(name))) return true;
        ResetRequest reset = pendingResets.get(name);
        if (reset == null) {
            try {
                reset = CheckpointJson.exact(file(name, "reset.pending.json"), ResetRequest.class);
            } catch (IOException ignored) {
                return false;
            }
        }
        return reset != null && reset.validFor(config.backendServers().get(name).serverId())
            && generationId.equals(reset.previousGenerationId());
    }

    public void onTransferReady(ServerConnection source, UUID token) {
        String name = source.getServerInfo().getName();
        synchronized (transferLock) {
            if (pending == null || pending.phase != TransferPhase.COUNTDOWN || token == null
                || !token.equals(pending.token) || !pending.sourceNames.contains(name)) return;
            BackendSnapshot sourceWorld = BackendSnapshot.readIdentity(config.backendServers().get(name));
            if (sourceWorld == null || !sourceWorld.generationId().equals(pending.sourceGenerations.get(name))) return;
            pending.ready.add(name);
            advancePendingLocked();
        }
    }

    public void pollBackends() {
        synchronized (transferLock) {
            processResetCleanupLocked();
            for (String name : config.backendServers().keySet()) refreshServerLocked(name);
            advancePendingLocked();
            if (pending == null && currentWorld != null && matches(currentWorld.serverName, currentWorld.generationId)) {
                activateCurrent();
            }
        }
    }

    public void onServerReady(String serverName) {
        if (config.backendServers().containsKey(serverName)) pollBackends();
    }

    private boolean blocked(String name) {
        return !servers.containsKey(name) || resetAfterTransfer.containsKey(name) || pendingResets.containsKey(name)
            || resetFileExists(name, "reset.pending.json") || resetFileExists(name, "reset.request.json");
    }

    private boolean matches(String name, String generation) {
        if (blocked(name)) return false;
        BackendSnapshot observed = BackendSnapshot.readContinuation(config.backendServers().get(name), config.statusStaleSeconds());
        if (observed == null || !generation.equals(observed.generationId()) || "resetting".equals(observed.state())
            || observed.retiredRunId() != null) return false;
        String expected = pending == null ? activeRunId(generation)
            : name.equals(pending.destinationName) ? pending.runId : pending.sourceRuns.get(name);
        return observed.worldRunId() == null || observed.worldRunId().equals(expected);
    }

    /** The old message carries no generation identity; it is only a request to re-read the files. */
    public void onResetComplete(String serverId) {
        config.velocityNameForServerId(serverId).ifPresent(this::onServerReady);
    }

    private void refreshServerLocked(String name) {
        ServerStatus status = servers.get(name);
        PluginConfig.BackendServer backend = config.backendServers().get(name);
        if (status == null || backend == null || (pending != null && pending.sourceNames.contains(name))) return;
        if (resetAfterTransfer.containsKey(name)) {
            status.tryTransition(ServerState.RESETTING, logger);
            return;
        }
        Path dir = Path.of(backend.statusFile()).getParent();
        Path pendingFile = dir.resolve("reset.pending.json");
        ResetRequest expected = pendingResets.get(name);
        if (!Files.notExists(pendingFile, LinkOption.NOFOLLOW_LINKS)) {
            try {
                ResetRequest durable = CheckpointJson.exact(pendingFile, ResetRequest.class);
                if (durable == null || !durable.validFor(backend.serverId())
                    || (expected != null && !expected.equals(durable))) throw new IOException("Invalid or conflicting reset expectation");
                expected = durable;
                pendingResets.put(name, expected);
            } catch (Exception e) {
                status.tryTransition(ServerState.UNAVAILABLE, logger);
                return;
            }
        }
        BackendSnapshot snapshot = BackendSnapshot.read(backend, config.statusStaleSeconds());
        if (snapshot == null) {
            status.tryTransition(ServerState.UNAVAILABLE, logger);
            return;
        }
        boolean requestPresent = !Files.notExists(dir.resolve("reset.request.json"), LinkOption.NOFOLLOW_LINKS);
        if (expected != null) {
            if (protectedFromCleanup(name)) {
                status.tryTransition(ServerState.UNAVAILABLE, logger);
                return;
            }
            if (requestPresent || !snapshot.completes(expected) || !isServerEmpty(name)) {
                status.tryTransition(ServerState.RESETTING, logger);
                if (requestPresent && !publishingResets.contains(name)) {
                    reconcileResetBootLocked(name, expected, snapshot);
                }
                // Retry a failed publication with the same identity. Never replace a
                // newer on-disk request, or interrupt an executor that has acknowledged it.
                if (!requestPresent && !publishingResets.contains(name) && isServerEmpty(name)
                    && confirmed(name, expected.previousGenerationId(), expected.previousRunId(), snapshot)
                    && Files.isRegularFile(pendingFile)) {
                    ResetRequest retry = expected.withPreviousBootId(snapshot.bootId());
                    if (!retry.equals(expected)) {
                        try {
                            FileResetSignaller.writeAtomic(pendingFile, GSON.toJson(retry));
                            pendingResets.put(name, retry);
                        } catch (IOException e) {
                            logger.warn("[linkedhardcore] Could not rebind missing request for {}", name, e);
                            return;
                        }
                    }
                    publishResetLocked(name, retry);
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
        refreshServerLocked(name);
        ServerStatus status = servers.get(name);
        BackendSnapshot snapshot = snapshot(name);
        return status != null && status.is(ServerState.READY) && snapshot != null && snapshot.prepared()
            && snapshot.worldRunId() == null && unassigned(name, snapshot.generationId())
            && !snapshot.generationId().equals(consumedGenerations.get(name)) && isServerEmpty(name)
            && !resetAfterTransfer.containsKey(name)
            && !pendingResets.containsKey(name) && !resetFileExists(name, "reset.pending.json")
            && !resetFileExists(name, "reset.request.json");
    }

    private boolean unassigned(String name, String generation) {
        try {
            RunAssignment prior = RunAssignment.read(file(name, "modifier.json"));
            return prior == null || !generation.equals(prior.generationId());
        } catch (IllegalStateException invalid) {
            return false;
        }
    }

    private BackendSnapshot snapshot(String name) {
        PluginConfig.BackendServer backend = config.backendServers().get(name);
        return backend == null ? null : BackendSnapshot.read(backend, config.statusStaleSeconds());
    }

    private boolean resetFileExists(String name, String file) {
        return !Files.notExists(file(name, file), LinkOption.NOFOLLOW_LINKS);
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
            || !confirmed(name, expected.previousGenerationId(), expected.previousRunId(), snapshot)) return;
        Path dir = Path.of(config.backendServers().get(name).statusFile()).getParent();
        try {
            ResetRequest durable = CheckpointJson.exact(dir.resolve("reset.pending.json"), ResetRequest.class);
            ResetRequest published = CheckpointJson.exact(dir.resolve("reset.request.json"), ResetRequest.class);
            if (!expected.equals(durable) || published == null || !published.validFor(expected.serverId())
                || !expected.withPreviousBootId(published.previousBootId()).equals(published)) return;
            ResetRequest rebound = expected.withPreviousBootId(snapshot.bootId());
            if (expected.equals(rebound) && published.equals(rebound)) return;
            // Persist first so a failed request write (or proxy restart between writes) can retry the same reset.
            FileResetSignaller.writeAtomic(dir.resolve("reset.pending.json"), GSON.toJson(rebound));
            pendingResets.put(name, rebound);
            if (!published.equals(rebound)) publishResetLocked(name, rebound);
        } catch (IOException e) {
            logger.warn("[linkedhardcore] Could not reconcile reset boot for '{}'; retaining the reset latch", name, e);
        }
    }

    public boolean onBackendJoined(String name, Player player) {
        UUID playerId = player.getUniqueId();
        synchronized (transferLock) {
            if (blocked(name)) return false;
            if (pending == null) {
                if (currentWorld == null || !name.equals(currentWorld.serverName)
                    || !matches(name, currentWorld.generationId)) return false;
                activateCurrent();
                consumedGenerations.put(name, currentWorld.generationId);
            } else if (pending.sourceNames.contains(name)) {
                if ((pending.phase != TransferPhase.WAITING_FOR_DESTINATION && pending.phase != TransferPhase.COUNTDOWN)
                    || !matches(name, pending.sourceGenerations.get(name))) return false;
                publishEndLocked();
                sendToSource(name, controlFrame());
                return true;
            } else {
                if (!name.equals(pending.destinationName) || playerId == null
                    || (pending.phase != TransferPhase.CONNECTING && pending.phase != TransferPhase.RECOVERING
                        && pending.phase != TransferPhase.COMMITTING) || !heldDestination()) return false;
                if (pending.arrivals.get(playerId) == player) return true; // Future completed before post-connect.
                if (!pending.outstanding.contains(playerId)) return false;
                consumedGenerations.put(name, pending.destinationGenerationId);
                // A reconnect has no connection future owned by this proxy. Its post-connect
                // callback is the arrival proof for exactly one interrupted participant.
                if (pending.phase == TransferPhase.RECOVERING) {
                    if (pending.reconnects.get(playerId) != player) return false;
                    pending.outstanding.remove(playerId);
                    try {
                        checkpointLifecycle(pending);
                    } catch (RuntimeException e) {
                        pending.outstanding.add(playerId);
                        throw e;
                    }
                    pending.arrivals.put(playerId, player);
                    pending.reconnects.remove(playerId);
                    advancePendingLocked();
                }
            }
            servers.get(name).tryTransition(ServerState.LIVE, logger);
            return true;
        }
    }

    private void activateCurrent() {
        assign(currentWorld.serverName, currentWorld.generationId, activeRunId(currentWorld.generationId),
            RunAssignment.State.ACTIVE, null);
    }

    public Optional<RegisteredServer> initialServer() {
        synchronized (transferLock) {
            pollBackends();
            if (pending != null) return Optional.empty();
            if (currentWorld != null) {
                return matches(currentWorld.serverName, currentWorld.generationId)
                    ? proxy.getServer(currentWorld.serverName) : Optional.empty();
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

        if (blocked(name) || "resetting".equals(snapshot.state()) || snapshot.retiredRunId() != null
            || !matches(name, snapshot.generationId())) return Optional.empty();
        CurrentWorld selected = new CurrentWorld(name, snapshot.generationId());
        checkpoint(selected, null, null, resetAfterTransfer, resetRunIds);
        currentWorld = selected;
        activateCurrent();
        return server;
    }

    public Optional<RegisteredServer> connectionServer(Player player, String requestedName) {
        synchronized (transferLock) {
            boolean initial = player.getCurrentServer().isEmpty();
            if (pending != null && (pending.phase == TransferPhase.CONNECTING || pending.phase == TransferPhase.RECOVERING)) {
                if ((initial && pending.phase != TransferPhase.RECOVERING)
                    || (!initial && !requestedName.equals(pending.destinationName))) return Optional.empty();
                if (!reservedFor(player.getUniqueId())) return Optional.empty();
                Optional<RegisteredServer> destination = proxy.getServer(pending.destinationName);
                if (destination.isPresent() && pending.phase == TransferPhase.RECOVERING) {
                    pending.reconnects.put(player.getUniqueId(), player);
                }
                return destination;
            }
            return initialServer().filter(server -> initial || requestedName.equals(server.getServerInfo().getName()));
        }
    }

    private boolean reservedFor(UUID playerId) {
        return playerId != null && pending.outstanding.contains(playerId)
            && heldDestination();
    }

    private boolean heldDestination() {
        return matches(pending.destinationName, pending.destinationGenerationId)
            && new RunAssignment(pending.destinationGenerationId, pending.runId, RunAssignment.State.HOLD, null)
                .equals(RunAssignment.read(file(pending.destinationName, "modifier.json")));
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
        checkpoint(currentWorld, currentRunId, transfer, resetAfterTransfer, resetRunIds);
    }

    private void checkpoint(CurrentWorld world, String runId, PendingTransfer transfer,
                            Map<String, String> generations, Map<String, String> runs) {
        if (currentWorldFile == null) return;
        SavedLifecycle body = new SavedLifecycle(2, world == null ? null : world.serverName,
            world == null ? null : world.generationId, transfer == null ? null : transfer.save(),
            Map.copyOf(generations), runId, Map.copyOf(runs));
        try {
            FileResetSignaller.writeAtomic(currentWorldFile, GSON.toJson(body));
        } catch (IOException e) {
            throw new IllegalStateException("Could not checkpoint linked-run lifecycle; routing must wait", e);
        }
    }

    private void loadLifecycle() {
        if (currentWorldFile == null || Files.notExists(currentWorldFile, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            var object = CheckpointJson.object(currentWorldFile);
            if (!object.has("schemaVersion")) object.addProperty("schemaVersion", 0);
            SavedLifecycle saved = CheckpointJson.exact(object, SavedLifecycle.class);
            if (saved == null || (saved.schemaVersion < 0 || saved.schemaVersion > 2)) throw new IOException("Invalid lifecycle schema");
            if (saved.schemaVersion == 0 && (saved.pendingTransfer != null || saved.resetAfterTransfer != null
                || saved.runId != null || saved.resetRunIds != null)) throw new IOException("Invalid legacy world pointer");
            if (saved.schemaVersion == 2 && (saved.resetAfterTransfer == null || saved.resetRunIds == null))
                throw new IOException("Missing cleanup journal");
            if (saved.serverName != null || saved.generationId != null) {
                if (!config.backendServers().containsKey(saved.serverName) || saved.generationId == null
                    || saved.generationId.isBlank()) throw new IOException("Invalid current world identity");
                currentWorld = new CurrentWorld(saved.serverName, saved.generationId);
            }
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
                if (currentWorld != null && transfer.phase != TransferPhase.COMMITTING
                    && !currentWorld.generationId.equals(transfer.sourceGenerations.get(currentWorld.serverName)))
                    throw new IOException("Ended current world is missing from sources");
                pending = new PendingTransfer(transfer.sourceGenerations.keySet());
                pending.runId = transfer.runId;
                pending.sourceGenerations.putAll(transfer.sourceGenerations);
                pending.destinationName = transfer.destinationName;
                pending.destinationGenerationId = transfer.destinationGenerationId;
                pending.deathCounter = transfer.deathCounter;
                if (saved.schemaVersion == 2) {
                    if (transfer.sourceRuns == null || !validGenerations(transfer.sourceRuns)
                        || !transfer.sourceRuns.keySet().equals(transfer.sourceGenerations.keySet())
                        || transfer.outstanding == null || transfer.outstanding.contains(null)
                        || (transfer.phase != TransferPhase.CONNECTING && transfer.phase != TransferPhase.RECOVERING
                            && !transfer.outstanding.isEmpty()))
                        throw new IOException("Invalid transfer participants or source runs");
                    pending.sourceRuns.putAll(transfer.sourceRuns);
                    pending.outstanding.addAll(transfer.outstanding);
                } else {
                    if (transfer.phase == TransferPhase.CONNECTING || transfer.phase == TransferPhase.RECOVERING)
                        throw new IOException("Interrupted legacy transfer has no arrival evidence. Reconcile participants before upgrading");
                    transfer.sourceGenerations.forEach((name, generation) -> pending.sourceRuns.put(name,
                        transfer.phase == TransferPhase.COMMITTING ? "initial-" + generation : activeRunId(generation)));
                }
                pending.phase = switch (transfer.phase) {
                    case COUNTDOWN -> TransferPhase.WAITING_FOR_DESTINATION;
                    case CONNECTING -> TransferPhase.RECOVERING;
                    default -> transfer.phase;
                };
            }
            if (saved.resetAfterTransfer != null) {
                if (!validGenerations(saved.resetAfterTransfer)) throw new IOException("Invalid reset cleanup");
                resetAfterTransfer.putAll(saved.resetAfterTransfer);
                if (saved.resetRunIds != null) {
                    if (!validGenerations(saved.resetRunIds) || !resetAfterTransfer.keySet().containsAll(saved.resetRunIds.keySet()))
                        throw new IOException("Invalid retired run identities");
                    resetRunIds.putAll(saved.resetRunIds);
                }
                for (String name : resetAfterTransfer.keySet()) {
                    if (protectedFromCleanup(name)) throw new IOException("Current or reserved world scheduled for cleanup");
                }
            }
            if (currentWorld == null && pending == null) throw new IOException("Missing current run");
        } catch (Exception e) {
            throw new IllegalStateException("Could not restore linked-run lifecycle " + currentWorldFile, e);
        }
    }

    private boolean validGenerations(Map<String, String> generations) {
        return generations.entrySet().stream().allMatch(entry -> config.backendServers().containsKey(entry.getKey())
            && entry.getValue() != null && !entry.getValue().isBlank());
    }

    private void advancePendingLocked() {
        if (pending == null || pending.phase == TransferPhase.CONNECTING) return;
        if (pending.phase == TransferPhase.COMMITTING) {
            finishCommitLocked();
            return;
        }
        publishEndLocked();
        if (!endTimerLocked()) return;
        if (pending.phase == TransferPhase.RECOVERING) {
            if (matches(pending.destinationName, pending.destinationGenerationId)) {
                holdDestination();
                if (pending.outstanding.isEmpty()) commitIfSafe();
            }
            return;
        }

        if (pending.phase == TransferPhase.COUNTDOWN && !stillPrepared()) {
            pending.destinationName = null;
            pending.destinationGenerationId = null;
            pending.phase = TransferPhase.WAITING_FOR_DESTINATION;
            pending.token = null;
            pending.ready.clear();
            pending.lastSend = 0;
            // Recovery also forgets any previous countdown and obtains a new token.
            publishEndLocked();
        }
        if (pending.phase == TransferPhase.WAITING_FOR_DESTINATION) {
            Optional<RegisteredServer> ready = findReadyBackendExcept(pending.sourceNames);
            if (ready.isPresent()) {
                String name = ready.get().getServerInfo().getName();
                BackendSnapshot candidate = snapshot(name);
                if (candidate != null && candidate.prepared()) {
                    pending.destinationName = name;
                    pending.destinationGenerationId = candidate.generationId();
                    pending.token = UUID.randomUUID();
                    pending.lastSend = 0;
                    try {
                        setPhase(TransferPhase.COUNTDOWN);
                    } catch (RuntimeException e) {
                        pending.token = null;
                        throw e;
                    }
                    publishEndLocked();
                }
            }
        }
        Set<String> occupied = activeBackendServers();
        if (pending.phase == TransferPhase.COUNTDOWN && pending.sourceNames.containsAll(occupied)
            && pending.ready.containsAll(occupied) && stillPrepared()) {
            beginConnections();
            return;
        }
        long now = nanoTime.getAsLong();
        if (pending.lastSend == 0 || now - pending.lastSend >= 2_000_000_000L) {
            pending.lastSend = now;
            for (String source : pending.sourceNames) sendToSource(source, controlFrame());
        }
    }

    private void setPhase(TransferPhase next) {
        TransferPhase previous = pending.phase;
        pending.phase = next;
        try {
            checkpointLifecycle(pending);
        } catch (RuntimeException e) {
            pending.phase = previous;
            throw e;
        }
    }

    private boolean stillPrepared() {
        if (!isPreparedDestinationLocked(pending.destinationName)) return false;
        BackendSnapshot candidate = snapshot(pending.destinationName);
        return candidate != null && candidate.prepared() && candidate.generationId().equals(pending.destinationGenerationId);
    }

    private byte[] controlFrame() {
        return pending.token == null ? Protocol.encodeWaitForServer() : Protocol.encodePrepareTransfer(pending.token);
    }

    private void sendToSource(String name, byte[] frame) {
        try {
            proxy.getServer(name).filter(server -> !server.getPlayersConnected().isEmpty())
                .ifPresent(server -> server.sendPluginMessage(Protocol.CHANNEL, frame));
        } catch (RuntimeException e) {
            logger.warn("[linkedhardcore] Will retry transfer message for {}", name, e);
        }
    }

    private void holdDestination() {
        assign(pending.destinationName, pending.destinationGenerationId, pending.runId, RunAssignment.State.HOLD, null);
    }

    private void beginConnections() {
        PendingTransfer transfer = pending;
        RegisteredServer destination = proxy.getServer(transfer.destinationName).orElse(null);
        if (destination == null) return;
        Map<UUID, Player> participants = new LinkedHashMap<>();
        for (String name : transfer.sourceNames) {
            RegisteredServer server = proxy.getServer(name).orElse(null);
            if (server == null) return;
            for (Player player : server.getPlayersConnected()) {
                UUID id = player.getUniqueId();
                if (id == null || participants.put(id, player) != null) return;
            }
        }
        transfer.outstanding.clear();
        transfer.outstanding.addAll(participants.keySet());
        try {
            setPhase(TransferPhase.CONNECTING);
        } catch (RuntimeException failure) {
            transfer.outstanding.clear();
            throw failure;
        }
        try {
            holdDestination();
        } catch (RuntimeException e) {
            // No request has left this proxy. The durable cohort can reconnect after repair.
            transfer.phase = TransferPhase.RECOVERING;
            throw e;
        }
        Map<UUID, CompletableFuture<Boolean>> outcomes = new LinkedHashMap<>();
        for (var entry : participants.entrySet()) {
            Player player = entry.getValue();
            try {
                outcomes.put(entry.getKey(), player.createConnectionRequest(destination).connect()
                    .thenApply(result -> result != null && result.isSuccessful()
                        && result.getAttemptedConnection() != null
                        && transfer.destinationName.equals(result.getAttemptedConnection().getServerInfo().getName())
                        && player.getCurrentServer().map(c -> transfer.destinationName.equals(c.getServerInfo().getName())).orElse(false))
                    .exceptionally(error -> false));
            } catch (RuntimeException e) {
                logger.warn("[linkedhardcore] Transfer request failed for {}", entry.getKey(), e);
                outcomes.put(entry.getKey(), CompletableFuture.completedFuture(false));
            }
        }
        CompletableFuture.allOf(outcomes.values().toArray(CompletableFuture[]::new)).whenComplete((unused, error) -> {
            synchronized (transferLock) {
                if (pending != transfer || pending.phase != TransferPhase.CONNECTING) return;
                transfer.phase = TransferPhase.RECOVERING;
                try {
                    if (error == null && heldDestination()) {
                        outcomes.forEach((id, result) -> {
                            if (Boolean.TRUE.equals(result.getNow(false))) {
                                transfer.outstanding.remove(id);
                                transfer.arrivals.put(id, participants.get(id));
                            }
                        });
                    }
                    if (!transfer.outstanding.isEmpty()) checkpointLifecycle(transfer);
                    else commitIfSafe();
                } catch (RuntimeException e) {
                    logger.error("[linkedhardcore] Transfer held. Polling will retry the checkpoint", e);
                }
            }
        });
    }

    private void commitIfSafe() {
        if (!pending.outstanding.isEmpty() || !pending.sourceNames.stream().allMatch(this::isServerEmpty)
            || !heldDestination()) return;
        CurrentWorld destination = new CurrentWorld(pending.destinationName, pending.destinationGenerationId);
        pending.phase = TransferPhase.COMMITTING;
        try {
            checkpoint(destination, pending.runId, pending, resetAfterTransfer, resetRunIds);
        } catch (RuntimeException e) {
            pending.phase = TransferPhase.RECOVERING;
            throw e;
        }
        currentWorld = destination;
        currentRunId = pending.runId;
        finishCommitLocked();
    }

    private void finishCommitLocked() {
        if (!matches(currentWorld.serverName, currentWorld.generationId)
            || !pending.sourceNames.stream().allMatch(this::isServerEmpty)) return;
        holdDestination();
        if (pending.deathCounter != null && !saveDeathCountersLocked()) return;
        if (!pending.timerStarted) {
            onNewRun.accept(pending.runId);
            pending.timerStarted = true;
        }
        Map<String, String> generations = new LinkedHashMap<>(resetAfterTransfer);
        Map<String, String> runs = new LinkedHashMap<>(resetRunIds);
        generations.putAll(pending.sourceGenerations);
        runs.putAll(pending.sourceRuns);
        checkpoint(currentWorld, currentRunId, null, generations, runs);
        resetAfterTransfer.putAll(pending.sourceGenerations);
        resetRunIds.putAll(pending.sourceRuns);
        consumedGenerations.put(currentWorld.serverName, currentWorld.generationId);
        servers.get(currentWorld.serverName).tryTransition(ServerState.LIVE, logger);
        pending = null;
        activateCurrent();
        processResetCleanupLocked();
    }

    private boolean confirmed(String name, String generation, String run, BackendSnapshot observed) {
        return observed != null && observed.confirmsRetirement(generation, run)
            && new RunAssignment(generation, run, RunAssignment.State.RETIRED, null)
                .equals(RunAssignment.read(file(name, "modifier.json")));
    }

    private boolean protectedFromCleanup(String name) {
        return (currentWorld != null && name.equals(currentWorld.serverName))
            || (pending != null && (pending.sourceNames.contains(name) || name.equals(pending.destinationName)));
    }

    private void processResetCleanupLocked() {
        Map<String, String> keep = new LinkedHashMap<>(resetAfterTransfer);
        Map<String, String> keepRuns = new LinkedHashMap<>(resetRunIds);
        for (String name : resetAfterTransfer.keySet()) {
            if (protectedFromCleanup(name)) throw new IllegalStateException("Conflicting reset cleanup for " + name);
            servers.get(name).tryTransition(ServerState.RESETTING, logger);
            String run = resetRunIds.get(name);
            String generation = resetAfterTransfer.get(name);
            if (run == null || !isServerEmpty(name) || publishingResets.contains(name)) continue;
            BackendSnapshot observed = snapshot(name);
            if (observed == null) continue;
            try {
                Path latch = file(name, "reset.pending.json");
                // A crash may leave both journals, or the executor may have finished before
                // the lifecycle file was compacted. The matching durable latch takes over.
                if (Files.notExists(latch, LinkOption.NOFOLLOW_LINKS)) {
                    if (!generation.equals(observed.generationId()) || resetFileExists(name, "reset.request.json")) continue;
                    // A legacy/offline handoff can finish before the backend sees its first
                    // assignment. RETIRED must never be the source of its own run proof.
                    if (!Boolean.FALSE.equals(observed.resetSupported()) && !run.equals(observed.worldRunId())) {
                        if (observed.worldRunId() == null) assign(name, generation, run, RunAssignment.State.ENDED, null);
                        continue;
                    }
                    assign(name, generation, run, RunAssignment.State.RETIRED, null);
                    if (!confirmed(name, generation, run, observed)) continue;
                    ResetRequest request = pendingResets.computeIfAbsent(name, key ->
                        ResetRequest.create(observed.serverId(), generation, observed.bootId(), run));
                    if (!request.previousBootId().equals(observed.bootId())) {
                        request = request.withPreviousBootId(observed.bootId());
                        pendingResets.put(name, request);
                    }
                    publishResetLocked(name, request);
                }
                if (Files.exists(latch)) {
                    ResetRequest saved = CheckpointJson.exact(latch, ResetRequest.class);
                    if (saved != null && saved.validFor(observed.serverId()) && generation.equals(saved.previousGenerationId())
                        && run.equals(saved.previousRunId()) && saved.equals(pendingResets.getOrDefault(name, saved))) {
                        pendingResets.put(name, saved);
                        keep.remove(name);
                        keepRuns.remove(name);
                    }
                }
            } catch (IOException | RuntimeException e) {
                logger.warn("[linkedhardcore] Cleanup remains pending for {}", name, e);
            }
        }
        if (!keep.equals(resetAfterTransfer)) {
            checkpoint(currentWorld, currentRunId, pending, keep, keepRuns);
            resetAfterTransfer.keySet().retainAll(keep.keySet());
            resetRunIds.keySet().retainAll(keepRuns.keySet());
        }
    }

    private record CurrentWorld(String serverName, String generationId) { }
    private record SavedLifecycle(int schemaVersion, String serverName, String generationId,
                                  SavedTransfer pendingTransfer, Map<String, String> resetAfterTransfer,
                                  String runId, Map<String, String> resetRunIds) { }
    private record SavedTransfer(String runId, TransferPhase phase, Map<String, String> sourceGenerations,
                                 String destinationName, String destinationGenerationId,
                                 DeathCounterState.DeathRecord deathCounter, Map<String, String> sourceRuns,
                                 Set<UUID> outstanding) { }

    private Set<String> activeBackendServers() {
        LinkedHashSet<String> active = new LinkedHashSet<>();
        for (String name : config.backendServers().keySet()) {
            proxy.getServer(name).filter(server -> !server.getPlayersConnected().isEmpty()).ifPresent(server -> active.add(name));
        }
        return active;
    }

    private void markSourcesTransferringLocked(Set<String> sourceNames) {
        for (String sourceName : sourceNames) {
            ServerStatus status = servers.get(sourceName);
            if (status == null || status.is(ServerState.TRANSFERRING) || blocked(sourceName)) continue;
            status.tryTransition(ServerState.LIVE, logger);
            status.tryTransition(ServerState.TRANSFERRING, logger);
        }
    }

    private boolean isServerEmpty(String serverName) {
        return proxy.getServer(serverName).map(server -> server.getPlayersConnected().isEmpty()).orElse(false);
    }

    private void broadcastCounters() {
        for (String name : config.backendServers().keySet()) {
            try {
                proxy.getServer(name).ifPresent(server -> DeathCounterBroadcaster.send(server, deathCounters));
            } catch (RuntimeException e) {
                logger.warn("[linkedhardcore] Could not deliver counters to {}", name, e);
            }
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

    private enum TransferPhase {
        WAITING_FOR_DESTINATION,
        COUNTDOWN,
        CONNECTING,
        RECOVERING,
        COMMITTING
    }

    private static final class PendingTransfer {
        private final LinkedHashSet<String> sourceNames;
        private final Map<String, String> sourceGenerations = new LinkedHashMap<>();
        private final Map<String, String> sourceRuns = new LinkedHashMap<>();
        private final Set<UUID> outstanding = new LinkedHashSet<>();
        // Session identities are local. After restart only a new authorized reconnect proves arrival.
        private final Map<UUID, Player> arrivals = new HashMap<>();
        private final Map<UUID, Player> reconnects = new HashMap<>();
        private final Set<String> ready = new LinkedHashSet<>();
        private UUID token;
        private long lastSend;
        private boolean timerEnded;
        private boolean timerStarted;
        private String runId = UUID.randomUUID().toString();
        private DeathCounterState.DeathRecord deathCounter;
        private String destinationName;
        private String destinationGenerationId;
        private TransferPhase phase;

        private SavedTransfer save() {
            return new SavedTransfer(runId, phase, Map.copyOf(sourceGenerations), destinationName,
                destinationGenerationId, deathCounter, Map.copyOf(sourceRuns), Set.copyOf(outstanding));
        }

        private PendingTransfer(Set<String> sourceNames) {
            this.sourceNames = new LinkedHashSet<>(sourceNames);
            this.phase = TransferPhase.WAITING_FOR_DESTINATION;
        }
    }
}
