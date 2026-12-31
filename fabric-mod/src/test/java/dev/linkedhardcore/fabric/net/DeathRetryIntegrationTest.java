package dev.linkedhardcore.fabric.net;

import com.google.gson.Gson;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import dev.linkedhardcore.fabric.config.ModConfig;
import dev.linkedhardcore.velocity.config.PluginConfig;
import dev.linkedhardcore.velocity.death.DeathCounterState;
import dev.linkedhardcore.velocity.death.DeathCounterStore;
import dev.linkedhardcore.velocity.model.ServerState;
import dev.linkedhardcore.velocity.model.ServerStatus;
import dev.linkedhardcore.velocity.net.ProxyMessageListener;
import dev.linkedhardcore.velocity.routing.TransferHandler;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DeathRetryIntegrationTest {
    @TempDir Path directory;

    @BeforeAll
    static void initializeMinecraft(@TempDir Path configDirectory) throws Exception {
        try (var loader = mockStatic(FabricLoader.class)) {
            FabricLoader fabric = mock(FabricLoader.class);
            loader.when(FabricLoader::getInstance).thenReturn(fabric);
            when(fabric.getConfigDir()).thenReturn(configDirectory);
            Class.forName(ModConfig.class.getName());
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "true,false,false", "false,true,false", "true,true,false",
                "false,false,true", "true,false,true", "false,true,true", "true,true,true"})
    void senderRetriesRejectedEventAndDelayedFramesCannotEndTheNextRun(boolean restart, boolean missingIdentity,
                                                                      boolean victory) throws Exception {
        var logger = LoggerFactory.getLogger("test");
        ProxyServer proxy = mock(ProxyServer.class);
        RegisteredServer alpha = mock(RegisteredServer.class);
        RegisteredServer beta = mock(RegisteredServer.class);
        ServerInfo alphaInfo = new ServerInfo("alpha", new java.net.InetSocketAddress("localhost", 25566));
        ServerInfo betaInfo = new ServerInfo("beta", new java.net.InetSocketAddress("localhost", 25567));
        when(alpha.getServerInfo()).thenReturn(alphaInfo);
        when(beta.getServerInfo()).thenReturn(betaInfo);
        when(proxy.getServer("alpha")).thenReturn(Optional.of(alpha));
        when(proxy.getServer("beta")).thenReturn(Optional.of(beta));
        Player player = mock(Player.class);
        ServerConnection source = mock(ServerConnection.class);
        when(source.getServerInfo()).thenReturn(alphaInfo);
        when(source.getPlayer()).thenReturn(player);
        when(player.getCurrentServer()).thenReturn(Optional.of(source));
        when(player.getUsername()).thenReturn("deceased");
        AtomicReference<List<Player>> sourcePlayers = new AtomicReference<>(List.of(player));
        when(alpha.getPlayersConnected()).thenAnswer(ignored -> sourcePlayers.get());
        when(beta.getPlayersConnected()).thenReturn(List.of());
        when(proxy.getAllPlayers()).thenReturn(List.of(player));
        LinkedHashMap<String, PluginConfig.BackendServer> backends = new LinkedHashMap<>();
        for (String name : List.of("alpha", "beta")) {
            Path dir = directory.resolve(name);
            publishWorld(dir, name, "world-" + name, name.equals("alpha"));
            backends.put(name, new PluginConfig.BackendServer(name, name, dir.resolve("status.json").toString()));
        }
        PluginConfig config = new PluginConfig(backends, 1, 60);
        Map<String, ServerStatus> statuses = new LinkedHashMap<>();
        backends.keySet().forEach(name -> statuses.put(name, new ServerStatus(name, ServerState.UNAVAILABLE)));
        DeathCounterStore store = new DeathCounterStore(directory.resolve("counters.json"), logger);
        DeathCounterState counters = new DeathCounterState();
        AtomicInteger newRuns = new AtomicInteger();
        Path lifecycle = directory.resolve("current-world.json");
        TransferHandler handler = new TransferHandler(proxy, config, statuses, ignored -> { }, logger,
            counters, store::save, () -> { }, newRuns::incrementAndGet, lifecycle);
        handler.initialServer();
        AtomicReference<ProxyMessageListener> receiver = new AtomicReference<>(new ProxyMessageListener(handler, logger));
        String previous = Files.readString(lifecycle);
        Path worldIdentity = directory.resolve("alpha/world-generation.json");
        String previousIdentity = Files.readString(worldIdentity);
        if (missingIdentity) {
            Files.delete(worldIdentity);
        } else {
            Files.delete(lifecycle);
            Files.createDirectory(lifecycle);
            Files.writeString(lifecycle.resolve("blocker"), "fixture");
        }

        ModConfig modConfig = new ModConfig("alpha", 10, 5);
        ServerPlayer deceased = mock(ServerPlayer.class);
        UUID playerId = UUID.randomUUID();
        when(deceased.getUUID()).thenReturn(playerId);
        when(player.getUniqueId()).thenReturn(playerId);
        when(deceased.getName()).thenReturn(Component.literal("deceased"));
        AtomicLong clock = new AtomicLong();
        ProxyMessenger sender = new ProxyMessenger(modConfig, () -> "world-alpha", clock::get, directory.resolve("outbox.json"));
        MinecraftServer server = mock(MinecraftServer.class);
        PlayerList playerList = mock(PlayerList.class);
        when(server.getPlayerList()).thenReturn(playerList);
        when(playerList.getPlayers()).thenReturn(List.of(deceased));
        when(proxy.getPlayer(playerId)).thenReturn(Optional.of(player));
        AtomicReference<byte[]> lastFrame = new AtomicReference<>();
        AtomicInteger rejected = new AtomicInteger();
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            networking.when(() -> ServerPlayNetworking.send(any(ServerPlayer.class), any(LinkedHardcorePayload.class)))
                .thenAnswer(invocation -> {
                    byte[] frame = ((LinkedHardcorePayload) invocation.getArgument(1)).data();
                    lastFrame.set(frame);
                    try {
                        receiver.get().onPluginMessage(new PluginMessageEvent(source, player,
                            dev.linkedhardcore.velocity.net.Protocol.CHANNEL, frame));
                    } catch (IllegalStateException expected) {
                        rejected.incrementAndGet(); // Receiver failures do not propagate back over the transport.
                    }
                    return null;
                });
            if (victory) {
                sender.prepareRunCompletion(playerId, "dragon_victory");
                sender.checkPendingAcks(server);
            } else sender.sendPlayerDied(deceased);
            assertEquals(missingIdentity ? 0 : 1, rejected.get());
            assertEquals(0, counters.count(playerId));
            verify(source, never()).sendPluginMessage(any(), any(byte[].class));
            if (missingIdentity) {
                Files.writeString(worldIdentity, previousIdentity);
            } else {
                Files.delete(lifecycle.resolve("blocker"));
                Files.delete(lifecycle);
                Files.writeString(lifecycle, previous);
            }
            sender = new ProxyMessenger(modConfig, () -> "world-alpha", clock::get, directory.resolve("outbox.json"));
            clock.set(10_001);
            sender.checkPendingAcks(server);
            assertEquals(victory ? 0 : 1, counters.count(playerId));
            verify(source).sendPluginMessage(any(), any(byte[].class));
            // Lose the ACK, discard the backend sender, and optionally restart the
            // proxy before redelivery. Acceptance and counters must recover together.
            sender = new ProxyMessenger(modConfig, () -> "world-alpha", clock::get, directory.resolve("outbox.json"));
            if (restart) {
                counters = new DeathCounterState();
                store.loadInto(counters);
                handler = new TransferHandler(proxy, config, statuses, ignored -> { }, logger,
                    counters, store::save, () -> { }, newRuns::incrementAndGet, lifecycle);
                receiver.set(new ProxyMessageListener(handler, logger));
                handler.onServerReady("beta");
            }
            clock.set(20_002);
            sender.checkPendingAcks(server);
            assertEquals(victory ? 0 : 1, counters.count(playerId));

            ConnectionRequestBuilder connection = mock(ConnectionRequestBuilder.class);
            when(player.createConnectionRequest(beta)).thenReturn(connection);
            when(connection.connect()).thenAnswer(ignored -> {
                sourcePlayers.set(List.of());
                ConnectionRequestBuilder.Result result = mock(ConnectionRequestBuilder.Result.class);
                when(result.isSuccessful()).thenReturn(true);
                when(result.getAttemptedConnection()).thenReturn(beta);
                ServerConnection arrived = mock(ServerConnection.class);
                when(arrived.getServerInfo()).thenReturn(betaInfo);
                when(player.getCurrentServer()).thenReturn(Optional.of(arrived));
                return CompletableFuture.completedFuture(result);
            });
            var assignment = new Gson().fromJson(Files.readString(directory.resolve("alpha/modifier.json")),
                com.google.gson.JsonObject.class);
            UUID token = UUID.fromString(assignment.get("transferToken").getAsString());
            receiver.get().onPluginMessage(new PluginMessageEvent(source, player,
                dev.linkedhardcore.velocity.net.Protocol.CHANNEL, Protocol.encodeTransferReady(token)));
            assertEquals(1, newRuns.get());
            if (restart) {
                counters = new DeathCounterState();
                store.loadInto(counters);
                handler = new TransferHandler(proxy, config, statuses, ignored -> { }, logger,
                    counters, store::save, () -> { }, newRuns::incrementAndGet, lifecycle);
                receiver.set(new ProxyMessageListener(handler, logger));
            }
            // A frame already in flight may arrive after commit, including after a proxy restart.
            String committedLifecycle = Files.readString(lifecycle);
            receiver.get().onPluginMessage(new PluginMessageEvent(source, player,
                dev.linkedhardcore.velocity.net.Protocol.CHANNEL, lastFrame.get()));
            assertEquals(victory ? 0 : 1, counters.count(playerId));
            assertEquals(committedLifecycle, Files.readString(lifecycle), "A stale report must not change the newer world's journal");
            assertFalse(new Gson().fromJson(Files.readString(lifecycle), com.google.gson.JsonObject.class)
                .has("pendingTransfer"));
            var acknowledgements = org.mockito.ArgumentCaptor.forClass(byte[].class);
            verify(source, atLeast(2)).sendPluginMessage(any(), acknowledgements.capture());
            byte[] expectedAck = dev.linkedhardcore.velocity.net.Protocol.encodeEventAck(playerId, "world-alpha", !victory);
            assertTrue(acknowledgements.getAllValues().stream().allMatch(frame -> java.util.Arrays.equals(expectedAck, frame)));
            sender.handleInbound(server, expectedAck);
            assertTrue(new DeathOutbox(directory.resolve("outbox.json"), "alpha").pending().isEmpty());
            sender = new ProxyMessenger(modConfig, () -> "world-alpha", clock::get, directory.resolve("outbox.json"));
            byte[] before = lastFrame.get();
            clock.set(99_999);
            sender.checkPendingAcks(server);
            assertSame(before, lastFrame.get(), "An ACKed event must stay cleared after backend restart");
            assertEquals(1, newRuns.get(), "Redelivery must not start a second transfer");
        }
    }

    @org.junit.jupiter.api.Test
    void offlineLegacyHandoffWaitsForFabricRunAndRetirementEvidence() throws Exception {
        ProxyServer proxy = mock(ProxyServer.class);
        var backends = new LinkedHashMap<String, PluginConfig.BackendServer>();
        Map<String, ServerStatus> statuses = new LinkedHashMap<>();
        for (String name : List.of("alpha", "beta")) {
            RegisteredServer server = mock(RegisteredServer.class);
            var info = new ServerInfo(name, new java.net.InetSocketAddress("localhost", 25566));
            when(server.getServerInfo()).thenReturn(info);
            when(server.getPlayersConnected()).thenReturn(List.of());
            when(proxy.getServer(name)).thenReturn(Optional.of(server));
            Path dir = directory.resolve(name);
            publishWorld(dir, name, "world-" + name, name.equals("alpha"));
            backends.put(name, new PluginConfig.BackendServer(name, name, dir.resolve("status.json").toString()));
            statuses.put(name, new ServerStatus(name, ServerState.UNAVAILABLE));
        }
        var config = new PluginConfig(backends, 1, 60);
        Path lifecycle = directory.resolve("current-world.json");
        Files.writeString(lifecycle, new Gson().toJson(Map.of("serverName", "alpha", "generationId", "world-alpha")));
        var logger = LoggerFactory.getLogger("test");
        var handler = new TransferHandler(proxy, config, statuses,
            new dev.linkedhardcore.velocity.reset.FileResetSignaller(config, logger), logger,
            new DeathCounterState(), ignored -> { }, () -> { }, () -> { }, lifecycle);
        Path dir = directory.resolve("alpha");
        var writer = new dev.linkedhardcore.fabric.status.StatusFileWriter("alpha", dir);
        writer.write(() -> 0);
        handler.recoverEndedRun(true);
        handler.pollBackends();
        Path request = dir.resolve("reset.request.json");
        assertFalse(Files.exists(request));
        assertTrue(Files.readString(dir.resolve("modifier.json")).contains("ENDED"));
        writer.write(() -> 0);
        handler.pollBackends();
        assertTrue(Files.readString(dir.resolve("modifier.json")).contains("RETIRED"));
        assertFalse(Files.exists(request));
        writer.write(() -> 0);
        handler.pollBackends();
        assertEquals(Files.readString(request), Files.readString(dir.resolve("reset.pending.json")));
        writer.write(() -> 0);
        var status = com.google.gson.JsonParser.parseString(Files.readString(dir.resolve("status.json"))).getAsJsonObject();
        var reset = com.google.gson.JsonParser.parseString(Files.readString(request)).getAsJsonObject();
        assertEquals("resetting", status.get("state").getAsString());
        assertEquals(reset.get("requestId"), status.get("resettingRequestId"));
        assertEquals(reset.get("previousRunId"), status.get("retiredRunId"));
    }

    private static void publishWorld(Path dir, String id, String generation, boolean used) throws Exception {
        Files.createDirectories(dir);
        Gson gson = new Gson();
        Files.writeString(dir.resolve("world-generation.json"), gson.toJson(Map.of(
            "schemaVersion", 2, "serverId", id, "generationId", generation, "used", used)));
        Files.writeString(dir.resolve("status.json"), gson.toJson(Map.of(
            "schemaVersion", 2, "serverId", id, "generationId", generation, "worldUsed", used, "protocolVersion", Protocol.PROTOCOL_VERSION,
            "state", used ? "live" : "ready", "playerCount", used ? 1 : 0,
            "bootId", "boot-" + id, "updatedAt", Instant.now().toString())));
    }

    @ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void twoSourceRecoveryUsesTheActualFabricAcknowledgements(boolean missingSecond) throws Exception {
        var logger = LoggerFactory.getLogger("test");
        var proxy = mock(ProxyServer.class);
        var carrier = mock(Player.class);
        var occupancy = new AtomicReference<List<Player>>(List.of(carrier));
        var worlds = new LinkedHashMap<String, dev.linkedhardcore.fabric.status.StatusFileWriter>();
        var backends = new LinkedHashMap<String, PluginConfig.BackendServer>();
        var statuses = new LinkedHashMap<String, ServerStatus>();
        var source = mock(ServerConnection.class);
        for (String id : List.of("a", "b", "c")) {
            boolean used = !id.equals("c");
            Path dir = directory.resolve(id);
            publishWorld(dir, id, "world-" + id, used);
            var writer = new dev.linkedhardcore.fabric.status.StatusFileWriter(id, dir);
            writer.write(() -> used ? 1 : 0);
            worlds.put(id, writer);
            if (used && !(missingSecond && id.equals("b"))) {
                Files.writeString(dir.resolve("modifier.json"), new Gson().toJson(Map.of(
                    "protocolVersion", 5, "state", "ACTIVE", "runId", "run-" + id, "generationId", "world-" + id, "modifier", "none")));
            }
            var info = new ServerInfo(id, new java.net.InetSocketAddress("localhost", 25000 + id.charAt(0)));
            var server = mock(RegisteredServer.class);
            when(server.getServerInfo()).thenReturn(info);
            when(proxy.getServer(id)).thenReturn(Optional.of(server));
            when(server.getPlayersConnected()).thenAnswer(ignored -> used ? occupancy.get() : List.of());
            if (id.equals("a")) when(source.getServerInfo()).thenReturn(info);
            backends.put(id, new PluginConfig.BackendServer(id, id, dir.resolve("status.json").toString()));
            statuses.put(id, new ServerStatus(id, used ? ServerState.LIVE : ServerState.READY));
        }
        var config = new PluginConfig(backends, 1, 60);
        var resets = new dev.linkedhardcore.velocity.reset.FileResetSignaller(config, logger);
        Path journal = directory.resolve("current-world.json");
        var first = new TransferHandler(proxy, config, statuses, resets, logger,
            new DeathCounterState(), ignored -> {}, () -> {}, () -> {}, journal);
        first.onPlayerDied(source, UUID.randomUUID(), "world-a");
        occupancy.set(List.of());
        var recovered = new TransferHandler(proxy, config, statuses, resets, logger,
            new DeathCounterState(), ignored -> {}, () -> {}, () -> {}, journal);
        recovered.pollBackends();
        for (int step = 0; step < 2; step++) {
            for (String id : List.of("a", "b")) worlds.get(id).write(() -> 0);
            recovered.pollBackends();
        }
        for (String id : List.of("a", "b")) {
            var dir = directory.resolve(id);
            worlds.get(id).write(() -> 0);
            var status = com.google.gson.JsonParser.parseString(Files.readString(dir.resolve("status.json"))).getAsJsonObject();
            if (missingSecond && id.equals("b")) {
                assertFalse(Files.exists(dir.resolve("reset.request.json")));
                assertFalse(status.has("retiredRunId"));
            } else {
                assertEquals("run-" + id, status.get("retiredRunId").getAsString());
                assertNotNull(status.get("resettingRequestId"));
            }
        }
    }
}
