package dev.linkedhardcore.velocity.timer;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import dev.linkedhardcore.velocity.config.PluginConfig;
import dev.linkedhardcore.velocity.net.Protocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Persists and broadcasts one proxy-authoritative run timer to occupied backends. */
public final class RunTimer {
    private static final Logger LOGGER = LoggerFactory.getLogger(RunTimer.class);

    private final ProxyServer proxy;
    private final PluginConfig config;
    private final RunTimerState state;
    private final RunTimerStore store;
    private final Map<UUID, Player> onlinePlayers = new HashMap<>();
    private ScheduledTask task;
    private boolean checkpointPending;
    private boolean stopped;

    public RunTimer(ProxyServer proxy, PluginConfig config, RunTimerState state, RunTimerStore store) {
        this.proxy = proxy;
        this.config = config;
        this.state = state;
        this.store = store;
    }

    public synchronized void start(Object plugin) {
        if (stopped || task != null) return;
        for (var player : proxy.getAllPlayers()) {
            if (player.getCurrentServer().filter(connection ->
                config.backendServers().containsKey(connection.getServerInfo().getName())).isPresent()) {
                onlinePlayers.put(player.getUniqueId(), player);
            }
        }
        state.setPlayersOnline(!onlinePlayers.isEmpty());
        task = proxy.getScheduler().buildTask(plugin, this::tick)
            .delay(1, TimeUnit.SECONDS).repeat(1, TimeUnit.SECONDS).schedule();
    }

    @Subscribe
    public synchronized void onServerConnected(ServerConnectedEvent event) {
        if (stopped) return;
        Player player = event.getPlayer();
        if (config.backendServers().containsKey(event.getServer().getServerInfo().getName())) {
            UUID uuid = player.getUniqueId();
            if (proxy.getPlayer(uuid).orElse(null) != player) return;
            onlinePlayers.put(uuid, player);
            occupancyChanged();
        } else {
            leave(player);
        }
    }

    @Subscribe
    public synchronized void onDisconnect(DisconnectEvent event) {
        if (!stopped) leave(event.getPlayer());
    }

    private void leave(Player player) {
        // A conflicting login or a late disconnect can share the live session's UUID.
        UUID uuid = player.getUniqueId();
        if (onlinePlayers.get(uuid) != player) return;
        onlinePlayers.remove(uuid);
        occupancyChanged();
    }

    private void occupancyChanged() {
        state.setPlayersOnline(!onlinePlayers.isEmpty());
        checkpointPending = true;
        tick();
    }

    public synchronized void endRun() {
        if (!stopped) {
            state.endRun();
            saveAndBroadcast();
        }
    }

    public synchronized void startNewRun() {
        startNewRun(null);
    }

    public synchronized void startNewRun(String runId) {
        if (!stopped) {
            state.startNewRun(runId, !onlinePlayers.isEmpty());
            saveAndBroadcast();
        }
    }

    synchronized void tick() {
        if (stopped || (onlinePlayers.isEmpty() && !checkpointPending)) return;
        var snapshot = state.snapshot();
        if (checkpointPending || !snapshot.ended()) {
            try {
                checkpoint(snapshot);
            } catch (UncheckedIOException e) {
                // The store logged the failure. Keep retrying even after the last player leaves.
                return;
            }
        }
        broadcast(snapshot);
    }

    public synchronized void stop() {
        stopped = true;
        if (task != null) {
            task.cancel();
            task = null;
        }
        state.setPlayersOnline(false);
        store.save(state.snapshot());
    }

    private void checkpoint(RunTimerState.Snapshot snapshot) {
        checkpointPending = true;
        store.save(snapshot);
        checkpointPending = false;
    }

    private void saveAndBroadcast() {
        var snapshot = state.snapshot();
        // Run transitions must report failed writes to the transfer journal for retry.
        checkpoint(snapshot);
        broadcast(snapshot);
    }

    private void broadcast(RunTimerState.Snapshot snapshot) {
        byte[] frame = Protocol.encodeRunTimer(snapshot.elapsedMillis(), snapshot.ended());
        for (String name : config.backendServers().keySet()) {
            try {
                proxy.getServer(name).filter(server -> !server.getPlayersConnected().isEmpty())
                    .ifPresent(server -> server.sendPluginMessage(Protocol.CHANNEL, frame));
            } catch (RuntimeException e) {
                LOGGER.warn("[linkedhardcore] Could not broadcast run timer to '{}'", name, e);
            }
        }
    }
}
