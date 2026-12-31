package dev.linkedhardcore.velocity.routing;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import dev.linkedhardcore.velocity.death.DeathCounterBroadcaster;
import dev.linkedhardcore.velocity.death.DeathCounterState;
import net.kyori.adventure.text.Component;

/** Reconnect to the current run, and never infer world preparation from a disconnect. */
public final class ServerLifecycleListener {
    private final TransferHandler transferHandler;
    private final DeathCounterState deathCounters;

    public ServerLifecycleListener(TransferHandler transferHandler, DeathCounterState deathCounters) {
        this.transferHandler = transferHandler;
        this.deathCounters = deathCounters;
    }

    @Subscribe
    public void onServerPreConnect(ServerPreConnectEvent event) {
        if (!event.getResult().isAllowed()) return;
        var requested = event.getResult().getServer().orElse(event.getOriginalServer());
        // Velocity logs listener exceptions and continues with the remaining event result.
        event.setResult(ServerPreConnectEvent.ServerResult.denied());
        transferHandler.connectionServer(event.getPlayer(), requested.getServerInfo().getName())
            .ifPresent(destination -> event.setResult(ServerPreConnectEvent.ServerResult.allowed(destination)));
    }

    @Subscribe
    public void onServerConnected(ServerPostConnectEvent event) {
        var player = event.getPlayer();
        player.getCurrentServer().ifPresent(connection -> {
            boolean admitted = false;
            try {
                admitted = transferHandler.onBackendJoined(connection.getServerInfo().getName(), player);
            } finally {
                if (!admitted) player.disconnect(Component.text("This run is unavailable. Reconnect to join the current run."));
            }
            if (admitted) {
                transferHandler.refreshName(player);
                DeathCounterBroadcaster.send(connection, deathCounters);
            }
        });
    }
}
