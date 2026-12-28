package dev.linkedhardcore.server;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

final class RegionPlatform extends Platform {
    RegionPlatform(Plugin plugin) { super(plugin); }

    @Override Runnable clock(Runnable tick) {
        return plugin.getServer().getGlobalRegionScheduler()
                .runAtFixedRate(plugin, task -> tick.run(), 1, 1)::cancel;
    }

    @Override boolean owns(Player player) {
        return plugin.getServer().isOwnedByCurrentRegion(player);
    }

    @Override void dispatch(Player player, Runnable action, Runnable retired) {
        if (!player.getScheduler().execute(plugin, action, retired, 1)) retired.run();
    }
}
