package dev.linkedhardcore.velocity.routing;

import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import dev.linkedhardcore.velocity.config.PluginConfig;
import dev.linkedhardcore.velocity.death.DeathCounterState;
import dev.linkedhardcore.velocity.death.DeathCounterStore;
import dev.linkedhardcore.velocity.model.ServerState;
import dev.linkedhardcore.velocity.model.ServerStatus;
import dev.linkedhardcore.velocity.net.Protocol;
import dev.linkedhardcore.velocity.reset.ResetSignaller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import dev.linkedhardcore.velocity.status.BackendFixture;
import dev.linkedhardcore.velocity.reset.ResetRequest;
import dev.linkedhardcore.velocity.reset.FileResetSignaller;
import java.nio.file.Files;
import com.google.gson.Gson;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.argThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class TransferHandlerTest {

    private final ProxyServer proxy = mock(ProxyServer.class);
    private final RegisteredServer alpha = mock(RegisteredServer.class);
    private final RegisteredServer beta = mock(RegisteredServer.class);
    private final RegisteredServer gamma = mock(RegisteredServer.class);
    private final ServerConnection source = mock(ServerConnection.class);
    private final Player player = mock(Player.class);
    private final ConnectionRequestBuilder request = mock(ConnectionRequestBuilder.class);
    private final ResetSignaller resetSignaller = mock(ResetSignaller.class);
    private final AtomicReference<Collection<Player>> alphaPlayers = new AtomicReference<>();
    private final AtomicReference<Collection<Player>> betaPlayers = new AtomicReference<>();
    private final AtomicInteger endedRuns = new AtomicInteger();
    private final AtomicInteger newRuns = new AtomicInteger();

    @TempDir Path directory;
    private PluginConfig config;
    private TransferHandler handler;
    private Map<String, ServerStatus> statuses;

    @BeforeEach
    void setUp() throws Exception {
        ServerInfo alphaInfo = mock(ServerInfo.class);
        ServerInfo betaInfo = mock(ServerInfo.class);
        ServerInfo gammaInfo = mock(ServerInfo.class);
        when(alphaInfo.getName()).thenReturn("alpha");
        when(betaInfo.getName()).thenReturn("beta");
        when(gammaInfo.getName()).thenReturn("gamma");
        when(alpha.getServerInfo()).thenReturn(alphaInfo);
        when(beta.getServerInfo()).thenReturn(betaInfo);
        when(gamma.getServerInfo()).thenReturn(gammaInfo);
        when(source.getServerInfo()).thenReturn(alphaInfo);
        when(proxy.getServer("alpha")).thenReturn(Optional.of(alpha));
        when(proxy.getServer("beta")).thenReturn(Optional.of(beta));
        when(proxy.getServer("gamma")).thenReturn(Optional.of(gamma));

        alphaPlayers.set(List.of(player));
        betaPlayers.set(List.of());
        when(alpha.getPlayersConnected()).thenAnswer(ignored -> alphaPlayers.get());
        when(beta.getPlayersConnected()).thenAnswer(ignored -> betaPlayers.get());
        when(gamma.getPlayersConnected()).thenReturn(List.of());
        when(proxy.getAllPlayers()).thenReturn(List.of(player));
        when(player.getCurrentServer()).thenReturn(Optional.of(source));
        when(player.getUsername()).thenReturn("test-player");
        when(player.createConnectionRequest(beta)).thenReturn(request);

        LinkedHashMap<String, PluginConfig.BackendServer> backends = new LinkedHashMap<>();
        backends.put("alpha", new PluginConfig.BackendServer("alpha", "logical-a", directory.resolve("a/config/linkedhardcore/status.json").toString()));
        backends.put("beta", new PluginConfig.BackendServer("beta", "logical-b", directory.resolve("b/config/linkedhardcore/status.json").toString()));
        backends.put("gamma", new PluginConfig.BackendServer("gamma", "logical-c", directory.resolve("c/config/linkedhardcore/status.json").toString()));
        statuses = new LinkedHashMap<>();
        statuses.put("alpha", new ServerStatus("alpha", ServerState.LIVE));
        statuses.put("beta", new ServerStatus("beta", ServerState.READY));
        statuses.put("gamma", new ServerStatus("gamma", ServerState.READY));
        config = new PluginConfig(backends, 1);
        BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "world-a", "boot-a", true, 1, null);
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "world-b", "boot-b", false, 0, null);
        BackendFixture.publish(directory.resolve("c/config/linkedhardcore"), "logical-c", "world-c", "boot-c", false, 0, null);
        Files.writeString(directory.resolve("a/config/linkedhardcore/modifier.json"),
            new Gson().toJson(Map.of("generationId", "world-a", "runId", "world-a", "modifier", "none")));
        handler = new TransferHandler(proxy, config, statuses, resetSignaller,
            LoggerFactory.getLogger("test"), new DeathCounterState(), ignored -> { },
            endedRuns::incrementAndGet, newRuns::incrementAndGet);
    }

    @Test
    void lostPrepareOrReadyRetriesTheSameTokenAndRejectsStaleReplies() {
        handler.onPlayerDied(source, UUID.randomUUID());
        var frames = ArgumentCaptor.forClass(byte[].class);
        verify(alpha, org.mockito.Mockito.times(2)).sendPluginMessage(any(), frames.capture());
        byte[] prepare = frames.getAllValues().stream().filter(f -> f[0] == Protocol.OP_SCOPED_PREPARE)
            .findFirst().orElseThrow();
        clearInvocations(alpha);
        long now = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(6);
        handler.retryCountdown(now);
        handler.retryCountdown(now);
        verify(alpha).sendPluginMessage(any(), org.mockito.ArgumentMatchers.eq(prepare));
        handler.onTransferReady(source, UUID.randomUUID());
        verify(player, never()).createConnectionRequest(any());
        var bytes = java.nio.ByteBuffer.wrap(prepare, 1, 16);
        when(request.connect()).thenReturn(new CompletableFuture<>());
        handler.onTransferReady(source, new UUID(bytes.getLong(), bytes.getLong()));
        verify(player).createConnectionRequest(beta);
    }

    @Test
    void failedConnectionsNeverSignalAReset() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        CompletableFuture<ConnectionRequestBuilder.Result> connection = new CompletableFuture<>();
        when(request.connect()).thenReturn(connection);

        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        connection.complete(mock(ConnectionRequestBuilder.Result.class));

        verify(resetSignaller, never()).signalReset(any());
        assertEquals(ServerState.LIVE, statuses.get("alpha").state());
        assertEquals(ServerState.READY, statuses.get("beta").state());
        alphaPlayers.set(List.of());
        assertTrue(handler.initialServer().isEmpty());
        assertEquals(1, endedRuns.get());
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertTrue(handler.initialServer().isEmpty());
        verify(resetSignaller, never()).signalReset(any());
        assertEquals(0, newRuns.get());
    }

    @Test
    void successfulConnectionsResetUsingLogicalServerId() throws Exception {
        CompletableFuture<ConnectionRequestBuilder.Result> connection = new CompletableFuture<>();
        when(request.connect()).thenReturn(connection);
        ConnectionRequestBuilder.Result result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);

        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        assertEquals(1, endedRuns.get());
        assertEquals(0, newRuns.get());
        alphaPlayers.set(List.of());
        connection.complete(result);

        verify(resetSignaller).signalReset(argThat(reset -> reset.serverId().equals("logical-a")
            && reset.previousGenerationId().equals("world-a") && reset.previousBootId().equals("boot-a")));
        assertEquals(ServerState.RESETTING, statuses.get("alpha").state());
        assertEquals(ServerState.LIVE, statuses.get("beta").state());
        assertEquals(1, newRuns.get());
    }

    @Test
    void ignoresASecondDeathWhileCountdownIsActive() {
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onPlayerDied(source, UUID.randomUUID());

        // One death-counter snapshot and one PREPARE_TRANSFER frame; the duplicate
        // death must not trigger either frame again.
        verify(alpha, org.mockito.Mockito.times(2)).sendPluginMessage(any(), any(byte[].class));
        assertEquals(ServerState.TRANSFERRING, statuses.get("alpha").state());
        assertTrue(statuses.get("beta").is(ServerState.READY));
        assertEquals(1, endedRuns.get());
        assertEquals(0, newRuns.get());
    }

    @Test
    void preparesEveryBackendThatCurrentlyHostsLinkedPlayers() {
        betaPlayers.set(List.of(mock(Player.class)));

        handler.onPlayerDied(source, UUID.randomUUID());

        // Each occupied source receives a snapshot plus PREPARE_TRANSFER.
        verify(alpha, org.mockito.Mockito.times(2)).sendPluginMessage(any(), any(byte[].class));
        verify(beta, org.mockito.Mockito.times(2)).sendPluginMessage(any(), any(byte[].class));
        assertEquals(ServerState.TRANSFERRING, statuses.get("alpha").state());
        assertEquals(ServerState.TRANSFERRING, statuses.get("beta").state());
        assertEquals(ServerState.READY, statuses.get("gamma").state());
    }

    @Test
    void resetSchedulingGapCannotPromoteTheOldEmptySnapshot() throws Exception {
        doAnswer(invocation -> {
            ResetRequest reset = invocation.getArgument(0);
            Files.createDirectories(directory.resolve("a/config/linkedhardcore"));
            Files.writeString(directory.resolve("a/config/linkedhardcore/reset.pending.json"), new Gson().toJson(reset));
            BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "world-a", "boot-a", false, 0, null);
            handler.onServerReady("alpha");
            assertFalse(statuses.get("alpha").is(ServerState.READY));
            Files.writeString(directory.resolve("a/config/linkedhardcore/reset.request.json"), new Gson().toJson(reset));
            return null;
        }).when(resetSignaller).signalReset(any());
        completeSuccessfulTransfer();
        assertFalse(statuses.get("alpha").is(ServerState.READY));
        handler.onResetComplete("logical-a");
        assertFalse(statuses.get("alpha").is(ServerState.READY));
    }

    @Test
    void usedStandbyIsPreservedWithoutRetirementEvidence() throws Exception {
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "used-b", "boot-b", true, 0, null);
        BackendFixture.publish(directory.resolve("c/config/linkedhardcore"), "logical-c", "used-c", "boot-c", true, 0, null);
        handler.onPlayerDied(source, UUID.randomUUID());
        verify(resetSignaller, never()).signalReset(any());
        handler.onTransferReady(source);
        verify(player, never()).createConnectionRequest(any());
    }

    @Test
    void durableResetSurvivesUnavailableAndProxyRestart() throws Exception {
        ResetRequest expected = ResetRequest.create("logical-b", "world-b", "boot-b", "run-1");
        new FileResetSignaller(config, LoggerFactory.getLogger("test")).signalReset(expected);
        Files.delete(directory.resolve("b/config/linkedhardcore/reset.request.json"));
        handler.onServerReady("beta");
        assertFalse(statuses.get("beta").is(ServerState.READY));
        Files.delete(directory.resolve("b/config/linkedhardcore/status.json"));
        handler.onServerReady("beta");
        assertEquals(ServerState.UNAVAILABLE, statuses.get("beta").state());
        TransferHandler restarted = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"));
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "world-b", "boot-b", false, 0, null);
        restarted.onResetComplete("logical-b");
        assertFalse(statuses.get("beta").is(ServerState.READY));
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", expected.requestId(), "new-boot", false, 0, expected.requestId());
        restarted.onServerReady("beta");
        assertEquals(ServerState.READY, statuses.get("beta").state());
        assertFalse(Files.exists(directory.resolve("b/config/linkedhardcore/reset.pending.json")));
    }

    @Test
    void oldCompletionOrSameBootCannotSatisfyANewerReset() throws Exception {
        ResetRequest expected = ResetRequest.create("logical-b", "world-b", "boot-b", "run-1");
        new FileResetSignaller(config, LoggerFactory.getLogger("test")).signalReset(expected);
        Files.delete(directory.resolve("b/config/linkedhardcore/reset.request.json"));
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "older-reset", "older-boot", false, 0, "older-reset");
        handler.onResetComplete("logical-b");
        assertFalse(statuses.get("beta").is(ServerState.READY));
        Files.deleteIfExists(directory.resolve("b/config/linkedhardcore/reset.request.json"));
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", expected.requestId(), "boot-b", false, 0, expected.requestId());
        handler.onResetComplete("logical-b");
        assertFalse(statuses.get("beta").is(ServerState.READY));
        assertTrue(Files.exists(directory.resolve("b/config/linkedhardcore/reset.pending.json")));
    }

    @Test
    void completionIsRejectedWhileRequestFileStillExists() throws Exception {
        ResetRequest expected = ResetRequest.create("logical-b", "world-b", "boot-b", "run-1");
        new FileResetSignaller(config, LoggerFactory.getLogger("test")).signalReset(expected);
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", expected.requestId(), "new-boot", false, 0, expected.requestId());
        handler.onServerReady("beta");
        assertFalse(statuses.get("beta").is(ServerState.READY));
    }

    @Test
    void reconnectResumesTheCurrentWorldAfterLogoutAndProxyRestart() throws Exception {
        Path currentWorld = directory.resolve("current-world.json");
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            new DeathCounterState(), ignored -> { }, () -> { }, () -> { }, currentWorld);
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "world-b", "boot-b", true, 0, null);
        handler.onBackendJoined("beta");
        alphaPlayers.set(List.of());
        BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "world-a", "boot-a", true, 0, null);
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            new DeathCounterState(), ignored -> { }, () -> { }, () -> { }, currentWorld);
        assertEquals(Optional.of(beta), handler.initialServer());
        assertEquals(ServerState.LIVE, statuses.get("beta").state());
        verify(resetSignaller, never()).signalReset(any());
        Files.delete(directory.resolve("b/config/linkedhardcore/status.json"));
        assertTrue(handler.initialServer().isEmpty());
    }

    @Test
    void backendJoinLatchesUseAgainstALaggingEmptyHeartbeat() {
        handler.onBackendJoined("beta");
        handler.onServerReady("beta");
        assertEquals(ServerState.LIVE, statuses.get("beta").state());
    }

    @Test
    void unavailableDestinationIsRecheckedWhenCountdownFinishes() throws Exception {
        handler.onPlayerDied(source, UUID.randomUUID());
        Files.delete(directory.resolve("b/config/linkedhardcore/status.json"));
        handler.onTransferReady(source);
        verify(player, never()).createConnectionRequest(any());
    }

    @Test
    void transferToBResetAThenReturnToVerifiedNewA() throws Exception {
        handler = new TransferHandler(proxy, config, statuses, new FileResetSignaller(config, LoggerFactory.getLogger("test")),
            LoggerFactory.getLogger("test"));
        Files.createDirectories(directory.resolve("a/world"));
        Files.writeString(directory.resolve("a/world/previous-run"), "old A world");
        ConnectionRequestBuilder.Result success = mock(ConnectionRequestBuilder.Result.class);
        when(success.isSuccessful()).thenReturn(true);
        when(request.connect()).thenAnswer(ignored -> {
            alphaPlayers.set(List.of());
            betaPlayers.set(List.of(player));
            return CompletableFuture.completedFuture(success);
        });
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        assertEquals(ServerState.RESETTING, statuses.get("alpha").state());
        ResetRequest resetA = new Gson().fromJson(Files.readString(directory.resolve("a/config/linkedhardcore/reset.pending.json")), ResetRequest.class);
        BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "world-a", "boot-a", false, 0, null);
        handler.onResetComplete("logical-a");
        assertFalse(statuses.get("alpha").is(ServerState.READY));
        runFixtureExecutor("a", "logical-a");
        assertFalse(Files.exists(directory.resolve("a/world/previous-run")));
        BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", resetA.requestId(), "new-boot-a", false, 0, resetA.requestId());
        handler.onServerReady("alpha");
        assertEquals(ServerState.READY, statuses.get("alpha").state());
        assertFalse(Files.exists(directory.resolve("a/config/linkedhardcore/reset.pending.json")));

        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "world-b", "boot-b", true, 1, null);
        Files.createDirectories(directory.resolve("b/world"));
        Files.writeString(directory.resolve("b/world/previous-run"), "old B world");
        ServerConnection sourceB = mock(ServerConnection.class);
        ServerInfo sourceBInfo = beta.getServerInfo();
        when(sourceB.getServerInfo()).thenReturn(sourceBInfo);
        when(player.getCurrentServer()).thenReturn(Optional.of(sourceB));
        ConnectionRequestBuilder returnRequest = mock(ConnectionRequestBuilder.class);
        when(player.createConnectionRequest(alpha)).thenReturn(returnRequest);
        when(returnRequest.connect()).thenAnswer(ignored -> {
            betaPlayers.set(List.of());
            alphaPlayers.set(List.of(player));
            return CompletableFuture.completedFuture(success);
        });
        handler.onPlayerDied(sourceB, UUID.randomUUID());
        handler.onTransferReady(sourceB);
        verify(player).createConnectionRequest(alpha);
        assertEquals(ServerState.LIVE, statuses.get("alpha").state());
        assertEquals(ServerState.RESETTING, statuses.get("beta").state());
        runFixtureExecutor("b", "logical-b");
        assertFalse(Files.exists(directory.resolve("b/world/previous-run")));
    }

    @Test
    void conflictingDurableExpectationCannotBeRemovedByAnOldCompletion() throws Exception {
        ResetRequest old = ResetRequest.create("logical-b", "world-b", "boot-b", "run-1");
        FileResetSignaller signaller = new FileResetSignaller(config, LoggerFactory.getLogger("test"));
        signaller.signalReset(old);
        handler.onServerReady("beta");
        ResetRequest newer = ResetRequest.create("logical-b", "world-b", "boot-b", "run-1");
        signaller.signalReset(newer);
        Files.delete(directory.resolve("b/config/linkedhardcore/reset.request.json"));
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", old.requestId(), "new-boot", false, 0, old.requestId());
        handler.onResetComplete("logical-b");
        assertFalse(statuses.get("beta").is(ServerState.READY));
        ResetRequest retained = new Gson().fromJson(Files.readString(directory.resolve("b/config/linkedhardcore/reset.pending.json")), ResetRequest.class);
        assertEquals(newer, retained);
    }

    private void acknowledgeReset(Path dir) throws Exception {
        ResetRequest request = new Gson().fromJson(Files.readString(dir.resolve("reset.request.json")), ResetRequest.class);
        var status = new Gson().fromJson(Files.readString(dir.resolve("status.json")), com.google.gson.JsonObject.class);
        status.addProperty("playerCount", 0);
        status.addProperty("updatedAt", java.time.Instant.now().toString());
        status.addProperty("state", "resetting");
        status.addProperty("acknowledgedResetId", request.requestId());
        status.addProperty("acknowledgedRunId", request.completedRunId());
        Files.writeString(dir.resolve("status.json"), status.toString());
    }

    private void runFixtureExecutor(String directoryName, String logicalId) throws Exception {
        Path script = Path.of("../docker/entrypoint.sh").toAbsolutePath().normalize();
        acknowledgeReset(directory.resolve(directoryName).resolve("config/linkedhardcore"));
        assertTrue(Files.exists(script));
        Process process = new ProcessBuilder("bash", "-c",
            "source \"$1\"; SERVER_ID=\"$2\"; auth=$(reset_is_safe \"$3\"); complete_world_reset \"$3\" \"$auth\"", "fixture", script.toString(),
            logicalId, directory.resolve(directoryName).toString()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    @Test
    void everyoneLoggingOutDuringCountdownCanEnterTheFreshNextRun() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertEquals(Optional.of(alpha), handler.initialServer());
        handler.onPlayerDied(source, UUID.randomUUID());
        alphaPlayers.set(List.of());
        // The joining player may already exist on the proxy while not on any backend.
        assertEquals(Optional.of(beta), handler.initialServer());
        assertEquals(1, newRuns.get());
        assertEquals(ServerState.RESETTING, statuses.get("alpha").state());
        assertFalse(new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class)
            .has("pendingTransfer"));
        verify(player, never()).createConnectionRequest(any());
    }

    @Test
    void restartDuringWaitingNeverReopensTheEndedWorld() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        UUID deceased = UUID.randomUUID();
        handler = durableHandler(lifecycle, new DeathCounterState(), new FileResetSignaller(config, LoggerFactory.getLogger("test")));
        handler.initialServer();
        Files.delete(directory.resolve("b/config/linkedhardcore/status.json"));
        Files.delete(directory.resolve("c/config/linkedhardcore/status.json"));
        handler.onPlayerDied(source, deceased);
        alphaPlayers.set(List.of());
        DeathCounterState restoredCounters = new DeathCounterState();
        handler = durableHandler(lifecycle, restoredCounters, new FileResetSignaller(config, LoggerFactory.getLogger("test")));
        assertTrue(handler.initialServer().isEmpty());
        assertEquals(1, restoredCounters.count(deceased));
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "world-b", "boot-b", false, 0, null);
        assertEquals(Optional.of(beta), handler.initialServer());
        assertEquals(1, restoredCounters.count(deceased));
        assertEquals(1, newRuns.get());
    }

    @Test
    void restartDuringCountdownFinishesTheFreshNextRunWithoutAPlayerCarrier() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        handler.onPlayerDied(source, UUID.randomUUID());
        assertEquals("COUNTDOWN", new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class)
            .getAsJsonObject("pendingTransfer").get("phase").getAsString());
        alphaPlayers.set(List.of());
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertEquals(Optional.of(beta), handler.initialServer());
        assertEquals(1, newRuns.get());
    }

    @Test
    void restartDuringConnectionsResumesTheReservedWorldEvenAfterItWasUsed() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        when(request.connect()).thenReturn(new CompletableFuture<>());
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        alphaPlayers.set(List.of());
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "world-b", "boot-b", true, 0, null);
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertEquals(Optional.of(beta), handler.initialServer());
        assertEquals(1, newRuns.get());
        handler.onServerReady("alpha");
        verify(resetSignaller, never()).signalReset(any());
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.onServerReady("alpha");
        verify(resetSignaller, never()).signalReset(any());
    }

    @Test
    void resetPublicationFailureDoesNotLoseCommittedSourceCleanupOnRestart() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        org.mockito.Mockito.doThrow(new java.io.IOException("fixture publication failure"))
            .when(resetSignaller).signalReset(any());
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        completeSuccessfulTransfer();
        var saved = new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class);
        assertEquals("world-a", saved.getAsJsonObject("resetAfterTransfer").get("alpha").getAsString());
        handler = durableHandler(lifecycle, new DeathCounterState(), new FileResetSignaller(config, LoggerFactory.getLogger("test")));
        handler.onServerReady("alpha");
        assertTrue(Files.exists(directory.resolve("a/config/linkedhardcore/reset.pending.json")));
        assertEquals(Optional.of(beta), handler.initialServer());
    }

    @Test
    void corruptLifecycleCannotSilentlyReopenAnOldRun() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        Files.writeString(lifecycle, "{\"schemaVersion\":1,\"serverName\":\"unknown\",\"generationId\":\"old\"}");
        assertThrows(IllegalStateException.class, () -> durableHandler(lifecycle, new DeathCounterState(), resetSignaller));
    }

    @Test
    void anotherConnectingPlayerIsAdmittedDuringTheFirstArrivalsUseCheckpoint() throws Exception {
        when(request.connect()).thenReturn(new CompletableFuture<>());
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        Path metadata = directory.resolve("b/config/linkedhardcore/world-generation.json");
        var world = new Gson().fromJson(Files.readString(metadata), com.google.gson.JsonObject.class);
        world.addProperty("used", true);
        Files.writeString(metadata, world.toString());
        assertEquals(Optional.of(beta), handler.connectionServer(false, "beta"));
    }

    @Test
    void offlineCountdownCanRetargetAFailedDestinationToAnotherPreparedWorld() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        handler.onPlayerDied(source, UUID.randomUUID());
        Files.delete(directory.resolve("b/config/linkedhardcore/status.json"));
        alphaPlayers.set(List.of());
        assertEquals(Optional.of(gamma), handler.initialServer());
        assertEquals(1, newRuns.get());
        var saved = new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class);
        assertEquals("gamma", saved.get("serverName").getAsString());
        assertFalse(saved.has("pendingTransfer"));
    }

    @Test
    void upgradingAnEndedFlatCurrentWorldDoesNotResumeThatWorld() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        Files.writeString(lifecycle, "{\"serverName\":\"alpha\",\"generationId\":\"world-a\"}");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.recoverEndedRun(true);
        alphaPlayers.set(List.of());
        assertEquals(Optional.of(beta), handler.initialServer());
        assertEquals(1, newRuns.get());
    }

    @Test
    void restartInCommitWindowPreservesTheTargetAndRetriesCleanup() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            new DeathCounterState(), ignored -> { }, () -> { },
            (java.util.function.Consumer<String>) id -> { throw new IllegalStateException("simulated commit crash"); }, lifecycle);
        handler.initialServer();
        completeSuccessfulTransfer(); // The simulated process interruption occurs in the connection completion future.
        var saved = new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class);
        assertEquals("COMMITTING", saved.getAsJsonObject("pendingTransfer").get("phase").getAsString());
        assertEquals("beta", saved.get("serverName").getAsString());
        handler = durableHandler(lifecycle, new DeathCounterState(), new FileResetSignaller(config, LoggerFactory.getLogger("test")));
        assertEquals(Optional.of(beta), handler.initialServer());
        ResetRequest reset = new Gson().fromJson(Files.readString(directory.resolve("a/config/linkedhardcore/reset.pending.json")), ResetRequest.class);
        assertEquals("logical-a", reset.serverId());
        assertEquals("world-a", reset.previousGenerationId());
        verify(resetSignaller, never()).signalReset(any());
    }

    @Test
    void lateArrivalAtARetiredSourceCannotReplaceTheCommittedCurrentWorld() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        completeSuccessfulTransfer();
        assertFalse(handler.onBackendJoined("alpha"));
        var saved = new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class);
        assertEquals("beta", saved.get("serverName").getAsString());
    }

    @Test
    void lateSourceArrivalAfterFanOutIsDisconnectedAndDoesNotBlockCommit() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        CompletableFuture<ConnectionRequestBuilder.Result> connection = new CompletableFuture<>();
        when(request.connect()).thenReturn(connection);
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);

        Player latePlayer = mock(Player.class);
        ServerConnection lateConnection = mock(ServerConnection.class);
        ServerInfo sourceInfo = alpha.getServerInfo();
        when(lateConnection.getServerInfo()).thenReturn(sourceInfo);
        when(latePlayer.getCurrentServer()).thenReturn(Optional.of(lateConnection));
        alphaPlayers.set(List.of(latePlayer));
        doAnswer(ignored -> {
            alphaPlayers.set(List.of());
            return null;
        }).when(latePlayer).disconnect(any());
        new ServerLifecycleListener(handler, new DeathCounterState()).onServerConnected(
            new ServerPostConnectEvent(latePlayer, null));

        verify(latePlayer).disconnect(any());
        verify(lateConnection, never()).sendPluginMessage(any(), any(byte[].class));
        ConnectionRequestBuilder.Result result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);
        connection.complete(result);
        assertEquals(1, newRuns.get());
        assertEquals(ServerState.RESETTING, statuses.get("alpha").state());
        var saved = new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class);
        assertEquals("beta", saved.get("serverName").getAsString());
        assertFalse(saved.has("pendingTransfer"));
    }

    @Test
    void sourceArrivalsAreRejectedDuringRecoveryButDestinationArrivalsRemainAllowed() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        CompletableFuture<ConnectionRequestBuilder.Result> connection = new CompletableFuture<>();
        when(request.connect()).thenReturn(connection);
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertFalse(handler.onBackendJoined("alpha"));
        assertTrue(handler.onBackendJoined("beta"));
        assertEquals(0, newRuns.get());
        verify(resetSignaller, never()).signalReset(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sourceArrivalsBeforeFanOutRemainInTheWaitOrCountdownFlow(boolean waiting) throws Exception {
        if (waiting) {
            Files.delete(directory.resolve("b/config/linkedhardcore/status.json"));
            Files.delete(directory.resolve("c/config/linkedhardcore/status.json"));
        }
        handler.onPlayerDied(source, UUID.randomUUID());
        clearInvocations(alpha);

        assertTrue(handler.onBackendJoined("alpha"));
        ArgumentCaptor<byte[]> frame = ArgumentCaptor.forClass(byte[].class);
        verify(alpha).sendPluginMessage(any(), frame.capture());
        if (waiting) assertArrayEquals(Protocol.encodeWaitForServer(), frame.getValue());
        else assertEquals(Protocol.OP_SCOPED_PREPARE, frame.getValue()[0]);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 7})
    void failedDeathCheckpointDoesNotAcceptOrCountTheDeathAndCanBeRetried(int previousDeaths) throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        UUID deceased = UUID.randomUUID();
        DeathCounterState counters = new DeathCounterState();
        if (previousDeaths > 0) counters.restore(new DeathCounterState.DeathRecord(deceased, "old-name", previousDeaths));
        List<DeathCounterState.DeathRecord> before = counters.snapshot();
        AtomicInteger persistedCounters = new AtomicInteger();
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            counters, ignored -> persistedCounters.incrementAndGet(), endedRuns::incrementAndGet,
            newRuns::incrementAndGet, lifecycle);
        handler.initialServer();
        Path backup = directory.resolve("previous-current-world.json");
        Files.move(lifecycle, backup);
        String previousCheckpoint = Files.readString(backup);
        // A nonempty directory forces the real atomic replacement to fail on all platforms.
        Files.createDirectory(lifecycle);
        Path blocker = lifecycle.resolve("blocker");
        Files.writeString(blocker, "fixture");
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThrows(IllegalStateException.class, () -> handler.onPlayerDied(source, deceased));
            assertEquals(before, counters.snapshot());
            assertEquals(ServerState.LIVE, statuses.get("alpha").state());
            assertEquals(0, endedRuns.get());
            assertEquals(0, persistedCounters.get());
            verify(source, never()).sendPluginMessage(any(), any(byte[].class));
            verify(alpha, never()).sendPluginMessage(any(), any(byte[].class));
            assertEquals(previousCheckpoint, Files.readString(backup));
        }

        Files.delete(blocker);
        Files.delete(lifecycle);
        Files.move(backup, lifecycle);
        handler.onPlayerDied(source, deceased);
        handler.onPlayerDied(source, deceased); // A durable duplicate ACK must not count twice.
        assertEquals(previousDeaths + 1, counters.count(deceased));
        assertEquals(1, endedRuns.get());
        assertEquals(1, persistedCounters.get());
        verify(source, times(2)).sendPluginMessage(any(), any(byte[].class));
        var saved = new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class);
        assertEquals(previousDeaths + 1, saved.getAsJsonObject("pendingTransfer")
            .getAsJsonObject("deathCounter").get("deaths").getAsInt());
        DeathCounterState restored = new DeathCounterState();
        durableHandler(lifecycle, restored, resetSignaller);
        assertEquals(previousDeaths + 1, restored.count(deceased));
    }

    @Test
    void staleEndedTimerFromTheSourceCannotEndTheAlreadyCommittedNewWorld() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        completeSuccessfulTransfer();
        String committedRunId = new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class)
            .get("runId").getAsString();
        AtomicReference<String> repairedTimerRunId = new AtomicReference<>();
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            new DeathCounterState(), ignored -> { }, () -> { },
            (java.util.function.Consumer<String>) repairedTimerRunId::set, lifecycle);
        handler.recoverRunState(true, "old-source-run");
        assertEquals(committedRunId, repairedTimerRunId.get());
        assertEquals(Optional.of(beta), handler.initialServer());
        assertFalse(new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class).has("pendingTransfer"));
    }

    private void advertiseModifiers(String backend) throws Exception {
        Path path = directory.resolve(backend + "/config/linkedhardcore/status.json");
        var body = new Gson().fromJson(Files.readString(path), com.google.gson.JsonObject.class);
        body.add("installedModifiers", new Gson().toJsonTree(List.of("manhunt", "sharedvitals", "deathswap")));
        Files.writeString(path, body.toString());
    }

    @Test
    void replacedWorldCannotTakeOverBetweenApprovalAndArrival() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertEquals(Optional.of(alpha), handler.initialServer());
        String before = Files.readString(lifecycle);
        BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "other", "other-boot", true, 1, null);
        assertFalse(handler.onBackendJoined("alpha"));
        assertEquals(before, Files.readString(lifecycle));
        assertTrue(handler.initialServer().isEmpty());
    }

    @Test
    void successfulConnectionToReplacementCannotAuthorizeSourceReset() throws Exception {
        var future = new CompletableFuture<ConnectionRequestBuilder.Result>();
        when(request.connect()).thenReturn(future);
        handler.onPlayerDied(source, UUID.randomUUID(), "world-a");
        handler.onTransferReady(source);
        alphaPlayers.set(List.of());
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "other", "other-boot", true, 1, null);
        assertFalse(handler.onBackendJoined("beta"));
        var success = mock(ConnectionRequestBuilder.Result.class);
        when(success.isSuccessful()).thenReturn(true);
        future.complete(success);
        assertEquals(0, newRuns.get());
        verify(resetSignaller, never()).signalReset(any());
    }

    @Test
    void failedAdmissionCheckpointCannotFallThroughOrBypassRetry() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        var listener = new ServerLifecycleListener(handler, new DeathCounterState());
        when(player.getCurrentServer()).thenReturn(Optional.empty());
        Files.createDirectory(lifecycle);
        for (int attempt = 0; attempt < 2; attempt++) {
            var event = new com.velocitypowered.api.event.player.ServerPreConnectEvent(player, beta);
            assertThrows(IllegalStateException.class, () -> listener.onServerPreConnect(event));
            assertFalse(event.getResult().isAllowed());
        }
        Files.delete(lifecycle);
        assertEquals(Optional.of(alpha), handler.initialServer());
    }

    @Test
    void missingModifierOrUnwritableAssignmentBlocksAdmission() throws Exception {
        alphaPlayers.set(List.of());
        BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "world-a", "boot-a", false, 0, null);
        handler.modifier("deathswap");
        assertTrue(handler.initialServer().isEmpty());
        advertiseModifiers("b");
        Path assignment = directory.resolve("b/config/linkedhardcore/modifier.json");
        Files.createDirectory(assignment);
        assertTrue(handler.initialServer().isEmpty());
        Files.delete(assignment);
        assertEquals(Optional.of(beta), handler.initialServer());
        assertTrue(Files.readString(assignment).contains("deathswap"));
    }

    @Test
    void operatorSelectionSurvivesRestartAndChangesOnlyAtFreshHandoff() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        alphaPlayers.set(List.of());
        BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "world-a", "boot-a", false, 0, null);
        advertiseModifiers("a");
        advertiseModifiers("b");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        var command = new dev.linkedhardcore.velocity.command.StatusCommand(proxy, config, statuses,
            new DeathCounterState(), handler);
        var invocation = mock(com.velocitypowered.api.command.SimpleCommand.Invocation.class);
        when(invocation.source()).thenReturn(player);
        when(invocation.arguments()).thenReturn(new String[]{"modifier", "manhunt"});
        command.execute(invocation);
        assertFalse(Files.exists(lifecycle));
        when(player.hasPermission("linkedhardcore.modifier")).thenReturn(true);
        command.execute(invocation);
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertEquals(Optional.of(alpha), handler.initialServer());
        Path a = directory.resolve("a/config/linkedhardcore/modifier.json");
        assertTrue(Files.readString(a).contains("manhunt"));
        alphaPlayers.set(List.of(player));
        handler.onBackendJoined("alpha");
        assertEquals("Current modifier: manhunt. Next fresh run: sharedvitals.", handler.modifier("sharedvitals"));
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertEquals(Optional.of(alpha), handler.initialServer());
        assertTrue(Files.readString(a).contains("manhunt"));
        Path b = directory.resolve("b/config/linkedhardcore/modifier.json");
        when(request.connect()).thenAnswer(ignored -> {
            String assignment = Files.readString(b);
            assertTrue(assignment.contains("world-b") && assignment.contains("sharedvitals"));
            alphaPlayers.set(List.of());
            var success = mock(ConnectionRequestBuilder.Result.class);
            when(success.isSuccessful()).thenReturn(true);
            return CompletableFuture.completedFuture(success);
        });
        handler.onPlayerDied(source, UUID.randomUUID(), "world-a");
        handler.onTransferReady(source);
        verify(request).connect();
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertEquals("Current modifier: sharedvitals. Next fresh run: sharedvitals.", handler.modifier("status"));
        assertEquals("Current modifier: sharedvitals. Next fresh run: none.", handler.modifier("none"));
        assertTrue(Files.readString(b).contains("sharedvitals"));
    }

    private TransferHandler durableHandler(Path lifecycle, DeathCounterState counters, ResetSignaller signaller) {
        return new TransferHandler(proxy, config, statuses, signaller, LoggerFactory.getLogger("test"), counters,
            ignored -> { }, endedRuns::incrementAndGet, newRuns::incrementAndGet, lifecycle);
    }

    @Test
    void deathInDestinationWaitsForPreviousHandoffBeforeAcceptance() {
        DeathCounterState counters = new DeathCounterState();
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            counters, ignored -> { }, endedRuns::incrementAndGet, newRuns::incrementAndGet);
        handler.onPlayerDied(source, UUID.randomUUID(), "world-a");
        UUID deceased = UUID.randomUUID();
        ServerConnection destination = mock(ServerConnection.class);
        ServerInfo destinationInfo = beta.getServerInfo();
        when(destination.getServerInfo()).thenReturn(destinationInfo);

        handler.onPlayerDied(destination, deceased, "world-b");
        verify(destination, never()).sendPluginMessage(any(), any(byte[].class));
        assertEquals(0, counters.count(deceased));

        completeSuccessfulTransfer();
        handler.onPlayerDied(destination, deceased, "world-b");
        assertEquals(1, counters.count(deceased));
        verify(destination).sendPluginMessage(Protocol.CHANNEL, Protocol.encodeAck(deceased, "world-b"));
        assertEquals(2, endedRuns.get());
    }

    @Test
    void retryCarrierCannotReplaceTheDeceasedPlayersName() {
        UUID deceased = UUID.randomUUID();
        Player carrier = mock(Player.class);
        when(carrier.getUsername()).thenReturn("surviving-carrier");
        when(source.getPlayer()).thenReturn(carrier);
        when(proxy.getPlayer(deceased)).thenReturn(Optional.of(player));
        DeathCounterState counters = new DeathCounterState();
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            counters, ignored -> { });

        handler.onPlayerDied(source, deceased, "world-a");

        assertEquals(List.of(new DeathCounterState.DeathRecord(deceased, "test-player", 1)), counters.snapshot());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedConnectingCheckpointCanRetryWithoutRestart(boolean offline) throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        handler.onPlayerDied(source, UUID.randomUUID());
        String countdown = Files.readString(lifecycle);
        Files.delete(lifecycle);
        Files.createDirectory(lifecycle);
        Files.writeString(lifecycle.resolve("blocker"), "fixture");
        if (offline) alphaPlayers.set(List.of());
        assertThrows(IllegalStateException.class, () -> {
            if (offline) handler.initialServer();
            else handler.onTransferReady(source);
        });
        // Polling during the outage must keep the transition retryable too.
        assertThrows(IllegalStateException.class, () -> handler.onServerReady("beta"));
        verify(player, never()).createConnectionRequest(any());
        Files.delete(lifecycle.resolve("blocker"));
        Files.delete(lifecycle);
        Files.writeString(lifecycle, countdown);
        if (offline) {
            assertEquals(Optional.of(beta), handler.initialServer());
        } else {
            // Production retries through readiness polling; the countdown response was one-shot.
            handler.onServerReady("beta");
            when(request.connect()).thenReturn(new CompletableFuture<>());
            handler.onTransferReady(source);
            verify(player).createConnectionRequest(beta);
        }
    }

    @Test
    void resetPublicationAfterBackendRestartRebindsOnlyTheSameEmptyWorld() throws Exception {
        FileResetSignaller files = new FileResetSignaller(config, LoggerFactory.getLogger("test"));
        AtomicReference<ResetRequest> original = new AtomicReference<>();
        doAnswer(invocation -> {
            ResetRequest reset = invocation.getArgument(0);
            original.compareAndSet(null, reset);
            // Model the replacement JVM passing its boot request check between
            // the proxy's identity capture and the actual request publication.
            BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "world-a", "replacement-boot", true, 0, null);
            files.signalReset(reset);
            Path status = directory.resolve("a/config/linkedhardcore/status.json");
            var body = new Gson().fromJson(Files.readString(status), com.google.gson.JsonObject.class);
            body.addProperty("state", "resetting");
            Files.writeString(status, body.toString());
            return null;
        }).when(resetSignaller).signalReset(any());
        completeSuccessfulTransfer();
        handler.onServerReady("alpha");
        Path resetDir = directory.resolve("a/config/linkedhardcore");
        ResetRequest rebound = new Gson().fromJson(Files.readString(resetDir.resolve("reset.request.json")), ResetRequest.class);
        assertEquals("replacement-boot", rebound.previousBootId());
        assertEquals(original.get().requestId(), rebound.requestId());
        assertEquals(original.get().requestedAt(), rebound.requestedAt());
        assertEquals("world-a", rebound.previousGenerationId());
        assertEquals(rebound, new Gson().fromJson(Files.readString(resetDir.resolve("reset.pending.json")), ResetRequest.class));
        assertEquals(ServerState.RESETTING, statuses.get("alpha").state());
        Path script = Path.of("../docker/entrypoint.sh").toAbsolutePath().normalize();
        acknowledgeReset(resetDir);
        Process check = new ProcessBuilder("bash", "-c",
            "source \"$1\"; SERVER_ID=logical-a; reset_is_safe \"$2\"", "fixture",
            script.toString(), directory.resolve("a").toString()).redirectErrorStream(true).start();
        String output = new String(check.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, check.waitFor(), output);
    }

    @ParameterizedTest
    @ValueSource(strings = {"occupied", "proxy-occupied", "generation", "stale", "conflict"})
    void replacementBootCannotRebindWithoutMatchingEmptyFreshEvidence(String condition) throws Exception {
        FileResetSignaller files = new FileResetSignaller(config, LoggerFactory.getLogger("test"));
        doAnswer(invocation -> { files.signalReset(invocation.getArgument(0)); return null; })
            .when(resetSignaller).signalReset(any());
        completeSuccessfulTransfer();
        Path resetDir = directory.resolve("a/config/linkedhardcore");
        String original = Files.readString(resetDir.resolve("reset.pending.json"));
        BackendFixture.publish(resetDir, "logical-a", condition.equals("generation") ? "other-world" : "world-a",
            "replacement-boot", true, condition.equals("occupied") ? 1 : 0, null);
        var status = new Gson().fromJson(Files.readString(resetDir.resolve("status.json")), com.google.gson.JsonObject.class);
        status.addProperty("state", "resetting");
        if (condition.equals("stale")) status.addProperty("updatedAt", "2000-01-01T00:00:00Z");
        Files.writeString(resetDir.resolve("status.json"), status.toString());
        if (condition.equals("proxy-occupied")) alphaPlayers.set(List.of(player));
        if (condition.equals("conflict")) Files.writeString(resetDir.resolve("reset.request.json"),
            new Gson().toJson(ResetRequest.create("logical-a", "world-a", "replacement-boot", "run-1")));
        String requestBefore = Files.readString(resetDir.resolve("reset.request.json"));
        handler.onServerReady("alpha");
        assertEquals(original, Files.readString(resetDir.resolve("reset.pending.json")));
        assertEquals(requestBefore, Files.readString(resetDir.resolve("reset.request.json")));
        assertFalse(statuses.get("alpha").is(ServerState.READY));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedBootRebindPublicationCanRetry(boolean restart) throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        FileResetSignaller files = new FileResetSignaller(config, LoggerFactory.getLogger("test"));
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        AtomicInteger publications = new AtomicInteger();
        doAnswer(invocation -> {
            if (publications.incrementAndGet() == 2) throw new java.io.IOException("fixture publication interruption");
            files.signalReset(invocation.getArgument(0));
            return null;
        }).when(resetSignaller).signalReset(any());
        completeSuccessfulTransfer();
        Path resetDir = directory.resolve("a/config/linkedhardcore");
        ResetRequest original = new Gson().fromJson(Files.readString(resetDir.resolve("reset.request.json")), ResetRequest.class);
        BackendFixture.publish(resetDir, "logical-a", "world-a", "replacement-boot", true, 0, null);
        var status = new Gson().fromJson(Files.readString(resetDir.resolve("status.json")), com.google.gson.JsonObject.class);
        status.addProperty("state", "resetting");
        Files.writeString(resetDir.resolve("status.json"), status.toString());
        handler.onServerReady("alpha");
        if (restart) handler = durableHandler(lifecycle, new DeathCounterState(), files);
        handler.onServerReady("alpha");
        ResetRequest rebound = new Gson().fromJson(Files.readString(resetDir.resolve("reset.pending.json")), ResetRequest.class);
        assertEquals(original.requestId(), rebound.requestId());
        assertEquals("replacement-boot", rebound.previousBootId());
        assertEquals(rebound, new Gson().fromJson(Files.readString(resetDir.resolve("reset.request.json")), ResetRequest.class));
    }

    @Test
    void awaitingInitialAdmissionDoesNotJoinTheTransferCohort() throws Exception {
        Player joining = mock(Player.class);
        when(joining.getCurrentServer()).thenReturn(Optional.empty());
        when(proxy.getAllPlayers()).thenReturn(List.of(player, joining));
        ConnectionRequestBuilder denied = mock(ConnectionRequestBuilder.class);
        when(joining.createConnectionRequest(beta)).thenReturn(denied);
        when(denied.connect()).thenAnswer(ignored -> {
            assertEquals(Optional.empty(), handler.connectionServer(true, "beta"));
            return CompletableFuture.completedFuture(mock(ConnectionRequestBuilder.Result.class));
        });
        completeSuccessfulTransfer();
        verify(joining, never()).createConnectionRequest(any());
        assertEquals(1, newRuns.get());
        assertEquals(Optional.of(beta), handler.initialServer());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptedCounterSurvivesFailedSaveAndCommitRestart(boolean restartInCommit) throws Exception {
        UUID deceased = UUID.randomUUID();
        DeathCounterState counters = new DeathCounterState();
        counters.restore(new DeathCounterState.DeathRecord(deceased, "player", 7));
        Path counterFile = directory.resolve("death-counters.json");
        DeathCounterStore store = new DeathCounterStore(counterFile, LoggerFactory.getLogger("test"));
        store.save(counters);
        Files.delete(counterFile);
        Files.createDirectory(counterFile);
        Files.writeString(counterFile.resolve("blocker"), "fixture");
        Path lifecycle = directory.resolve("current-world.json");
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            counters, store::save, endedRuns::incrementAndGet, newRuns::incrementAndGet, lifecycle);
        handler.initialServer();
        handler.onPlayerDied(source, deceased);
        when(request.connect()).thenAnswer(ignored -> {
            alphaPlayers.set(List.of());
            ConnectionRequestBuilder.Result result = mock(ConnectionRequestBuilder.Result.class);
            when(result.isSuccessful()).thenReturn(true);
            return CompletableFuture.completedFuture(result);
        });
        handler.onTransferReady(source);
        var journal = new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class)
            .getAsJsonObject("pendingTransfer");
        assertNotNull(journal, "Accepted death must remain journaled until its counter is durable");
        assertEquals("COMMITTING", journal.get("phase").getAsString());
        verify(resetSignaller, never()).signalReset(any());
        if (restartInCommit) {
            DeathCounterState unreadable = new DeathCounterState();
            assertThrows(IllegalStateException.class, () -> store.loadInto(unreadable));
        }
        Files.delete(counterFile.resolve("blocker"));
        Files.delete(counterFile);
        if (restartInCommit) {
            counters = new DeathCounterState();
            store.loadInto(counters);
            handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
                counters, store::save, endedRuns::incrementAndGet, newRuns::incrementAndGet, lifecycle);
            assertEquals(8, counters.count(deceased));
        }
        assertEquals(Optional.of(beta), handler.initialServer());
        DeathCounterState reloaded = new DeathCounterState();
        store.loadInto(reloaded);
        assertEquals(8, reloaded.count(deceased));
        assertFalse(new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class)
            .has("pendingTransfer"));
    }

    private void completeSuccessfulTransfer() {
        ConnectionRequestBuilder.Result result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);
        when(request.connect()).thenAnswer(ignored -> {
            alphaPlayers.set(List.of());
            return CompletableFuture.completedFuture(result);
        });
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
    }

    @Test
    void legacyUnscopedWireDeathCannotAuthorizeAReset() {
        var listener = new dev.linkedhardcore.velocity.net.ProxyMessageListener(handler, LoggerFactory.getLogger("test"));
        UUID deceased = UUID.randomUUID();
        byte[] legacy = java.nio.ByteBuffer.allocate(17).put(Protocol.OP_PLAYER_DIED)
            .putLong(deceased.getMostSignificantBits()).putLong(deceased.getLeastSignificantBits()).array();
        listener.onPluginMessage(new com.velocitypowered.api.event.connection.PluginMessageEvent(
            source, player, Protocol.CHANNEL, legacy));
        assertEquals(0, endedRuns.get(), "An unscoped replay cannot identify the world it would retire");
        verify(source, never()).sendPluginMessage(any(), any(byte[].class));
        verify(alpha, never()).sendPluginMessage(any(), any(byte[].class));
        org.mockito.Mockito.verifyNoInteractions(resetSignaller);
    }


    @Test void unrelatedUsedWorldAndReplacedGenerationCannotEndCommittedRun() throws Exception {
        handler.initialServer();
        BackendFixture.publish(directory.resolve("b/config/linkedhardcore"), "logical-b", "world-b", "boot-b", true, 0, null);
        var unrelated = mock(ServerConnection.class);
        var info = beta.getServerInfo();
        when(unrelated.getServerInfo()).thenReturn(info);
        handler.onPlayerDied(unrelated, UUID.randomUUID(), "world-b");
        BackendFixture.publish(directory.resolve("a/config/linkedhardcore"), "logical-a", "new-a", "new", true, 1, null);
        handler.onPlayerDied(source, UUID.randomUUID(), "new-a");
        assertEquals(0, endedRuns.get());
        verify(unrelated, never()).sendPluginMessage(any(), any(byte[].class));
        verify(source, never()).sendPluginMessage(any(), any(byte[].class));
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void everyOccupiedSourceMustApproveAndOnlyVerifiedAssignmentsRetire(boolean missing) throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        var second = mock(Player.class);
        betaPlayers.set(List.of(second));
        Path dir = directory.resolve("b/config/linkedhardcore");
        BackendFixture.publish(dir, "logical-b", "world-b", "boot-b", true, 1, null);
        if (!missing) Files.writeString(dir.resolve("modifier.json"),
            new Gson().toJson(Map.of("generationId", "world-b", "runId", "run-b", "modifier", "none")));
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.onPlayerDied(source, UUID.randomUUID(), "world-a");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.pollServers();
        handler.onTransferReady(source);
        verify(player, never()).createConnectionRequest(any());
        assertTrue(handler.onBackendJoined("alpha"));
        betaPlayers.set(List.of());
        handler.pollServers();
        verify(player, never()).createConnectionRequest(any());
        betaPlayers.set(List.of(second));
        handler.onTransferReady(source);
        var success = mock(ConnectionRequestBuilder.Result.class);
        when(success.isSuccessful()).thenReturn(true);
        when(player.createConnectionRequest(gamma)).thenReturn(request);
        when(request.connect()).thenAnswer(call -> {
            alphaPlayers.set(List.of());
            return CompletableFuture.completedFuture(success);
        });
        betaPlayers.set(List.of());
        handler.pollServers();
        verify(player).createConnectionRequest(gamma);
        verify(resetSignaller).signalReset(argThat(r -> "world-a".equals(r.completedRunId())));
        verify(resetSignaller, times(missing ? 0 : 1)).signalReset(argThat(r -> "run-b".equals(r.completedRunId())));
        verify(resetSignaller, times(missing ? 1 : 2)).signalReset(any());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void partialFailureDisconnectsArrivalsAndRejectsLaterOnesAcrossRestart(boolean arrivalFirst) throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        var other = mock(Player.class);
        var otherRequest = mock(ConnectionRequestBuilder.class);
        when(other.getCurrentServer()).thenReturn(Optional.of(source));
        when(other.createConnectionRequest(beta)).thenReturn(otherRequest);
        when(proxy.getAllPlayers()).thenReturn(List.of(player, other));
        var good = new CompletableFuture<ConnectionRequestBuilder.Result>();
        var bad = new CompletableFuture<ConnectionRequestBuilder.Result>();
        when(request.connect()).thenReturn(good);
        when(otherRequest.connect()).thenReturn(bad);
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        var result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);
        if (arrivalFirst) {
            betaPlayers.set(List.of(player));
            assertTrue(handler.onBackendJoined("beta"));
            good.complete(result);
        }
        bad.completeExceptionally(new IllegalStateException("lost"));
        if (arrivalFirst) verify(player).disconnect(any());
        else good.complete(result);
        assertFalse(handler.onBackendJoined("beta"));
        assertFalse(handler.onBackendJoined("alpha"));
        handler = durableHandler(lifecycle, new DeathCounterState(), resetSignaller);
        assertFalse(handler.onBackendJoined("beta"));
        assertTrue(handler.initialServer().isEmpty());
        verify(resetSignaller, never()).signalReset(any());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void synchronousLaunchFailureAndDeadlinePreserveBothWorlds(boolean synchronous) throws Exception {
        handler = org.mockito.Mockito.spy(handler);
        var late = new CompletableFuture<ConnectionRequestBuilder.Result>();
        when(request.connect()).thenReturn(late);
        if (synchronous) {
            var other = mock(Player.class);
            when(other.getCurrentServer()).thenReturn(Optional.of(source));
            when(other.createConnectionRequest(beta)).thenThrow(new IllegalStateException("launch failed"));
            when(proxy.getAllPlayers()).thenReturn(List.of(player, other));
        } else {
            org.mockito.Mockito.doReturn(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException()))
                .when(handler).withDeadline(any());
        }
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        verify(request).connect();
        alphaPlayers.set(List.of());
        var result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);
        late.complete(result);
        assertFalse(handler.onBackendJoined("beta"));
        assertTrue(handler.initialServer().isEmpty());
        verify(resetSignaller, never()).signalReset(any());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void failedCommitWritesKeepAdmissionClosedAndRetryWithoutSource(boolean first) throws Exception {
        Path file = directory.resolve("current-world.json");
        Runnable obstruct = () -> {
            try {
                Files.move(file, directory.resolve("before"));
                Files.createDirectory(file);
                Files.writeString(file.resolve("blocker"), "fixture");
            } catch (java.io.IOException error) { throw new AssertionError(error); }
        };
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            new DeathCounterState(), ignored -> {}, () -> {}, () -> {
                newRuns.incrementAndGet();
                if (!first) obstruct.run();
            }, file);
        handler.initialServer();
        var connection = new CompletableFuture<ConnectionRequestBuilder.Result>();
        when(request.connect()).thenReturn(connection);
        handler.onPlayerDied(source, UUID.randomUUID());
        handler.onTransferReady(source);
        alphaPlayers.set(List.of());
        Files.delete(directory.resolve("a/config/linkedhardcore/status.json"));
        if (first) obstruct.run();
        var result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);
        connection.complete(result);
        assertThrows(IllegalStateException.class, handler::initialServer);
        assertEquals(first ? 0 : 1, newRuns.get());
        assertTrue(Files.readString(directory.resolve("before")).contains(first ? "CONNECTING" : "COMMITTING"));
        Files.delete(file.resolve("blocker"));
        Files.delete(file);
        Files.move(directory.resolve("before"), file);
        handler.pollServers();
        assertEquals(Optional.of(beta), handler.initialServer());
        assertEquals(1, newRuns.get());
        verify(resetSignaller, never()).signalReset(any());
    }

    @Test void waitingSweepsDoNotRewriteCheckpointsOrSpamWait() throws Exception {
        Path file = directory.resolve("current-world.json");
        handler = durableHandler(file, new DeathCounterState(), resetSignaller);
        handler.initialServer();
        Files.delete(directory.resolve("b/config/linkedhardcore/status.json"));
        Files.delete(directory.resolve("c/config/linkedhardcore/status.json"));
        handler.onPlayerDied(source, UUID.randomUUID());
        var marker = java.nio.file.attribute.FileTime.fromMillis(1000);
        Files.setLastModifiedTime(file, marker);
        clearInvocations(alpha);
        for (int i = 0; i < 20; i++) handler.pollServers();
        assertEquals(marker, Files.getLastModifiedTime(file));
        verify(alpha, never()).sendPluginMessage(any(), any(byte[].class));
    }

    @Test void offlineNameRefreshPersistsThroughPendingReplay() throws Exception {
        Path lifecycle = directory.resolve("current-world.json");
        var store = new DeathCounterStore(directory.resolve("counters.json"), LoggerFactory.getLogger("test"));
        var counters = new DeathCounterState();
        handler = new TransferHandler(proxy, config, statuses, resetSignaller, LoggerFactory.getLogger("test"),
            counters, store::save, () -> {}, () -> {}, lifecycle);
        UUID victim = UUID.randomUUID();
        handler.onPlayerDied(source, victim, "world-a");
        assertEquals(victim.toString(), counters.lookup(victim).playerName());
        when(player.getUniqueId()).thenReturn(victim);
        handler.refreshName(player);
        var restored = new DeathCounterState();
        store.loadInto(restored);
        durableHandler(lifecycle, restored, resetSignaller);
        assertEquals(new DeathCounterState.DeathRecord(victim, "test-player", 1), restored.lookup(victim));
    }

}
