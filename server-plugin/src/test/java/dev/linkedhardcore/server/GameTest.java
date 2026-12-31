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

    private void assignment(String run) throws IOException {
        Files.writeString(dir.resolve("modifier.json"), """
            {"protocolVersion":5,"generationId":"test","runId":"%s","modifier":"none","state":"ACTIVE"}
            """.formatted(run));
    }

    private Game standby() throws IOException {
        Files.writeString(dir.resolve("world-generation.json"), """
            {"schemaVersion":2,"serverId":"a","generationId":"test","used":false}
            """);
        assignment("one");
        return open("a");
    }

    @Test void redirectedRestorationSurvivesUntilExactModeIsSaved() throws IOException {
        var user = new User(GameMode.ADVENTURE);
        Game game = open("");
        user.join(game);
        game.command("start", null);
        game.death(user.id, user.player);
        game.tick();
        assertEquals(GameMode.SPECTATOR, user.mode);
        doAnswer(call -> {
            user.mode = GameMode.CREATIVE;
            return null;
        }).when(user.player).setGameMode(GameMode.ADVENTURE);
        game.command("stop", null);
        game.tick();
        assertEquals(GameMode.CREATIVE, user.mode);
        verify(user.player, never()).saveData();
        game.close();
        assertEquals(GameMode.ADVENTURE, new Journal(dir, "").restoration(user.id));
        game = open("");
        user.join(game);
        doAnswer(call -> {
            user.mode = call.getArgument(0);
            return null;
        }).when(user.player).setGameMode(GameMode.ADVENTURE);
        game.tick();
        assertEquals(GameMode.ADVENTURE, user.mode);
        verify(user.player).saveData();
        assertTrue(new Journal(dir, "").restorationCount() == 0);
    }

    @Test void sharedThreadCapturesAndClearsRestorationsAsOneGroup() throws IOException {
        Game game = open("");
        var players = new User[]{new User(GameMode.SURVIVAL), new User(GameMode.ADVENTURE),
                new User(GameMode.CREATIVE)};
        for (var user : players) {
            user.join(game);
            doAnswer(call -> {
                assertEquals(players.length, new Journal(dir, "").restorationCount(),
                        "Capture the entire group before changing anyone");
                user.mode = GameMode.SPECTATOR;
                return null;
            }).when(user.player).setGameMode(GameMode.SPECTATOR);
            doAnswer(call -> {
                assertEquals(players.length, new Journal(dir, "").restorationCount(),
                        "Keep the batch until player data is saved");
                return null;
            }).when(user.player).saveData();
        }
        game.command("start", null);
        game.death(players[0].id, players[0].player);
        game.tick();
        game.command("stop", null);
        game.tick();
        for (var user : players) verify(user.player).saveData();
        assertTrue(new Journal(dir, "").restorationCount() == 0);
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
        assertTrue(new Journal(dir, "").restorationCount() == 0);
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
            {"protocolVersion":5,"generationId":"test","runId":"a","modifier":"manhunt","state":"ACTIVE"}
            """);
        user.join(game);
        assertTrue(game.locked());
        game.tick();
        verify(user.player).kickPlayer(Game.LOCKED);
        assertTrue(Files.readString(world).contains("\"used\":true"));
        assertThrows(IOException.class, () -> open(""));
        assignment("one");
        assertThrows(IOException.class, () -> open("a"), "Used standby has no trustworthy run binding");
        Files.writeString(dir.resolve("reset.pending.json"), "{}");
        assertThrows(IOException.class, () -> open("a"));
        assertFalse(Files.exists(dir.resolve("status.json")));
    }

    @Test void duplicateWorldFieldsCannotAdvertiseFreshness() throws IOException {
        var world = dir.resolve("world-generation.json");
        String invalid = """
            {"schemaVersion":2,"serverId":"a","generationId":"test","used":true,"used":false}
            """;
        Files.writeString(world, invalid);
        assertThrows(IOException.class, () -> open("a"));
        assertEquals(invalid, Files.readString(world));
        assertFalse(Files.exists(dir.resolve("life.json")));
    }

    @Test void activeAssignmentDoesNotCountDeathsBeforeRegionReleasesHeldPlayer() throws IOException {
        standby().close();
        var tasks = new java.util.ArrayList<Runnable>();
        var platform = new Platform(plugin) {
            @Override void dispatch(Player player, Runnable action, Runnable retired) { tasks.add(action); }
        };
        Files.writeString(dir.resolve("modifier.json"), """
            {"protocolVersion":5,"generationId":"test","runId":"one","modifier":"none","state":"HOLD"}
            """);
        var game = new Game(platform, new Journal(dir, "a"), 5);
        var user = new User(GameMode.SURVIVAL);
        user.join(game);
        assertEquals(GameMode.SPECTATOR, user.mode);
        assignment("one");
        game.death(user.id, user.player);
        game.tick();
        game.death(user.id, user.player);
        assertFalse(game.ended());
        user.cancelled = true;
        tasks.removeFirst().run();
        game.death(user.id, user.player);
        assertEquals(GameMode.SPECTATOR, user.mode);
        assertFalse(game.ended());
        user.cancelled = false;
        game.tick();
        tasks.removeFirst().run();
        assertEquals(GameMode.SURVIVAL, user.mode);
        game.death(user.id, user.player);
        assertTrue(game.ended());
    }

    @Test void usedBackendRequiresBoundRunEvenWithNoPlayers() throws IOException {
        Game game = standby();
        var user = new User(GameMode.SURVIVAL);
        user.join(game);
        game.quit(user.id, user.player);
        game.tick();
        assertEquals("one", new Journal(dir, "a").run().runId());
        String status = Files.readString(dir.resolve("status.json"));
        String life = Files.readString(dir.resolve("life.json"));
        assignment("two");
        for (int i = 0; i < 20; i++) game.tick();
        assertTrue(game.locked());
        assertEquals(status, Files.readString(dir.resolve("status.json")));
        assertThrows(IOException.class, () -> open("a"));
        assertEquals(life, Files.readString(dir.resolve("life.json")));
    }

    @Test void absentOrMalformedAuthorityNeverOpensAUsedWorld() throws IOException {
        Game game = standby();
        var user = new User(GameMode.SURVIVAL);
        user.join(game);
        game.close();
        var descriptor = dir.resolve("modifier.json");
        Files.delete(descriptor);
        assertThrows(IOException.class, () -> open("a"));
        for (String fields : new String[]{"", ",\"state\":\"unknown\"",
                ",\"state\":\"ENDED\",\"transferToken\":\"bogus\"",
                ",\"state\":\"ACTIVE\",\"transferToken\":\"" + UUID.randomUUID() + "\""}) {
            Files.writeString(descriptor, """
                {"protocolVersion":5,"generationId":"test","runId":"one","modifier":"none"%s}
                """.formatted(fields));
            assertThrows(IOException.class, () -> open("a"));
        }
    }

    @Test void joinAndDeathCheckTheRunBeforeNextHeartbeat() throws IOException {
        Game game = standby();
        var user = new User(GameMode.SURVIVAL);
        user.join(game);
        assignment("two");
        new User(GameMode.SURVIVAL).join(game);
        assertTrue(game.locked());
        assignment("one");
        game = open("a");
        user.join(game);
        assignment("two");
        game.death(user.id, user.player);
        assertTrue(game.locked());
        assertFalse(Files.readString(dir.resolve("life.json")).contains("PENDING"));
    }

    @Test void changedRunBlocksBothDeathRetryAndAck() throws IOException {
        Game game = standby();
        var user = new User(GameMode.SURVIVAL);
        when(user.player.getListeningPluginChannels()).thenReturn(Set.of(Wire.CHANNEL));
        user.join(game);
        game.tick();
        game.death(user.id, user.player);
        String pending = Files.readString(dir.resolve("life.json"));
        assertTrue(pending.contains("PENDING"));
        assignment("two");
        game.tick();
        assertTrue(game.locked());
        verify(user.player, never()).sendPluginMessage(any(), anyString(), any());
        assignment("one");
        game = open("a");
        user.join(game);
        assignment("two");
        var ack = Wire.death(user.id, "test");
        ack[0] = 10;
        game.receive(user.player, ack);
        assertTrue(game.locked());
        assertEquals(pending, Files.readString(dir.resolve("life.json")));
    }

    @Test void unboundLegacyDeathsAreNeverRelabeledOrErased() throws IOException {
        var game = standby();
        var user = new User(GameMode.SURVIVAL);
        user.join(game);
        game.close();
        String legacy = """
            {"schemaVersion":1,"serverId":"a","generationId":"test","phase":"PENDING","victim":"%s","restore":{}}
            """.formatted(user.id);
        Files.writeString(dir.resolve("life.json"), legacy);
        assertThrows(IOException.class, () -> open("a"));
        assertEquals(legacy, Files.readString(dir.resolve("life.json")));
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
        assignment("one");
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

    @Test void existingStandaloneRestoreMapMigratesAndReplaysAfterInterruption() throws Exception {
        UUID id = UUID.randomUUID();
        var journal = new Journal(dir, "");
        journal.save(new Journal.Run(1, "", "", null, Journal.Phase.IDLE, null, java.util.Map.of(id, GameMode.CREATIVE)));
        journal.remember(id, GameMode.CREATIVE);
        var migrated = new Journal(dir, "");
        assertEquals(GameMode.CREATIVE, migrated.restoration(id));
        assertTrue(migrated.run().restore().isEmpty());
        migrated.remember(id, null);
        assertEquals(0, new Journal(dir, "").restorationCount());
    }
}
