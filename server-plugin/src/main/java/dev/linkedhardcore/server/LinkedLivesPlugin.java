package dev.linkedhardcore.server;

import org.bukkit.GameMode;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.util.Locale;
import java.util.logging.Level;

public final class LinkedLivesPlugin extends JavaPlugin implements Listener, PluginMessageListener {
    private volatile Game game;
    private Runnable cancel;

    @Override public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        try {
            Platform platform = Platform.create(this);
            saveDefaultConfig();
            var settings = new YamlConfiguration();
            settings.load(getDataFolder().toPath().resolve("config.yml").toFile());
            String mode = settings.getString("mode", "");
            String serverId = settings.getString("server-id", "");
            int seconds = settings.getInt("countdown-seconds", -1);
            if (seconds < 1 || seconds > 60 || !(mode.equals("standalone") && serverId.isEmpty()
                    || mode.equals("velocity") && serverId.matches("[a-zA-Z0-9_-]{1,64}"))) {
                throw new IllegalArgumentException("Check mode, server-id and countdown-seconds");
            }

            var journal = new Journal(getDataFolder().toPath(), serverId);
            if (journal.backend()) {
                var messenger = getServer().getMessenger();
                messenger.registerIncomingPluginChannel(this, Wire.CHANNEL, this);
                messenger.registerOutgoingPluginChannel(this, Wire.CHANNEL);
            }
            var running = new Game(platform, journal, seconds);
            for (Player player : getServer().getOnlinePlayers()) {
                platform.dispatch(player, () -> {
                    if (platform.owns(player) && player.isOnline()) running.join(player.getUniqueId(), player);
                }, () -> {});
            }
            cancel = platform.clock(running::tick);
            game = running;
        } catch (Exception failure) {
            // Keep the admission guard registered. Disabling would admit players into an unknown run.
            getLogger().log(Level.SEVERE, Game.LOCKED, failure);
        }
    }

    @Override public void onDisable() {
        if (cancel != null) cancel.run();
        if (game != null) game.close();
        game = null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void preLogin(AsyncPlayerPreLoginEvent event) {
        Game current = game;
        if (current == null || current.locked()) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Game.LOCKED);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (game != null) game.join(player.getUniqueId(), player);
        if (game == null || game.locked()) player.kickPlayer(Game.LOCKED);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (game != null) game.quit(player.getUniqueId(), player);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        if (game != null) game.death(player.getUniqueId(), player);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        if (game != null) game.respawn(player.getUniqueId(), player);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onGameMode(PlayerGameModeChangeEvent event) {
        if (game != null && game.ended() && event.getNewGameMode() != GameMode.SPECTATOR) {
            event.setCancelled(true);
        }
    }

    @Override public void onPluginMessageReceived(String channel, Player carrier, byte[] data) {
        if (game != null && Wire.CHANNEL.equals(channel)) game.receive(carrier, data);
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 1) return false;
        String action = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        if (!action.equals("status") && !sender.hasPermission("linkedhardcore.admin")) {
            sender.sendMessage("You need linkedhardcore.admin to manage a run.");
        } else {
            sender.sendMessage(game == null ? Game.LOCKED :
                    game.command(action, sender instanceof Player player ? player.getUniqueId() : null));
        }
        return true;
    }
}
