package dev.linkedhardcore.velocity.timer;

import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import dev.linkedhardcore.velocity.config.PluginConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunTimerTest {
    @TempDir Path directory;

    private final AtomicLong clock = new AtomicLong();
    private final RunTimerState state = new RunTimerState(clock::get);
    private final ProxyServer proxy = mock(ProxyServer.class);
    private final RegisteredServer backend = server("alpha");
    private final RegisteredServer other = server("beta");
    private Path file;
    private RunTimerStore store;
    private RunTimer timer;

    @BeforeEach
    void setUp() {
        file = directory.resolve("run-timer.json");
        store = new RunTimerStore(file, LoggerFactory.getLogger("test"));
        when(proxy.getServer("alpha")).thenReturn(Optional.of(backend));
        when(proxy.getServer("beta")).thenReturn(Optional.of(other));
        var servers = new LinkedHashMap<String, PluginConfig.BackendServer>();
        servers.put("alpha", new PluginConfig.BackendServer("alpha", "a", directory.resolve("a.json").toString()));
        servers.put("beta", new PluginConfig.BackendServer("beta", "b", directory.resolve("b.json").toString()));
        timer = new RunTimer(proxy, new PluginConfig(servers, 1), state, store);
    }

    @Test
    void pausesOnlyAfterTheLastLinkedPlayerLeavesAndPersistsTheRun() {
        Player first = player();
        Player second = player();

        timer.onServerConnected(join(first, backend));
        clock.addAndGet(1000);
        timer.onServerConnected(join(second, backend));
        clock.addAndGet(1000);
        timer.onDisconnect(disconnect(first));
        clock.addAndGet(1000);
        timer.onDisconnect(disconnect(second));
        clock.addAndGet(60_000);
        assertEquals(3000, state.snapshot().elapsedMillis());

        RunTimerState restored = new RunTimerState(clock::get);
        store.loadInto(restored);
        clock.addAndGet(60_000);
        assertEquals(state.snapshot(), restored.snapshot());

        timer.onServerConnected(join(first, backend));
        clock.addAndGet(500);
        timer.endRun();
        timer.onServerConnected(join(second, backend));
        clock.addAndGet(5000);
        assertEquals(new RunTimerState.Snapshot(3500, true), state.snapshot());
        store.loadInto(restored);
        assertEquals(state.snapshot(), restored.snapshot());

        timer.startNewRun();
        clock.addAndGet(250);
        timer.stop();
        clock.addAndGet(1000);
        store.loadInto(restored);
        assertEquals(new RunTimerState.Snapshot(250, false), restored.snapshot());
    }

    @Test
    void delayedConnectionAfterDisconnectCannotRestartAnOfflineTimer() {
        Player user = player();
        timer.onServerConnected(join(user, backend));
        clock.addAndGet(500);
        timer.onDisconnect(disconnect(user));
        when(proxy.getPlayer(user.getUniqueId())).thenReturn(Optional.empty());
        timer.onServerConnected(join(user, backend));
        clock.addAndGet(500);
        assertEquals(500, state.snapshot().elapsedMillis());
    }

    @Test
    void conflictingLoginAndStaleEventsCannotPauseTheCurrentSession() {
        Player first = player();
        UUID uuid = first.getUniqueId();
        Player conflict = player();
        Player replacement = player();
        when(conflict.getUniqueId()).thenReturn(uuid);
        when(replacement.getUniqueId()).thenReturn(uuid);

        timer.onServerConnected(join(first, backend));
        clock.addAndGet(100);
        timer.onDisconnect(disconnect(conflict));
        clock.addAndGet(100);
        assertEquals(200, state.snapshot().elapsedMillis());

        when(proxy.getPlayer(uuid)).thenReturn(Optional.of(replacement));
        timer.onServerConnected(join(replacement, other));
        timer.onServerConnected(join(first, backend));
        timer.onServerConnected(join(first, server("lobby")));
        timer.onDisconnect(disconnect(first));
        clock.addAndGet(100);
        assertEquals(300, state.snapshot().elapsedMillis());
        timer.onDisconnect(disconnect(replacement));
        clock.addAndGet(100);
        assertEquals(300, restoredSnapshot().elapsedMillis());
        assertEquals(300, state.snapshot().elapsedMillis());
    }

    @Test
    void endAndStartReportFailedWritesAndRetainTheirOriginalTransitionTimeOnRetry() throws IOException {
        timer.onServerConnected(join(player(), backend));
        timer.startNewRun("source");
        clock.addAndGet(150);
        blockWrites();
        assertThrows(UncheckedIOException.class, timer::endRun);
        clock.addAndGet(1_000);
        repairFile();
        timer.endRun();
        assertEquals(new RunTimerState.Snapshot(150, true, "source"), restoredSnapshot());

        blockWrites();
        assertThrows(UncheckedIOException.class, () -> timer.startNewRun("destination"));
        clock.addAndGet(500);
        repairFile();
        timer.startNewRun("destination");
        assertEquals(new RunTimerState.Snapshot(500, false, "destination"), restoredSnapshot());

        RunTimerState restarted = new RunTimerState(clock::get);
        restarted.restore(restoredSnapshot());
        clock.addAndGet(60_000);
        restarted.startNewRun("destination", true);
        clock.addAndGet(50);
        assertEquals(new RunTimerState.Snapshot(550, false, "destination"), restarted.snapshot());
    }

    @Test
    void scheduledCheckpointsRetryFailedDisconnectEvenWhileOffline() throws IOException {
        Player first = player();
        timer.onServerConnected(join(first, backend));
        clock.addAndGet(100);
        blockWrites();
        timer.tick();
        clock.addAndGet(100);
        timer.onDisconnect(disconnect(first));
        timer.tick();
        repairFile();
        clock.addAndGet(60_000);
        timer.tick();
        assertEquals(new RunTimerState.Snapshot(200, false), restoredSnapshot());
    }

    @Test
    void shutdownPreservesDamagedHistoryAndCanRetryWithoutCountingDowntime() throws IOException {
        timer.onServerConnected(join(player(), backend));
        clock.addAndGet(250);
        String original = Files.readString(file);
        Files.writeString(file, "{");
        assertThrows(UncheckedIOException.class, timer::stop);
        assertEquals("{", Files.readString(file));
        Files.writeString(file, original);
        clock.addAndGet(60_000);
        timer.stop();
        assertEquals(new RunTimerState.Snapshot(250, false), restoredSnapshot());
    }

    @Test
    void failingBackendCannotPreventAnotherBroadcastOrTurnASavedTransitionIntoAFailure() {
        Player first = player();
        when(backend.getPlayersConnected()).thenReturn(List.of(first));
        when(other.getPlayersConnected()).thenReturn(List.of(first));
        when(backend.sendPluginMessage(any(), any(byte[].class)))
            .thenThrow(new UncheckedIOException(new IOException("closed connection")));
        timer.endRun();
        verify(other).sendPluginMessage(any(), any(byte[].class));
        assertEquals(new RunTimerState.Snapshot(0, true), restoredSnapshot());
    }

    private RunTimerState.Snapshot restoredSnapshot() {
        RunTimerState restored = new RunTimerState(clock::get);
        new RunTimerStore(file, LoggerFactory.getLogger("test")).loadInto(restored);
        return restored.snapshot();
    }

    private void blockWrites() throws IOException {
        Files.move(file, directory.resolve("backup.json"));
        Files.createDirectory(file);
    }

    private void repairFile() throws IOException {
        Files.delete(file);
        Files.move(directory.resolve("backup.json"), file);
    }

    private static RegisteredServer server(String name) {
        RegisteredServer server = mock(RegisteredServer.class);
        ServerInfo info = mock(ServerInfo.class);
        when(info.getName()).thenReturn(name);
        when(server.getServerInfo()).thenReturn(info);
        when(server.getPlayersConnected()).thenReturn(List.of());
        return server;
    }

    private Player player() {
        Player player = mock(Player.class);
        UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        when(proxy.getPlayer(id)).thenReturn(Optional.of(player));
        return player;
    }

    private static ServerConnectedEvent join(Player player, RegisteredServer server) {
        ServerConnectedEvent event = mock(ServerConnectedEvent.class);
        when(event.getPlayer()).thenReturn(player);
        when(event.getServer()).thenReturn(server);
        return event;
    }

    private static DisconnectEvent disconnect(Player player) {
        DisconnectEvent event = mock(DisconnectEvent.class);
        when(event.getPlayer()).thenReturn(player);
        return event;
    }
}
