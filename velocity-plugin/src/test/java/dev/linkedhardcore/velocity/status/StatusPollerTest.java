package dev.linkedhardcore.velocity.status;

import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import dev.linkedhardcore.velocity.config.PluginConfig;
import dev.linkedhardcore.velocity.model.ServerState;
import dev.linkedhardcore.velocity.model.ServerStatus;
import dev.linkedhardcore.velocity.routing.TransferHandler;
import dev.linkedhardcore.velocity.reset.FileResetSignaller;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StatusPollerTest {
    @TempDir Path directory;
    private final Map<String, ServerStatus> statuses = new LinkedHashMap<>();

    @Test
    void freshPreparedStatusMakesAnUnavailableBackendRoutable() throws Exception {
        BackendFixture.publish(directory, "a", "world-a", "boot-a", false, 0, null);
        poller(ServerState.UNAVAILABLE, 5).pollOnce();
        assertEquals(ServerState.READY, statuses.get("alpha").state());
    }

    @Test
    void staleStatusMakesAFormerlyReadyBackendUnavailable() throws Exception {
        BackendFixture.publish(directory, "a", "world-a", "boot-a", false, 0, null);
        Files.setLastModifiedTime(directory.resolve("status.json"), FileTime.fromMillis(System.currentTimeMillis() - 5_000));
        poller(ServerState.READY, 1).pollOnce();
        assertEquals(ServerState.UNAVAILABLE, statuses.get("alpha").state());
    }

    @Test
    void usedEmptyWorldAfterOrdinaryRestartStaysResumable() throws Exception {
        BackendFixture.publish(directory, "a", "used-world", "new-boot", true, 0, null);
        poller(ServerState.UNAVAILABLE, 5).pollOnce();
        assertEquals(ServerState.LIVE, statuses.get("alpha").state());
    }

    @Test
    void legacyReadyHeartbeatDoesNotProvePreparation() throws Exception {
        Files.writeString(directory.resolve("status.json"), "{\"state\":\"ready\",\"playerCount\":0}");
        poller(ServerState.READY, 5).pollOnce();
        assertEquals(ServerState.UNAVAILABLE, statuses.get("alpha").state());
    }

    @Test
    void delayedUnusedSnapshotCannotOverwriteDurableWorldUse() throws Exception {
        BackendFixture.publish(directory, "a", "world-a", "boot-a", false, 0, null);
        String oldStatus = Files.readString(directory.resolve("status.json"));
        BackendFixture.publish(directory, "a", "world-a", "boot-a", true, 0, null);
        Files.writeString(directory.resolve("status.json"), oldStatus);
        poller(ServerState.READY, 5).pollOnce();
        assertEquals(ServerState.UNAVAILABLE, statuses.get("alpha").state());
    }

    @Test
    void wrongServerIdentityIsRejected() throws Exception {
        BackendFixture.publish(directory, "other-server", "world-a", "boot-a", false, 0, null);
        poller(ServerState.READY, 5).pollOnce();
        assertEquals(ServerState.UNAVAILABLE, statuses.get("alpha").state());
    }

    @Test
    void malformedFlagsOrCountsAreNeverEvidenceOfFreshness() throws Exception {
        for (String key : List.of("used", "worldUsed", "schemaVersion", "playerCount")) {
            Path file = directory.resolve(key.equals("used") ? "world-generation.json" : "status.json");
            for (String bad : List.of("\"false\"", "null", "2.5", "0.5", "4294967296")) {
                BackendFixture.publish(directory, "a", "world-a", "boot-a", false, 0, null);
                var data = com.google.gson.JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                data.add(key, com.google.gson.JsonParser.parseString(bad));
                Files.writeString(file, data.toString());
                poller(ServerState.READY, 5).pollOnce();
                assertEquals(ServerState.UNAVAILABLE, statuses.get("alpha").state(), key + " = " + bad);
            }
        }
    }

    private StatusPoller poller(ServerState state, int staleSeconds) {
        ProxyServer proxy = mock(ProxyServer.class);
        RegisteredServer server = mock(RegisteredServer.class);
        when(server.getPlayersConnected()).thenReturn(List.of());
        when(proxy.getServer("alpha")).thenReturn(Optional.of(server));
        Map<String, PluginConfig.BackendServer> backends = new LinkedHashMap<>();
        backends.put("alpha", new PluginConfig.BackendServer("alpha", "a", directory.resolve("status.json").toString()));
        PluginConfig config = new PluginConfig(backends, 1, staleSeconds);
        statuses.put("alpha", new ServerStatus("alpha", state));
        var logger = LoggerFactory.getLogger("test");
        TransferHandler handler = new TransferHandler(proxy, config, statuses, new FileResetSignaller(config, logger), logger);
        return new StatusPoller(this, proxy, config, statuses, handler, logger);
    }

    @Test void stringFlagsAndContradictoryCountsAreNeverReady() throws Exception {
        var backend = new PluginConfig.BackendServer("alpha", "a", directory.resolve("status.json").toString());
        for (String name : List.of("world-generation.json", "status.json")) {
            BackendFixture.publish(directory, "a", "world", "boot", false, 0, null);
            Path path = directory.resolve(name);
            String bad = Files.readString(path).replace("false", "\"invalid\"");
            Files.writeString(path, bad);
            org.junit.jupiter.api.Assertions.assertNull(BackendSnapshot.read(backend, 60));
            org.junit.jupiter.api.Assertions.assertNull(BackendSnapshot.readIdentity(backend));
            assertEquals(bad, Files.readString(path));
        }
        BackendFixture.publish(directory, "a", "world", "boot", false, 1, null);
        org.junit.jupiter.api.Assertions.assertNull(BackendSnapshot.read(backend, 60));
    }

}
