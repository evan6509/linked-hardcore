package dev.linkedhardcore.velocity.death;

import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.ServerConnection;
import dev.linkedhardcore.velocity.net.Protocol;

/** Sends the bounded ranked counter snapshot to a backend server. */
public final class DeathCounterBroadcaster {
    private DeathCounterBroadcaster() {
    }

    public static void send(RegisteredServer server, DeathCounterState state) {
        server.sendPluginMessage(Protocol.CHANNEL, state.frame(server.getPlayersConnected()));
    }

    public static void send(ServerConnection connection, DeathCounterState state) {
        var server = connection.getServer();
        connection.sendPluginMessage(Protocol.CHANNEL, server == null ? state.frame() : state.frame(server.getPlayersConnected()));
    }

    static byte[] encode(java.util.List<DeathCounterState.DeathRecord> ranked) {
        var snapshot = ranked.stream().limit(128)
            .map(record -> new Protocol.DeathCounter(record.playerUuid(), record.playerName().length() <= 64 ? record.playerName() : record.playerUuid().toString(), record.deaths()))
            .toList();
        return Protocol.encodeDeathCounters(snapshot);
    }
}
