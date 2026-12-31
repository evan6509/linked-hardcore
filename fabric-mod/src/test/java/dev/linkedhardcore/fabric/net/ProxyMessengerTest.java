package dev.linkedhardcore.fabric.net;

import dev.linkedhardcore.fabric.config.ModConfig;
import dev.linkedhardcore.fabric.death.TransferCountdown;
import dev.linkedhardcore.fabric.status.StatusFileWriter;
import dev.linkedhardcore.velocity.net.Protocol.DeathCounter;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.BlankFormat;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.GameType;
import net.minecraft.world.scores.DisplaySlot;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static dev.linkedhardcore.velocity.net.Protocol.encodeDeathCounters;
import static dev.linkedhardcore.velocity.net.Protocol.encodePrepareTransfer;
import static dev.linkedhardcore.velocity.net.Protocol.encodeRunTimer;
import static dev.linkedhardcore.velocity.net.Protocol.encodeWaitForServer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProxyMessengerTest {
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

    @Test
    void proxyFramesUpdateVanillaSidebarWithoutDroppingTheTimer() {
        MinecraftServer server = server();
        ServerScoreboard scoreboard = new ServerScoreboard(server);
        when(server.getScoreboard()).thenReturn(scoreboard);
        ProxyMessenger messenger = messenger(new AtomicLong());
        messenger.handleInbound(server, encodeRunTimer(3_723_000, true));
        messenger.handleInbound(server, encodeDeathCounters(List.of(new DeathCounter(UUID.randomUUID(), "Alex", 2))));

        var sidebar = scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR);
        assertNotNull(sidebar);
        var scores = scoreboard.listPlayerScores(sidebar);
        assertEquals(2, scores.size());
        assertTrue(scores.stream().anyMatch(row -> row.display().getString().equals("Alex") && row.value() == 2));
        messenger.handleInbound(server, encodeDeathCounters(List.of()));
        var remaining = scoreboard.listPlayerScores(sidebar);
        assertEquals(1, remaining.size());
        var timer = remaining.iterator().next();
        assertEquals("§cRun ended: 01:02:03", timer.display().getString());
        assertEquals(BlankFormat.INSTANCE, timer.numberFormatOverride());
    }

    @Test
    void duplicatePrepareKeepsDeadlineAndLostReadyRetriesWithCurrentCarrier() throws Exception {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = livingPlayer();
        MinecraftServer server = server(player);
        ProxyMessenger messenger = messenger(clock);
        assignment("ENDED", null);
        var countdown = countdown(server, messenger, clock, 5);
        UUID token = UUID.randomUUID();
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger.handleInbound(server, encodeWaitForServer());
            messenger.handleInbound(server, encodeWaitForServer());
            verify(player).setGameMode(GameType.SPECTATOR);
            var bar = ArgumentCaptor.forClass(ClientboundSetActionBarTextPacket.class);
            verify(player.connection).send(bar.capture());
            assertTrue(bar.getValue().text().getString().contains("Waiting for available server"));
            assignment("ENDED", token);
            messenger.handleInbound(server, encodePrepareTransfer(token));
            clock.set(4_999);
            messenger.handleInbound(server, encodePrepareTransfer(token));
            messenger.handleInbound(server, encodeWaitForServer());
            countdown.tick(server);
            networking.verifyNoInteractions();
            clock.set(5_000);
            countdown.tick(server);
            messenger.handleInbound(server, encodePrepareTransfer(token));
            for (int tick = 0; tick < 20; tick++) countdown.tick(server);
            var ready = ArgumentCaptor.forClass(LinkedHardcorePayload.class);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), ready.capture()), times(1));
            assertArrayEquals(Protocol.encodeTransferReady(token), ready.getValue().data());
            verify(player).setGameMode(GameType.SPECTATOR);

            ServerPlayer replacement = livingPlayer();
            when(server.getPlayerList().getPlayers()).thenReturn(List.of(replacement));
            clock.set(6_000);
            countdown.tick(server);
            verify(replacement).setGameMode(GameType.SPECTATOR);
            networking.verify(() -> ServerPlayNetworking.send(eq(replacement), ready.capture()));
            assertArrayEquals(Protocol.encodeTransferReady(token), ready.getValue().data());
            assignment("RETIRED", null);
            clock.set(7_000);
            countdown.tick(server);
            networking.verifyNoMoreInteractions();
        }
    }

    @Test
    void blockedSpectatorTransitionMustSucceedBeforeReady() throws Exception {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = livingPlayer();
        MinecraftServer server = server(player);
        ProxyMessenger messenger = messenger(clock);
        UUID token = UUID.randomUUID();
        assignment("ENDED", token);
        var countdown = countdown(server, messenger, clock, 0);
        doReturn(false).when(player).setGameMode(GameType.SPECTATOR);
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger.handleInbound(server, encodePrepareTransfer(token));
            countdown.tick(server);
            networking.verifyNoInteractions();
            when(player.gameMode()).thenReturn(GameType.SPECTATOR);
            clock.set(1_000);
            countdown.tick(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), any(LinkedHardcorePayload.class)));
        }
    }

    @Test
    void delayedPreparationAndWaitCannotOverrideCurrentTokenOrEndAnActiveRun() throws Exception {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = livingPlayer();
        MinecraftServer server = server(player);
        ProxyMessenger messenger = messenger(clock);
        assignment("ACTIVE", null);
        var countdown = countdown(server, messenger, clock, 2);
        UUID old = UUID.randomUUID(), current = UUID.randomUUID();
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger.handleInbound(server, encodeWaitForServer());
            messenger.handleInbound(server, encodePrepareTransfer(old));
            verify(player, never()).setGameMode(any());
            assignment("ENDED", old);
            messenger.handleInbound(server, encodePrepareTransfer(old));
            clock.set(1_000);
            assignment("ENDED", current);
            messenger.handleInbound(server, encodePrepareTransfer(current));
            messenger.handleInbound(server, encodePrepareTransfer(old));
            messenger.handleInbound(server, encodeWaitForServer());
            clock.set(2_000);
            countdown.tick(server);
            networking.verifyNoInteractions();
            clock.set(3_000);
            countdown.tick(server);
            var ready = ArgumentCaptor.forClass(LinkedHardcorePayload.class);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), ready.capture()));
            assertArrayEquals(Protocol.encodeTransferReady(current), ready.getValue().data());
            assignment("ENDED", null);
            clock.set(4_000);
            countdown.tick(server);
            networking.verifyNoMoreInteractions();
        }
    }

    @Test
    void pendingDeathFreezesEveryoneIncludingRestartLateJoinsAndReplacementsAndOutlivesAck() throws Exception {
        AtomicLong clock = new AtomicLong();
        ServerPlayer survivor = livingPlayer();
        MinecraftServer server = server(survivor);
        ProxyMessenger messenger = messenger(clock);
        assignment("ACTIVE", null);
        var countdown = countdown(server, messenger, clock, 5);
        UUID victim = UUID.randomUUID();
        messenger.preparePlayerDeath(victim); // Companion may crash immediately after this durable seam.
        verify(survivor).setGameMode(GameType.SPECTATOR);
        ServerPlayer replacement = livingPlayer();
        countdown.afterRespawn(replacement);
        verify(replacement).setGameMode(GameType.SPECTATOR);

        ProxyMessenger recovered = messenger(clock);
        ServerPlayer join = livingPlayer();
        server = server(join);
        var restarted = countdown(server, recovered, clock, 5);
        restarted.respawnOnJoin(join);
        verify(join).setGameMode(GameType.SPECTATOR);
        assertEquals(new DeathOutbox.Death(victim, "world-a"), recovered.preparePlayerDeath(victim));
        assertThrows(IllegalStateException.class, () -> recovered.preparePlayerDeath(join.getUUID()));
        recovered.handleInbound(server, ack(victim, "world-a"));
        assertFalse(recovered.hasPendingDeath());
        ServerPlayer late = livingPlayer();
        var afterAck = countdown(server(late), messenger(clock), clock, 5);
        afterAck.respawnOnJoin(late);
        verify(late).setGameMode(GameType.SPECTATOR);
        verify(late, never()).setGameMode(GameType.SURVIVAL);
    }

    @Test
    void holdReleasesAutomaticallyButMissingOrChangedAssignmentKeepsPlayersProtected() throws Exception {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = livingPlayer();
        MinecraftServer server = server(player);
        ProxyMessenger messenger = messenger(clock);
        var countdown = countdown(server, messenger, clock, 0);
        countdown.respawnOnJoin(player);
        verify(player).setGameMode(GameType.SPECTATOR);
        assignment("HOLD", null);
        ServerPlayer late = livingPlayer();
        when(server.getPlayerList().getPlayers()).thenReturn(List.of(player, late));
        countdown.respawnOnJoin(late);
        verify(late).setGameMode(GameType.SPECTATOR);
        clock.set(1_000);
        countdown.tick(server);
        verify(player, never()).setGameMode(GameType.SURVIVAL);
        assignment("ACTIVE", null);
        clock.set(2_000);
        countdown.tick(server);
        verify(player).setGameMode(GameType.SURVIVAL);
        verify(late).setGameMode(GameType.SURVIVAL);
        Path file = directory.resolve("modifier.json");
        Files.writeString(file, Files.readString(file).replace("run-a", "other"));
        clock.set(3_000);
        countdown.tick(server);
        verify(player, times(2)).setGameMode(GameType.SPECTATOR);
        verify(late, times(2)).setGameMode(GameType.SPECTATOR);
    }

    @Test
    void killedHeldSpectatorCannotEndDestinationByHookOrCompanionEvenAfterRestart() throws Exception {
        AtomicLong clock = new AtomicLong();
        ServerPlayer arrival = livingPlayer();
        MinecraftServer server = server(arrival);
        ProxyMessenger messenger = messenger(clock);
        assignment("HOLD", null);
        var countdown = countdown(server, messenger, clock, 0);
        countdown.respawnOnJoin(arrival);
        assertEquals(GameType.SPECTATOR, arrival.gameMode());
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            when(arrival.getHealth()).thenReturn(0f);
            messenger.sendPlayerDied(arrival);
            assertThrows(IllegalStateException.class, () -> messenger.preparePlayerDeath(arrival.getUUID()));
            assertFalse(messenger.hasPendingDeath());
            assertFalse(Files.exists(directory.resolve("outbox.json")));

            ServerPlayer replacement = livingPlayer();
            when(server.getPlayerList().getPlayers()).thenReturn(List.of(replacement));
            countdown.afterRespawn(replacement);
            assertEquals(GameType.SPECTATOR, replacement.gameMode());
            assignment("ACTIVE", null);
            clock.set(1_000);
            countdown.tick(server);
            assertEquals(GameType.SURVIVAL, replacement.gameMode());
            clock.set(12_000);
            messenger.checkPendingAcks(server);
            ProxyMessenger restarted = messenger(clock);
            var recovered = countdown(server, restarted, clock, 0);
            recovered.respawnOnJoin(replacement);
            restarted.checkPendingAcks(server);
            assertFalse(restarted.hasPendingDeath());
            assertEquals(GameType.SURVIVAL, replacement.gameMode());
            assertFalse(com.google.gson.JsonParser.parseString(Files.readString(directory.resolve("world-generation.json")))
                .getAsJsonObject().get("ended").getAsBoolean());
            networking.verifyNoInteractions();
        }
    }

    @Test
    void admittedDeathSurvivesMissingAssignmentBeforeNextPoll() throws Exception {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = livingPlayer();
        MinecraftServer server = server(player);
        ProxyMessenger messenger = messenger(clock);
        assignment("ACTIVE", null);
        var countdown = countdown(server, messenger, clock, 0);
        countdown.respawnOnJoin(player);
        Files.delete(directory.resolve("modifier.json"));
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger.sendPlayerDied(player);
            assertTrue(messenger.hasPendingDeath());
            assertEquals(player.getUUID(), messenger.preparePlayerDeath(player.getUUID()).playerUuid());
            assignment("ACTIVE", null);
            clock.set(1_000);
            countdown.tick(server);
            assertEquals(GameType.SPECTATOR, player.gameMode());
            assertTrue(messenger(clock).hasPendingDeath());
        }
    }

    @Test
    void unacknowledgedDeathIsRetriedInsteadOfDiscarded() {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = player(UUID.randomUUID());
        MinecraftServer server = server(player);
        ProxyMessenger messenger = messenger(clock);
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger.sendPlayerDied(player);
            clock.set(10_001);
            messenger.checkPendingAcks(server);
            clock.set(20_002);
            messenger.checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), any(LinkedHardcorePayload.class)), times(3));
            var frame = org.mockito.ArgumentCaptor.forClass(LinkedHardcorePayload.class);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), frame.capture()), times(3));
            for (LinkedHardcorePayload payload : frame.getAllValues()) {
                assertArrayEquals(Protocol.encodePlayerDied(player.getUUID(), "world-a"), payload.data());
            }
        }
    }

    @Test
    void onlyMatchingWorldAckStopsRetries() {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = player(UUID.randomUUID());
        MinecraftServer server = server(player);
        ProxyMessenger messenger = messenger(clock);
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger.sendPlayerDied(player);
            messenger.handleInbound(server, ack(player.getUUID(), "old-world"));
            messenger.handleInbound(server, ack(UUID.randomUUID(), "world-a"));
            messenger.handleInbound(server, ByteBuffer.allocate(17).put(Protocol.OP_ACK)
                .putLong(player.getUUID().getMostSignificantBits()).putLong(player.getUUID().getLeastSignificantBits()).array());
            clock.set(10_001);
            messenger.checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), any(LinkedHardcorePayload.class)), times(2));
            messenger.handleInbound(server, ack(player.getUUID(), "world-a"));
            clock.set(20_002);
            messenger.checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), any(LinkedHardcorePayload.class)), times(2));
        }
    }

    @Test
    void retryUsesReplacementPlayerAndRetainsEventsWithoutACarrier() {
        AtomicLong clock = new AtomicLong();
        UUID uuid = UUID.randomUUID();
        ServerPlayer deceased = player(uuid);
        ServerPlayer respawned = player(uuid);
        ServerPlayer survivor = player(UUID.randomUUID());
        MinecraftServer server = server(respawned);
        ProxyMessenger messenger = messenger(clock);
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger.sendPlayerDied(deceased);
            clock.set(1);
            messenger.checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(respawned), any(LinkedHardcorePayload.class)));
            when(server.getPlayerList().getPlayers()).thenReturn(List.of());
            clock.set(2);
            messenger.checkPendingAcks(server);
            when(server.getPlayerList().getPlayers()).thenReturn(List.of(survivor));
            clock.set(3);
            messenger.checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(deceased), any(LinkedHardcorePayload.class)));
            networking.verify(() -> ServerPlayNetworking.send(eq(survivor), any(LinkedHardcorePayload.class)));
        }
    }

    @Test
    void closedCarrierCannotAbortDeathOrReadyRetries() throws Exception {
        AtomicLong clock = new AtomicLong();
        ServerPlayer first = livingPlayer();
        ServerPlayer second = livingPlayer();
        MinecraftServer server = server(first);
        ProxyMessenger messenger = messenger(clock);
        assignment("ACTIVE", null);
        var countdown = countdown(server, messenger, clock, 0);
        UUID token = UUID.randomUUID();
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            networking.when(() -> ServerPlayNetworking.send(eq(first), any(LinkedHardcorePayload.class)))
                .thenThrow(new IllegalStateException("closed carrier"));
            messenger.sendPlayerDied(first);
            assertTrue(messenger.hasPendingDeath());
            assignment("ENDED", token);
            messenger.handleInbound(server, encodePrepareTransfer(token));
            countdown.tick(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(first), any(LinkedHardcorePayload.class)), times(2));
            when(server.getPlayerList().getPlayers()).thenReturn(List.of(second));
            messenger.checkPendingAcks(server);
            clock.set(1_000);
            countdown.tick(server);
            var sent = ArgumentCaptor.forClass(LinkedHardcorePayload.class);
            networking.verify(() -> ServerPlayNetworking.send(eq(second), sent.capture()), times(2));
            assertArrayEquals(Protocol.encodePlayerDied(first.getUUID(), "world-a"), sent.getAllValues().getFirst().data());
            assertArrayEquals(Protocol.encodeTransferReady(token), sent.getValue().data());
        }
    }

    @Test
    void retryWaitsForTheConfiguredTimeout() {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = player(UUID.randomUUID());
        MinecraftServer server = server(player);
        ProxyMessenger messenger = messenger(clock);
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger.sendPlayerDied(player);
            clock.set(5_000);
            messenger.checkPendingAcks(server);
            clock.set(10_001);
            messenger.checkPendingAcks(server);
            clock.set(10_002);
            messenger.checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), any(LinkedHardcorePayload.class)), times(2));
        }
    }

    @Test
    void preparedDeathSurvivesCrashBeforeFirstSendAndWaitsForReconnect() {
        AtomicLong clock = new AtomicLong();
        UUID deceased = UUID.randomUUID();
        ProxyMessenger original = messenger(clock);
        MinecraftServer server = server();
        ServerPlayer carrier = player(UUID.randomUUID());
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            original.preparePlayerDeath(deceased); // No send has occurred at this crash point.
            ProxyMessenger restarted = messenger(clock);
            restarted.checkPendingAcks(server);
            networking.verifyNoInteractions();
            when(server.getPlayerList().getPlayers()).thenReturn(List.of(carrier));
            restarted.checkPendingAcks(server); // Reconnect need not wait for a new death callback.
            networking.verify(() -> ServerPlayNetworking.send(eq(carrier), argThat((LinkedHardcorePayload payload) ->
                java.util.Arrays.equals(Protocol.encodePlayerDied(deceased, "world-a"), payload.data()))));
        }
    }

    @Test
    void ordinaryDeathAndMatchingAckRemainDurableAcrossRestarts() {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = player(UUID.randomUUID());
        MinecraftServer server = server(player);
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            messenger(clock).sendPlayerDied(player);
            ProxyMessenger restarted = messenger(clock);
            restarted.handleInbound(server, ack(player.getUUID(), "wrong-world"));
            restarted.handleInbound(server, ack(UUID.randomUUID(), "world-a"));
            restarted.handleInbound(server, dev.linkedhardcore.velocity.net.Protocol.encodeAck(player.getUUID()));
            restarted = messenger(clock); // A mismatched ACK must not alter disk either.
            restarted.checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), any(LinkedHardcorePayload.class)), times(2));
            restarted.handleInbound(server, ack(player.getUUID(), "world-a"));
            clock.set(99_999);
            messenger(clock).checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), any(LinkedHardcorePayload.class)), times(2));
        }
    }

    @Test
    void retiredGenerationIsQuarantinedAndCannotClearANewerDeath() {
        AtomicLong clock = new AtomicLong();
        ServerPlayer player = player(UUID.randomUUID());
        MinecraftServer server = server(player);
        messenger(clock).preparePlayerDeath(player.getUUID());
        ProxyMessenger nextWorld = new ProxyMessenger(new ModConfig("a", 10, 5), () -> "world-b",
            clock::get, directory.resolve("outbox.json"));
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            nextWorld.checkPendingAcks(server);
            nextWorld.handleInbound(server, ack(player.getUUID(), "world-a"));
            networking.verifyNoInteractions();
            nextWorld.sendPlayerDied(player);
            nextWorld.handleInbound(server, ack(player.getUUID(), "world-a"));
            clock.set(10_001);
            nextWorld.checkPendingAcks(server);
            networking.verify(() -> ServerPlayNetworking.send(eq(player), argThat((LinkedHardcorePayload payload) ->
                java.util.Arrays.equals(Protocol.encodePlayerDied(player.getUUID(), "world-b"), payload.data()))), times(2));
            assertEquals(2, new DeathOutbox(directory.resolve("outbox.json"), "a").pending().size());
        }
    }

    @Test
    void failedPrepareDoesNotPermitFirstSend() throws Exception {
        ProxyMessenger sender = messenger(new AtomicLong());
        java.nio.file.Files.createDirectory(directory.resolve("outbox.json"));
        java.nio.file.Files.writeString(directory.resolve("outbox.json/blocker"), "fixture");
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            assertThrows(IllegalStateException.class, () -> sender.sendPlayerDied(player(UUID.randomUUID())));
            networking.verifyNoInteractions();
        }
    }

    private TransferCountdown countdown(MinecraftServer server, ProxyMessenger messenger, AtomicLong clock, int seconds)
        throws Exception {
        Path identity = directory.resolve("world-generation.json");
        if (Files.notExists(identity)) Files.writeString(identity, """
            {"schemaVersion":2,"serverId":"a","generationId":"world-a","used":false}
            """);
        var countdown = new TransferCountdown(new ModConfig("a", 10, seconds), messenger,
            new StatusFileWriter("a", directory), clock::get);
        messenger.setTransferCountdown(countdown);
        countdown.serverStarted(server);
        return countdown;
    }

    private void assignment(String state, UUID token) throws Exception {
        String tokenField = token == null ? "" : ",\"transferToken\":\"" + token + "\"";
        Files.writeString(directory.resolve("modifier.json"), """
            {"protocolVersion":5,"generationId":"world-a","runId":"run-a","modifier":"none","state":"%s"%s}
            """.formatted(state, tokenField));
    }

    private static ServerPlayer livingPlayer() {
        ServerPlayer player = player(UUID.randomUUID());
        player.connection = mock(ServerGamePacketListenerImpl.class);
        player.connection.player = player;
        when(player.getHealth()).thenReturn(20f);
        AtomicReference<GameType> mode = new AtomicReference<>(GameType.SURVIVAL);
        when(player.gameMode()).thenAnswer(ignored -> mode.get());
        doAnswer(invocation -> {
            mode.set(invocation.getArgument(0));
            return true;
        }).when(player).setGameMode(any());
        return player;
    }

    private ProxyMessenger messenger(AtomicLong clock) {
        return new ProxyMessenger(new ModConfig("a", 10, 5), () -> "world-a", clock::get, directory.resolve("outbox.json"));
    }

    private static ServerPlayer player(UUID uuid) {
        ServerPlayer player = mock(ServerPlayer.class);
        when(player.getUUID()).thenReturn(uuid);
        when(player.getName()).thenReturn(Component.literal("player"));
        return player;
    }

    private static MinecraftServer server(ServerPlayer... players) {
        MinecraftServer server = mock(MinecraftServer.class);
        PlayerList playerList = mock(PlayerList.class);
        when(server.getPlayerList()).thenReturn(playerList);
        when(playerList.getPlayers()).thenReturn(List.of(players));
        return server;
    }

    private static byte[] ack(UUID player, String generation) {
        byte[] bytes = generation.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(18 + bytes.length).put(Protocol.OP_WORLD_ACK)
            .putLong(player.getMostSignificantBits()).putLong(player.getLeastSignificantBits())
            .put((byte) bytes.length).put(bytes).array();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void firstTerminalEventSurvivesLostSendRestartAndAckWithoutPreparation(boolean victory) throws Exception {
        var clock = new AtomicLong();
        var first = player(UUID.randomUUID());
        var other = livingPlayer();
        when(other.getHealth()).thenReturn(20f);
        var server = server(other);
        var sender = messenger(clock);
        assignment("ACTIVE", null);
        var modes = countdown(server, sender, clock, 5);
        if (victory) sender.prepareRunCompletion(first.getUUID(), "dragon_victory");
        else sender.preparePlayerDeath(first.getUUID());
        modes.tick(server);
        verify(other).setGameMode(net.minecraft.world.level.GameType.SPECTATOR);
        try (var networking = mockStatic(ServerPlayNetworking.class)) {
            var restarted = messenger(clock);
            if (victory) restarted.sendPlayerDied(other);
            else assertThrows(IllegalStateException.class,
                () -> restarted.prepareRunCompletion(other.getUUID(), "dragon_victory"));
            restarted.checkPendingAcks(server);
            byte[] expected = Protocol.encodeWorldEvent(victory ? Protocol.OP_DRAGON_VICTORY : Protocol.OP_WORLD_PLAYER_DIED,
                first.getUUID(), "world-a");
            networking.verify(() -> ServerPlayNetworking.send(eq(other), argThat((LinkedHardcorePayload p) ->
                java.util.Arrays.equals(expected, p.data()))));
            networking.verifyNoMoreInteractions();
            restarted.handleInbound(server, dev.linkedhardcore.velocity.net.Protocol.encodeEventAck(first.getUUID(), "world-a", victory));
            assertTrue(restarted.hasPendingDeath(), "Wrong event type must not clear the journal");
            restarted.handleInbound(server, dev.linkedhardcore.velocity.net.Protocol.encodeEventAck(first.getUUID(), "world-a", !victory));
            var afterAck = messenger(clock);
            var latePlayer = livingPlayer();
            var late = countdown(server(latePlayer), afterAck, clock, 5);
            late.respawnOnJoin(latePlayer);
            verify(latePlayer).setGameMode(GameType.SPECTATOR);
            clock.set(99_999);
            afterAck.checkPendingAcks(server);
            networking.verifyNoMoreInteractions();
        }
    }

    @Test void idleTicksUseValidatedMemoryUntilExplicitRestart() throws Exception {
        var clock = new AtomicLong();
        var sender = messenger(clock);
        java.nio.file.Files.writeString(directory.resolve("outbox.json"), "broken");
        MinecraftServer server = server();
        for (int i = 0; i < 1000; i++) sender.checkPendingAcks(server);
        verifyNoInteractions(server);
        assertThrows(IllegalStateException.class, () -> messenger(clock));
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void failedCompanionProposalDoesNotSpectateOrRetryUntilCallerCommits(boolean victory) throws Exception {
        var clock = new AtomicLong();
        var sender = messenger(clock);
        var survivor = livingPlayer();
        when(survivor.getHealth()).thenReturn(20f);
        var server = server(survivor);
        assignment("ACTIVE", null);
        var countdown = countdown(server, sender, clock, 5);
        UUID owner = UUID.randomUUID();
        Runnable propose = () -> {
            if (victory) sender.prepareRunCompletion(owner, "dragon_victory");
            else sender.preparePlayerDeath(owner);
        };
        Path obstruction = Files.createDirectory(directory.resolve("outbox.json"));
        try (var network = mockStatic(ServerPlayNetworking.class)) {
            assertThrows(IllegalStateException.class, propose::run);
            Files.delete(obstruction);
            clock.set(20_000);
            sender.checkPendingAcks(server);
            countdown.tick(server);
            countdown.respawnOnJoin(survivor);
            verify(survivor, never()).setGameMode(any());
            clock.set(40_000);
            sender.checkPendingAcks(server);
            countdown.tick(server);
            verify(survivor, never()).setGameMode(any());
            assertFalse(Files.exists(obstruction));
            network.verifyNoInteractions();

            propose.run();
            countdown.tick(server);
            verify(survivor).setGameMode(GameType.SPECTATOR);
            sender.checkPendingAcks(server);
            sender.checkPendingAcks(server);
            byte[] frame = Protocol.encodeWorldEvent(victory ? Protocol.OP_DRAGON_VICTORY : Protocol.OP_WORLD_PLAYER_DIED,
                owner, "world-a");
            network.verify(() -> ServerPlayNetworking.send(eq(survivor), argThat((LinkedHardcorePayload payload) ->
                java.util.Arrays.equals(frame, payload.data()))));
            network.verifyNoMoreInteractions();
        }
    }

    @Test void observedDeathStaysClosedAndRetriesOriginalVictimAfterWriteFailure() throws Exception {
        var clock = new AtomicLong();
        var sender = messenger(clock);
        var victim = player(UUID.randomUUID());
        var survivor = livingPlayer();
        when(survivor.getHealth()).thenReturn(20f);
        var server = server(survivor);
        assignment("ACTIVE", null);
        var countdown = countdown(server, sender, clock, 5);
        Path obstruction = Files.createDirectory(directory.resolve("outbox.json"));
        try (var network = mockStatic(ServerPlayNetworking.class)) {
            assertThrows(IllegalStateException.class, () -> sender.sendPlayerDied(victim));
            clock.set(1000);
            sender.checkPendingAcks(server);
            countdown.tick(server);
            verify(survivor).setGameMode(GameType.SPECTATOR);
            sender.sendPlayerDied(survivor);
            network.verifyNoInteractions();
            Files.delete(obstruction);
            clock.set(2000);
            sender.checkPendingAcks(server);
            sender.checkPendingAcks(server);
            assertEquals(List.of(new DeathOutbox.Death(victim.getUUID(), "world-a")),
                new DeathOutbox(obstruction, "a").pending());
            byte[] frame = Protocol.encodePlayerDied(victim.getUUID(), "world-a");
            network.verify(() -> ServerPlayNetworking.send(eq(survivor), argThat((LinkedHardcorePayload payload) ->
                java.util.Arrays.equals(frame, payload.data()))));
            network.verifyNoMoreInteractions();
        }
    }

    @Test void lateJoinAfterCountdownCannotReopenAnEndedRun() throws Exception {
        AtomicLong clock = new AtomicLong();
        var sender = messenger(clock);
        var server = server();
        UUID token = UUID.randomUUID();
        assignment("ENDED", token);
        var countdown = countdown(server, sender, clock, 0);
        sender.handleInbound(server, encodePrepareTransfer(token));
        countdown.tick(server);
        var late = livingPlayer();
        countdown.respawnOnJoin(late);
        assertEquals(GameType.SPECTATOR, late.gameMode());
    }
}
