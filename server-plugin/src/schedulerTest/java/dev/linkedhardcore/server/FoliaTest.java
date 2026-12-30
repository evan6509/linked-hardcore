package dev.linkedhardcore.server;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.EntityScheduler.EntitySchedulerTickList;
import io.papermc.paper.threadedregions.scheduler.FoliaEntityScheduler;
import io.papermc.paper.threadedregions.scheduler.FoliaGlobalRegionScheduler;
import org.bukkit.GameMode;
import org.bukkit.Server;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FoliaTest {
    private final Server server = mock(Server.class);
    private final Plugin plugin = mock(Plugin.class);
    private final FoliaGlobalRegionScheduler global = new FoliaGlobalRegionScheduler();
    private final ExecutorService west = Executors.newSingleThreadExecutor();
    private final ExecutorService east = Executors.newSingleThreadExecutor();
    private Runnable cancel;
    private Game game;
    private Journal journal;

    private final class User {
        final UUID id;
        final Player player = mock(Player.class);
        final CraftEntity entity = new CraftEntity();
        ExecutorService region;
        volatile GameMode mode = GameMode.SURVIVAL;

        User(UUID id, ExecutorService owner) throws Exception {
            this.id = id;
            migrate(owner);
            when(player.getScheduler()).thenReturn(new FoliaEntityScheduler(entity));
            when(server.isOwnedByCurrentRegion(player)).thenAnswer(call -> TickThread.isTickThreadFor(entity.getHandleRaw()));
            when(player.isOnline()).thenAnswer(call -> {
                checkOwner();
                return true;
            });
            when(player.isValid()).thenReturn(true);
            when(player.getGameMode()).thenAnswer(call -> {
                checkOwner();
                return mode;
            });
            doAnswer(call -> {
                checkOwner();
                mode = call.getArgument(0);
                return null;
            }).when(player).setGameMode(any());
            region.submit(() -> game.join(id, player)).get();
        }

        void checkOwner() { TickThread.ensureTickThread(entity.getHandleRaw(), "Wrong player owner"); }

        void migrate(ExecutorService owner) throws Exception {
            region = owner;
            owner.submit(() -> {
                entity.getHandleRaw().owner = Thread.currentThread();
                entity.taskScheduler.registerTo(new EntitySchedulerTickList());
            }).get();
        }

        void tick() throws Exception { region.submit(entity.taskScheduler::executeTick).get(); }

        void retire() throws Exception {
            region.submit(() -> {
                entity.getHandleRaw().owner = null;
                entity.taskScheduler.retire();
            }).get();
        }
    }

    @BeforeEach void setup(@TempDir Path directory) throws Exception {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(server.getGlobalRegionScheduler()).thenReturn(global);
        var platform = assertInstanceOf(RegionPlatform.class, Platform.create(plugin));
        journal = new Journal(directory, "");
        game = new Game(platform, journal, 5);
        game.command("start", null);
        cancel = platform.clock(game::tick);
    }

    @AfterEach void stop() {
        if (cancel != null) cancel.run();
        west.close();
        east.close();
        assertFalse(game.locked());
    }

    @Test void simultaneousDeathsAndMigrationBeforeExecution() throws Exception {
        var a = new User(UUID.randomUUID(), west);
        var b = new User(UUID.randomUUID(), east);
        var first = west.submit(() -> game.death(a.id, a.player));
        var second = east.submit(() -> game.death(b.id, b.player));
        first.get();
        second.get();
        var victim = journal.run().victim();
        assertTrue(Set.of(a.id, b.id).contains(victim));
        global.tick();
        a.migrate(east);
        b.migrate(west);
        a.tick();
        b.tick();
        assertEquals(GameMode.SPECTATOR, a.mode);
        assertEquals(GameMode.SPECTATOR, b.mode);
        assertEquals(victim, journal.run().victim());
        game.command("stop", null);
        global.tick();
        a.migrate(west);
        a.tick();
        b.tick();
        assertEquals(GameMode.SURVIVAL, a.mode);
        global.tick(); // Commit the completed entity-thread restorations together.
        assertTrue(journal.run().restore().isEmpty());
    }

    @Test void retirementBeforeAndAfterSubmissionDoesNotEvictReplacement() throws Exception {
        var a = new User(UUID.randomUUID(), west);
        var b = new User(UUID.randomUUID(), east);
        game.death(a.id, a.player);
        b.retire();
        global.tick();
        var replacement = new User(a.id, east);
        a.retire();
        global.tick();
        replacement.tick();
        assertEquals(GameMode.SPECTATOR, replacement.mode);
        verify(a.player, never()).isOnline();
        verify(b.player, never()).isOnline();
    }

    @Test void wrongOwnerIsSkippedAndStopInvalidatesQueuedWork() throws Exception {
        var a = new User(UUID.randomUUID(), west);
        game.death(a.id, a.player);
        doReturn(false).when(server).isOwnedByCurrentRegion(a.player);
        global.tick();
        a.tick();
        verify(a.player, never()).isOnline();
        doReturn(true).when(server).isOwnedByCurrentRegion(a.player);
        for (int i = 0; i < 20; i++) global.tick();
        game.command("stop", null);
        a.tick();
        verify(a.player, never()).setGameMode(any());
        game.command("start", null);
        game.death(a.id, a.player);
        global.tick();
        game.close();
        a.tick();
        verify(a.player, never()).setGameMode(any());
    }
}
