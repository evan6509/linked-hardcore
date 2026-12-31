package dev.linkedhardcore.server;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Common bytecode must link on Spigot without any Paper classes. */
class Platform {
    final Plugin plugin;

    Platform(Plugin plugin) { this.plugin = plugin; }

    static Platform create(Plugin plugin) {
        try {
            Server.class.getMethod("getGlobalRegionScheduler");
        } catch (NoSuchMethodException spigot) {
            return new Platform(plugin);
        }
        try {
            return (Platform) Class.forName("dev.linkedhardcore.server.RegionPlatform")
                    .getDeclaredConstructor(Plugin.class).newInstance(plugin);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot initialize entity scheduling", error);
        }
    }

    Runnable clock(Runnable tick) {
        return plugin.getServer().getScheduler().runTaskTimer(plugin, tick, 1, 1)::cancel;
    }

    boolean owns(Player player) { return true; }

    void dispatch(Player player, Runnable action, Runnable retired) { action.run(); }
}
