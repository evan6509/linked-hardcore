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
        assertTrue(Protocol.PROTOCOL_VERSION == 3 || Protocol.PROTOCOL_VERSION == 4);
        assertEquals(Protocol.CHANNEL_NAME, Wire.CHANNEL);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        Files.writeString(dir.resolve("world-generation.json"), """
            {"schemaVersion":2,"serverId":"a","generationId":"%s","used":false}
            """.formatted(GENERATION));
        Files.writeString(dir.resolve("modifier.json"), """
            {"generationId":"%s","runId":"one","modifier":"none"}
            """.formatted(GENERATION));
        backend = new PluginConfig.BackendServer("source", "a", dir.resolve("status.json").toString());
        restart();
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
        var statusJson = com.google.gson.JsonParser.parseString(Files.readString(dir.resolve("status.json")));
        assertTrue(statusJson.getAsJsonObject().getAsJsonArray("installedModifiers").isEmpty());
        var p = arrive(victim);
        assertNotNull(BackendSnapshot.readContinuation(backend, 5));
        ticks(20);
        var live = BackendSnapshot.read(backend, 5);
        assertEquals(1, live.playerCount());
        assertTrue(live.worldUsed());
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
        game.receive(p, ack);
        assertEquals(Journal.Phase.ENDED, journal.run().phase());
        restart();
        var late = arrive(UUID.randomUUID());
        ticks(220);
        assertEquals(3, frames.size());
        assertEquals(GameMode.SPECTATOR, late.getGameMode());
        assertEquals("Velocity controls this run.", game.command("start", null));
    }

    // The v3 proxy lacks scoped transfers. Check v4 wire bytes in either checkout,
    // and cross-check the actual companion codec whenever v4 is present.
    private static byte[] scopedFrame(int opcode, UUID token) {
        return ByteBuffer.allocate(17).put((byte) opcode).putLong(token.getMostSignificantBits())
                .putLong(token.getLeastSignificantBits()).array();
    }

    @Test void waitDuplicateRetargetReadyAndCounters() throws Exception {
        var p = arrive(victim);
        game.receive(p, Protocol.encodePrepareTransfer());
        game.receive(p, Protocol.encodeRunTimer(3_723_000, true));
        game.receive(p, Protocol.encodeDeathCounters(List.of(new Protocol.DeathCounter(victim, "P", 132))));
        assertTrue(game.command("status", victim).contains("Final 01:02:03 Deaths: 132"));
        assertFalse(game.ended());
        game.receive(p, Protocol.encodeWaitForServer());
        game.tick();
        assertEquals(GameMode.SPECTATOR, p.getGameMode());
        UUID old = UUID.randomUUID(), token = UUID.randomUUID();
        game.receive(p, scopedFrame(0x0d, old));
        ticks(20);
        game.receive(p, Protocol.encodeWaitForServer());
        ticks(45);
        assertTrue(frames.isEmpty());
        game.receive(p, scopedFrame(0x0d, old));
        ticks(35);
        game.receive(p, scopedFrame(0x0d, token));
        ticks(30);
        game.receive(p, scopedFrame(0x0d, token));
        ticks(9);
        assertTrue(frames.isEmpty());
        game.tick();
        assertArrayEquals(scopedFrame(0x0e, token), frames.getFirst());
        if (Protocol.PROTOCOL_VERSION == 4) {
            var prepare = Protocol.class.getMethod("encodePrepareTransfer", UUID.class);
            assertArrayEquals(scopedFrame(0x0d, token), (byte[]) prepare.invoke(null, token));
            var ready = Protocol.decodeInbound(frames.getFirst()).orElseThrow();
            assertEquals(0x0e, ready.opcode());
            assertEquals(token, ready.playerUuid());
        } else {
            assertTrue(Protocol.decodeInbound(frames.getFirst()).isEmpty());
        }
        game.receive(p, scopedFrame(0x0d, token));
        game.tick();
        assertEquals(2, frames.size());
        restart();
        arrive(victim);
        ticks(200);
        assertEquals(2, frames.size());
        assertTrue(game.ended());
    }

    @Test void readinessRequiresSpectatorConfirmationAndDeathAck() {
        var p = arrive(victim);
        var other = arrive(UUID.randomUUID());
        doNothing().when(other).setGameMode(any());
        game.death(victim, p);
        game.receive(p, scopedFrame(0x0d, UUID.randomUUID()));
        ticks(50);
        assertEquals(1, frames.size());
        game.receive(p, Protocol.encodeAck(victim, GENERATION));
        ticks(40);
        assertEquals(1, frames.size());
        when(other.getGameMode()).thenReturn(GameMode.SPECTATOR);
        ticks(20);
        assertEquals(2, frames.size());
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
