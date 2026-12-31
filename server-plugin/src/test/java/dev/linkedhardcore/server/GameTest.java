package dev.linkedhardcore.server;

import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GameTest {
    @TempDir Path dir;
    private final Plugin plugin = mock(Plugin.class);

    private static class User {
        final Player player = mock(Player.class);
        final UUID id = UUID.randomUUID();
        GameMode mode;
        boolean cancelled;

        User(GameMode initial) {
            mode = initial;
            when(player.isOnline()).thenReturn(true);
            when(player.isValid()).thenReturn(true);
            when(player.getGameMode()).thenAnswer(call -> mode);
            doAnswer(call -> {
                if (!cancelled) mode = call.getArgument(0);
                return null;
            }).when(player).setGameMode(any());
        }

        void join(Game game) { game.join(id, player); }
    }

    private Game open(String backend) throws IOException {
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        return new Game(new Platform(plugin), new Journal(dir, backend), 5);
    }

    @Test void deathRespawnRestartAndOfflineRestoration() throws IOException {
        var a = new User(GameMode.SURVIVAL);
        var b = new User(GameMode.ADVENTURE);
        var observer = new User(GameMode.SPECTATOR);
        Game game = open("");
        a.join(game);
        b.join(game);
        observer.join(game);
        game.death(a.id, a.player);
        assertFalse(game.ended());
        game.command("start", null);
        game = open("");
        a.join(game);
        b.join(game);
        observer.join(game);
        var spigot = mock(Player.Spigot.class);
        when(a.player.spigot()).thenReturn(spigot);
        when(a.player.isDead()).thenReturn(true);
        game.death(a.id, a.player);
        game.death(b.id, b.player);
        assertTrue(game.command("status", null).contains(a.id.toString()));
        game.tick();
        verify(spigot).respawn();
        assertEquals(GameMode.SPECTATOR, b.mode);
        when(a.player.isDead()).thenReturn(false);
        game.respawn(a.id, a.player);
        game.tick();
        assertEquals(GameMode.SPECTATOR, a.mode);
        game.close();

        game = open("");
        assertTrue(game.ended());
        var late = new User(GameMode.CREATIVE);
        late.join(game);
        assertEquals(GameMode.SPECTATOR, late.mode);
        a.join(game);
        observer.join(game);
        game.tick();
        assertEquals(GameMode.SPECTATOR, late.mode);
        game.command("stop", null);
        a.cancelled = true;
        game.tick();
        assertEquals(GameMode.CREATIVE, late.mode);
        assertEquals(GameMode.SPECTATOR, observer.mode);
        verify(observer.player, never()).setGameMode(any());
        assertEquals(GameMode.SPECTATOR, a.mode);
        game.close();

        game = open("");
        a.cancelled = false;
        a.join(game);
        b.join(game);
        game.tick();
        assertEquals(GameMode.SURVIVAL, a.mode);
        assertEquals(GameMode.ADVENTURE, b.mode);
        verify(b.player).saveData();
        var restored = new Journal(dir, "");
        assertTrue(restored.run().restore().isEmpty());
        assertEquals(0, restored.restorationCount());
    }

    @Test void stopDuringModeMutationImmediatelyReconcilesOnOwner() throws Exception {
        Game game = open("");
        var user = new User(GameMode.CREATIVE);
        user.join(game);
        game.command("start", null);
        game.death(user.id, user.player);
        doAnswer(call -> {
            GameMode requested = call.getArgument(0);
            if (requested == GameMode.SPECTATOR) {
                java.util.concurrent.CompletableFuture.runAsync(() -> game.command("stop", null))
                    .get(3, java.util.concurrent.TimeUnit.SECONDS);
            }
            user.mode = requested;
            return null;
        }).when(user.player).setGameMode(any());
        game.tick();
        assertEquals(GameMode.CREATIVE, user.mode);
        verify(user.player).saveData();
        assertEquals(0, new Journal(dir, "").restorationCount());
    }

    @Test void manyOfflineRestoresDoNotRewriteRunOrLosePriorModes() throws Exception {
        Journal journal = new Journal(dir, "");
        journal.save(journal.run().change(Journal.Phase.ENDED, UUID.randomUUID()));
        String run = Files.readString(dir.resolve("life.json"));
        for (int i = 0; i < 512; i++) journal.remember(new UUID(1, i), GameMode.ADVENTURE);
        assertEquals(run, Files.readString(dir.resolve("life.json")));
        journal = new Journal(dir, "");
        assertEquals(512, journal.restorationCount());
        for (int i = 0; i < 512; i++) {
            assertEquals(GameMode.ADVENTURE, journal.restoration(new UUID(1, i)));
            journal.remember(new UUID(1, i), null);
        }
        assertEquals(0, new Journal(dir, "").restorationCount());
    }

    @Test void replacementSessionRejectsOldEventsAndStandaloneIgnoresMessages() throws IOException {
        Game game = open("");
        var old = new User(GameMode.SURVIVAL);
        var replacement = new User(GameMode.SURVIVAL);
        game.command("start", null);
        old.join(game);
        game.join(old.id, replacement.player);
        game.quit(old.id, old.player);
        game.death(old.id, old.player);
        game.receive(replacement.player, new byte[]{6});
        assertFalse(game.ended());
        game.death(old.id, replacement.player);
        game.tick();
        assertEquals(GameMode.SPECTATOR, replacement.mode);
        assertEquals(GameMode.SURVIVAL, old.mode);
        game.command("start", null);
        game.tick();
        assertEquals(GameMode.SURVIVAL, replacement.mode);
    }

    @Test void corruptOrUnwritableJournalCannotOpenPlay() throws IOException {
        Files.writeString(dir.resolve("life.json"), "{}");
        assertThrows(IOException.class, () -> open(""));
        Files.delete(dir.resolve("life.json"));
        Game game = open("");
        Files.createDirectory(dir.resolve("life.json"));
        game.command("start", null);
        assertTrue(game.locked());
        assertEquals(Game.LOCKED, game.command("stop", null));
    }

    @Test void malformedWorldUseCannotAdvertiseReadiness() throws IOException {
        for (String invalid : new String[]{"\"invalid\"", "\"false\"", "null", "0"}) {
            Files.writeString(dir.resolve("world-generation.json"), """
                {"schemaVersion":2,"serverId":"a","generationId":"test","used":%s}
                """.formatted(invalid));
            assertThrows(IOException.class, () -> open("a"));
            assertFalse(Files.exists(dir.resolve("status.json")));
        }
    }

    @Test void unsupportedAssignmentOrResetLocksBackend() throws IOException {
        assertThrows(IOException.class, () -> open("a"));
        var world = dir.resolve("world-generation.json");
        Files.writeString(world, """
            {"schemaVersion":2,"serverId":"a","generationId":"test","used":false}
            """);
        var game = open("a");
        var user = new User(GameMode.SURVIVAL);
        Files.writeString(dir.resolve("modifier.json"), """
            {"generationId":"test","runId":"a","modifier":"manhunt"}
            """);
        user.join(game);
        assertTrue(game.locked());
        game.tick();
        verify(user.player).kickPlayer(Game.LOCKED);
        assertTrue(Files.readString(world).contains("\"used\":true"));
        assertThrows(IOException.class, () -> open(""));
        Files.writeString(dir.resolve("reset.pending.json"), "{}");
        assertThrows(IOException.class, () -> open("a"));
        assertFalse(Files.exists(dir.resolve("status.json")));
    }

    @Test void rejectLegacyTruncationTrailingInvalidUtfAndOverflow() {
        byte[] ack = Wire.death(UUID.randomUUID(), "g");
        ack[0] = 10;
        assertInstanceOf(Wire.Ack.class, Wire.decode(ack));
        for (int i = 0; i < ack.length; i++) assertNull(Wire.decode(Arrays.copyOf(ack, i)));
        assertNull(Wire.decode(Arrays.copyOf(ack, ack.length + 1)));
        ack[18] = (byte) 0xff;
        assertNull(Wire.decode(ack));
        assertNull(Wire.decode(new byte[]{2}));
        assertNull(Wire.decode(new byte[]{4}));
        assertNull(Wire.decode(new byte[]{6, 0}));
        assertNull(Wire.decode(new byte[]{7, -1, -1, -1, -1, 15}));
        assertNull(Wire.decode(new byte[]{8, 0, 0, 0, 0, 0, 0, 0, 1, 2}));
    }

    @Test void pendingDeathCannotLeaveWithoutCarrierOrAfterGenerationChange() throws IOException {
        Path world = dir.resolve("world-generation.json");
        Files.writeString(world, """
            {"schemaVersion":2,"serverId":"a","generationId":"test","used":false}
            """);
        Files.writeString(dir.resolve("modifier.json"), """
            {"generationId":"test","runId":"1","modifier":"none"}
            """);
        var game = open("a");
        var user = new User(GameMode.SURVIVAL);
        user.join(game);
        game.death(user.id, user.player);
        game.tick();
        verify(user.player, never()).sendPluginMessage(any(), anyString(), any());
        var ack = Wire.death(user.id, "test");
        ack[0] = 10;
        Files.writeString(world, Files.readString(world).replace("test", "other"));
        when(user.player.getListeningPluginChannels()).thenReturn(Set.of(Wire.CHANNEL));
        game.receive(user.player, ack);
        assertTrue(game.locked());
        assertTrue(Files.readString(dir.resolve("life.json")).contains("PENDING"));
        assertThrows(IOException.class, () -> open("a"));
    }

    @Test void existingStandaloneRestoreMapMigratesAndReplaysAfterInterruption() throws Exception {
        UUID id = UUID.randomUUID();
        var journal = new Journal(dir, "");
        journal.save(new Journal.Run(1, "", "", Journal.Phase.IDLE, null, java.util.Map.of(id, GameMode.CREATIVE)));
        journal.remember(id, GameMode.CREATIVE);
        var migrated = new Journal(dir, "");
        assertEquals(GameMode.CREATIVE, migrated.restoration(id));
        assertTrue(migrated.run().restore().isEmpty());
        migrated.remember(id, null);
        assertEquals(0, new Journal(dir, "").restorationCount());
    }

}
