package dev.linkedhardcore.server;

import dev.linkedhardcore.velocity.config.PluginConfig;
import dev.linkedhardcore.velocity.net.Protocol;
import dev.linkedhardcore.velocity.status.BackendSnapshot;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Use the actual checkout's Velocity codec and status validator against the packaged backend. */
class CompanionTest {
    @TempDir Path dir;
    private static final String GENERATION = "a".repeat(150);
    private final Plugin plugin = mock(Plugin.class);
    private final UUID victim = UUID.randomUUID();
    private final List<byte[]> frames = new ArrayList<>();
    private Game game;
    private Journal journal;
    private PluginConfig.BackendServer backend;

    @BeforeEach void setup() throws IOException {
        assertEquals(Wire.VERSION, Protocol.PROTOCOL_VERSION);
        assertEquals(Protocol.CHANNEL_NAME, Wire.CHANNEL);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        Files.writeString(dir.resolve("world-generation.json"), """
            {"schemaVersion":2,"serverId":"a","generationId":"%s","used":false}
            """.formatted(GENERATION));
        assign("ACTIVE", null);
        backend = new PluginConfig.BackendServer("source", "a", dir.resolve("status.json").toString());
        restart();
    }

    private void assign(String state, UUID token) throws IOException {
        Files.writeString(dir.resolve("modifier.json"), """
            {"protocolVersion":5,"generationId":"%s","runId":"one","modifier":"none","state":"%s"%s}
            """.formatted(GENERATION, state, token == null ? "" : ",\"transferToken\":\"" + token + "\""));
    }

    private void restart() throws IOException {
        if (game != null) game.close();
        journal = new Journal(dir, "a");
        game = new Game(new Platform(plugin), journal, 2);
        game.tick();
    }

    private Player arrive(UUID id) {
        Player p = mock(Player.class);
        when(p.isOnline()).thenReturn(true);
        when(p.isValid()).thenReturn(true);
        when(p.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(p.getListeningPluginChannels()).thenReturn(Set.of(Protocol.CHANNEL_NAME));
        doAnswer(call -> {
            GameMode mode = call.getArgument(0);
            when(p.getGameMode()).thenReturn(mode);
            return null;
        }).when(p).setGameMode(any());
        doAnswer(call -> frames.add(call.getArgument(2))).when(p)
                .sendPluginMessage(eq(plugin), eq(Protocol.CHANNEL_NAME), any());
        game.join(id, p);
        return p;
    }

    private void ticks(int n) { for (int i = 0; i < n; i++) game.tick(); }

    @Test void firstUseHeartbeatAndNoResetAuthority() throws IOException {
        var first = BackendSnapshot.read(backend, 5);
        assertTrue(first.prepared());
        assertEquals(Boolean.FALSE, first.resetSupported());
        var statusJson = com.google.gson.JsonParser.parseString(Files.readString(dir.resolve("status.json")));
        assertTrue(statusJson.getAsJsonObject().getAsJsonArray("installedModifiers").isEmpty());
        var p = arrive(victim);
        assertNotNull(BackendSnapshot.readContinuation(backend, 5));
        ticks(20);
        var live = BackendSnapshot.read(backend, 5);
        assertEquals(1, live.playerCount());
        assertTrue(live.worldUsed());
        assertEquals(Boolean.FALSE, live.resetSupported());
        assertFalse(live.confirmsRetirement(GENERATION, "one"));
        game.quit(victim, p);
        restart();
        var resumed = BackendSnapshot.read(backend, 5);
        assertNotEquals(first.bootId(), resumed.bootId());
        assertFalse(resumed.prepared());
        assertEquals(0, resumed.playerCount());
        String status = Files.readString(dir.resolve("status.json"));
        Files.writeString(dir.resolve("reset.request.json"), "{}");
        ticks(40);
        assertTrue(game.locked());
        assertEquals(status, Files.readString(dir.resolve("status.json")));
        assertFalse(status.contains("acknowledged"));
        assertEquals("{}", Files.readString(dir.resolve("reset.request.json")));
    }

    @Test void retryAfterRestartWithNewCarrierAndExactAck() throws IOException {
        var original = arrive(victim);
        game.death(victim, original);
        assertEquals(Journal.Phase.PENDING, new Journal(dir, "a").run().phase());
        game.tick();
        assertEquals(1, frames.size());
        var death = Protocol.decodeInbound(frames.getFirst()).orElseThrow();
        assertEquals(Protocol.OP_WORLD_PLAYER_DIED, death.opcode());
        assertEquals(victim, death.playerUuid());
        assertEquals(GENERATION, death.generationId());
        restart();
        ticks(250);
        assertEquals(1, frames.size());
        var p = arrive(UUID.randomUUID());
        assertEquals(1, frames.size(), "Wait for an entity tick before using the new connection");
        game.tick();
        assertArrayEquals(frames.getFirst(), frames.get(1));
        assertEquals(GameMode.SPECTATOR, p.getGameMode());
        game.receive(original, Protocol.encodeAck(victim, GENERATION));
        game.receive(p, Protocol.encodeAck(victim));
        game.receive(p, Protocol.encodeAck(victim, "wrong"));
        game.receive(p, Protocol.encodeAck(UUID.randomUUID(), GENERATION));
        byte[] ack = Protocol.encodeAck(victim, GENERATION);
        game.receive(p, Arrays.copyOf(ack, ack.length + 1));
        ticks(199);
        assertEquals(2, frames.size());
        game.tick();
        assertArrayEquals(frames.getFirst(), frames.get(2));
        assign("ENDED", null);
        game.receive(p, ack);
        assertEquals(Journal.Phase.ENDED, journal.run().phase());
        restart();
        var late = arrive(UUID.randomUUID());
        ticks(220);
        assertEquals(3, frames.size());
        assertEquals(GameMode.SPECTATOR, late.getGameMode());
        assertEquals("Velocity controls this run.", game.command("start", null));
    }

    // Check the v4 byte layout independently of either codec.
    private static byte[] scopedFrame(int opcode, UUID token) {
        return ByteBuffer.allocate(17).put((byte) opcode).putLong(token.getMostSignificantBits())
                .putLong(token.getLeastSignificantBits()).array();
    }

    @Test void waitDuplicateRetargetReadyAndCounters() throws Exception {
        var p = arrive(victim);
        game.receive(p, new byte[]{2});
        game.receive(p, Protocol.encodePrepareTransfer(UUID.randomUUID()));
        game.receive(p, Protocol.encodeWaitForServer());
        game.receive(p, Protocol.encodeRunTimer(3_723_000, true));
        game.receive(p, Protocol.encodeDeathCounters(List.of(new Protocol.DeathCounter(victim, "P", 132))));
        assertTrue(game.command("status", victim).contains("Final 01:02:03 Deaths: 132"));
        assertFalse(game.ended());
        assign("ENDED", null);
        game.receive(p, Protocol.encodeWaitForServer());
        game.tick();
        assertEquals(GameMode.SPECTATOR, p.getGameMode());
        UUID old = UUID.randomUUID(), token = UUID.randomUUID();
        assign("ENDED", old);
        game.receive(p, Protocol.encodePrepareTransfer(old));
        ticks(20);
        assign("ENDED", null);
        game.receive(p, Protocol.encodeWaitForServer());
        game.receive(p, Protocol.encodePrepareTransfer(old));
        ticks(45);
        assertTrue(frames.isEmpty());
        assign("ENDED", old);
        game.receive(p, Protocol.encodePrepareTransfer(old));
        ticks(35);
        assign("ENDED", token);
        game.receive(p, Protocol.encodePrepareTransfer(token));
        ticks(30);
        game.receive(p, Protocol.encodePrepareTransfer(token));
        game.receive(p, Protocol.encodePrepareTransfer(old));
        game.receive(p, Protocol.encodeWaitForServer());
        ticks(9);
        assertTrue(frames.isEmpty());
        game.tick();
        assertArrayEquals(scopedFrame(0x0e, token), frames.getFirst());
        assertArrayEquals(scopedFrame(0x0d, token), Protocol.encodePrepareTransfer(token));
        var ready = Protocol.decodeInbound(frames.getFirst()).orElseThrow();
        assertEquals(0x0e, ready.opcode());
        assertEquals(token, ready.playerUuid());
        game.receive(p, Protocol.encodePrepareTransfer(token));
        game.tick();
        assertEquals(2, frames.size());
        restart();
        arrive(victim);
        ticks(200);
        assertEquals(2, frames.size());
        assertTrue(game.ended());
    }

    @Test void readinessRequiresSpectatorConfirmationAndDeathAck() throws IOException {
        var p = arrive(victim);
        var other = arrive(UUID.randomUUID());
        doNothing().when(other).setGameMode(any());
        game.death(victim, p);
        assign("ENDED", null);
        game.receive(p, Protocol.encodeWaitForServer());
        var token = UUID.randomUUID();
        assign("ENDED", token);
        game.receive(p, Protocol.encodePrepareTransfer(token));
        ticks(50);
        assertEquals(1, frames.size());
        assertEquals(Journal.Phase.PENDING, journal.run().phase());
        assertEquals(victim, journal.run().victim());
        game.receive(p, Protocol.encodeAck(victim, GENERATION));
        ticks(40);
        assertEquals(1, frames.size());
        when(other.getGameMode()).thenReturn(GameMode.SPECTATOR);
        ticks(20);
        assertEquals(2, frames.size());
        assertArrayEquals(scopedFrame(0x0e, token), frames.getLast());
    }

    @Test void supersededWithoutReplacementFrameCannotSendReady() throws IOException {
        var p = arrive(victim);
        ticks(5); // Offset the deadline from the next heartbeat.
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        assign("ENDED", first);
        game.receive(p, Protocol.encodePrepareTransfer(first));
        ticks(39);
        assign("ENDED", second);
        game.tick();
        assertTrue(frames.isEmpty());
        game.receive(p, Protocol.encodePrepareTransfer(second));
        ticks(39);
        assign("RETIRED", null);
        game.tick();
        game.receive(p, Protocol.encodePrepareTransfer(second));
        ticks(100);
        assertTrue(frames.isEmpty());
        assertEquals(Journal.Phase.RETIRED, journal.run().phase());
        assertEquals(GameMode.SPECTATOR, p.getGameMode());
        assign("ACTIVE", null);
        assertThrows(IOException.class, this::restart);
    }

    @Test void releasedHoldDoesNotConfirmSpectatorForNextTransfer() throws IOException {
        assign("HOLD", null);
        var carrier = arrive(victim);
        var other = arrive(UUID.randomUUID());
        assign("ACTIVE", null);
        ticks(20);
        assertEquals(GameMode.SURVIVAL, other.getGameMode());
        when(other.isValid()).thenReturn(false);
        UUID token = UUID.randomUUID();
        assign("ENDED", token);
        game.receive(carrier, Protocol.encodePrepareTransfer(token));
        ticks(50);
        assertTrue(frames.isEmpty());
        when(other.isValid()).thenReturn(true);
        ticks(20);
        assertArrayEquals(scopedFrame(0x0e, token), frames.getFirst());
    }

    @Test void heldDestinationProtectsJoinsThroughRestartAndReleasesOnCommit() throws IOException {
        assign("HOLD", null);
        var p = arrive(victim);
        assertEquals(GameMode.SPECTATOR, p.getGameMode());
        game.death(victim, p);
        game.receive(p, Protocol.encodePrepareTransfer(UUID.randomUUID()));
        game.receive(p, Protocol.encodeWaitForServer());
        ticks(50);
        assertTrue(frames.isEmpty());
        assertEquals(Journal.Phase.HOLD, journal.run().phase());
        restart();
        p = arrive(victim);
        var late = arrive(UUID.randomUUID());
        assertEquals(GameMode.SPECTATOR, p.getGameMode());
        assertEquals(GameMode.SPECTATOR, late.getGameMode());
        ticks(20);
        assertEquals(GameMode.SPECTATOR, p.getGameMode());
        assign("ACTIVE", null);
        ticks(20);
        assertEquals(Journal.Phase.PLAYING, journal.run().phase());
        assertEquals(GameMode.SURVIVAL, p.getGameMode());
        assertEquals(GameMode.SURVIVAL, late.getGameMode());
        game.death(victim, p);
        game.tick();
        assertEquals(Journal.Phase.PENDING, journal.run().phase());
        assertEquals(1, frames.size());
    }

    @Test void retirementCannotDiscardAnUnacknowledgedDeath() throws IOException {
        var p = arrive(victim);
        game.death(victim, p);
        assign("RETIRED", null);
        restart();
        p = arrive(victim);
        game.tick();
        assertEquals(Journal.Phase.PENDING, journal.run().phase());
        assertEquals(victim, Protocol.decodeInbound(frames.getFirst()).orElseThrow().playerUuid());
        game.receive(p, Protocol.encodeAck(victim, GENERATION));
        ticks(20);
        assertEquals(Journal.Phase.RETIRED, journal.run().phase());
    }

    @Test void sharedV4Corpus() throws Exception {
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of("../docs/v4-frames.txt"))) {
            String[] fields = line.split(" ");
            if (!fields[0].equals("backend")) continue;
            byte[] frame = java.util.HexFormat.of().parseHex(fields[2]);
            assertEquals(Boolean.parseBoolean(fields[1]), Wire.decode(frame) != null, line);
        }
    }
}
