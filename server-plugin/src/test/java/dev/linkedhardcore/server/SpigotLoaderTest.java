package dev.linkedhardcore.server;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Server;
import org.bukkit.damage.DamageSource;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.UnsafeValues;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPluginLoader;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SpigotLoaderTest {
    @Test void enableCommandsAndDisable(@TempDir Path directory) throws Exception {
        var server = mock(Server.class);
        var scheduler = mock(BukkitScheduler.class);
        var timer = mock(BukkitTask.class);
        var unsafe = mock(UnsafeValues.class);
        when(server.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getUnsafe()).thenReturn(unsafe);
        when(unsafe.processClass(any(), anyString(), any())).thenAnswer(call -> call.getArgument(2));
        Bukkit.setServer(server);
        var clock = ArgumentCaptor.forClass(Runnable.class);
        when(scheduler.runTaskTimer(any(), clock.capture(), eq(1L), eq(1L))).thenReturn(timer);
        var jar = Files.copy(Path.of(System.getProperty("pluginJar")), directory.resolve("LinkedHardcore.jar"));
        var loader = new JavaPluginLoader(server);
        var plugin = loader.loadPlugin(jar.toFile());
        assertNotSame(getClass().getClassLoader(), plugin.getClass().getClassLoader());
        loader.enablePlugin(plugin);
        assertTrue(plugin.isEnabled());
        var sender = mock(CommandSender.class);
        var start = new String[]{"start"};
        plugin.onCommand(sender, null, "linkedlives", start);
        verify(sender).sendMessage(contains("linkedhardcore.admin"));
        when(sender.hasPermission("linkedhardcore.admin")).thenReturn(true);
        plugin.onCommand(sender, null, "linkedlives", start);
        verify(sender).sendMessage("One shared life remaining.");
        var a = join(plugin);
        var b = join(plugin);
        var death = new PlayerDeathEvent(a, mock(DamageSource.class), java.util.List.of(), 0, null);
        plugin.getClass().getMethod("onDeath", PlayerDeathEvent.class).invoke(plugin, death);
        clock.getValue().run();
        verify(b).setGameMode(GameMode.SPECTATOR);
        var change = new org.bukkit.event.player.PlayerGameModeChangeEvent(b, GameMode.SURVIVAL);
        plugin.getClass().getMethod("onGameMode", change.getClass()).invoke(plugin, change);
        assertTrue(change.isCancelled());
        plugin.getClass().getMethod("onQuit", PlayerQuitEvent.class).invoke(plugin, new PlayerQuitEvent(b, null));
        loader.disablePlugin(plugin);
        verify(timer).cancel();
        assertFalse(plugin.isEnabled());
    }

    private Player join(Object plugin) throws Exception {
        var player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(player.isValid()).thenReturn(true);
        when(player.isOnline()).thenReturn(true);
        plugin.getClass().getMethod("onJoin", PlayerJoinEvent.class).invoke(plugin, new PlayerJoinEvent(player, null));
        return player;
    }
}
