package dev.linkedhardcore.fabric.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class StatusFileWriterTest {
    @TempDir Path directory;

    @Test
    void unknownWorldIsPreservedAsUsedAcrossBootsAndLogout() throws Exception {
        StatusFileWriter writer = new StatusFileWriter("a", directory);
        writer.write(() -> 0);
        assertTrue(status().get("worldUsed").getAsBoolean());
        String generation = status().get("generationId").getAsString();
        String boot = status().get("bootId").getAsString();
        new StatusFileWriter("a", directory).write(() -> 0);
        assertEquals("live", status().get("state").getAsString());
        assertEquals(generation, status().get("generationId").getAsString());
        assertNotEquals(boot, status().get("bootId").getAsString());
    }

    @Test
    void firstJoinPersistsWorldUseAndDisconnectCannotRestorePreparation() throws Exception {
        preparedWorld();
        StatusFileWriter writer = new StatusFileWriter("a", directory);
        writer.write(() -> 0);
        assertEquals("ready", status().get("state").getAsString());
        writer.markWorldUsed();
        writer.write(() -> 1);
        writer.write(() -> 0);
        assertEquals("live", status().get("state").getAsString());
        assertTrue(JsonParser.parseString(Files.readString(directory.resolve("world-generation.json")))
            .getAsJsonObject().get("used").getAsBoolean());
        new StatusFileWriter("a", directory).write(() -> 0);
        assertEquals("live", status().get("state").getAsString());
    }

    @Test
    void concurrentWritesCaptureAndPublishInOrderWithoutSharedTemporaryFiles() throws Exception {
        preparedWorld();
        StatusFileWriter writer = new StatusFileWriter("a", directory);
        AtomicInteger captured = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(8)) {
            var writes = new ArrayList<Future<?>>();
            for (int i = 0; i < 100; i++) writes.add(executor.submit(() -> writer.write(captured::incrementAndGet)));
            for (Future<?> write : writes) write.get();
        }
        assertEquals(100, status().get("playerCount").getAsInt());
        assertTrue(status().get("worldUsed").getAsBoolean());
        try (var files = Files.list(directory)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    void pendingResetNeverFabricatesAnEmptyPlayerCount() throws Exception {
        preparedWorld();
        Files.writeString(directory.resolve("reset.request.json"), "{}");
        new StatusFileWriter("a", directory).write(() -> 3);
        assertEquals("resetting", status().get("state").getAsString());
        assertEquals(3, status().get("playerCount").getAsInt());
    }

    @Test
    void acknowledgesOnlyAnEmptyMatchingBootWorldAndRun() throws Exception {
        var writer = new StatusFileWriter("a", directory);
        writer.write(() -> 0);
        var request = dev.linkedhardcore.velocity.reset.ResetRequest.create("a", writer.generationId(),
            status().get("bootId").getAsString(), "run-a");
        String json = new com.google.gson.Gson().toJson(request);
        Files.writeString(directory.resolve("reset.request.json"), json);
        Files.writeString(directory.resolve("reset.pending.json"), json);
        var assignment = new JsonObject();
        assignment.addProperty("generationId", writer.generationId());
        assignment.addProperty("runId", "wrong-run");
        Files.writeString(directory.resolve("modifier.json"), assignment.toString());
        writer.write(() -> 0);
        assertFalse(status().has("acknowledgedRunId"));
        Files.writeString(directory.resolve("admitted-modifier.json"), assignment.toString());
        assignment.addProperty("runId", "run-a");
        Files.writeString(directory.resolve("modifier.json"), assignment.toString());
        writer.write(() -> 0);
        assertFalse(status().has("acknowledgedRunId"));
        Files.writeString(directory.resolve("admitted-modifier.json"), assignment.toString());
        writer.write(() -> 1);
        assertFalse(status().has("acknowledgedRunId"));
        writer.write(() -> 0);
        assertEquals("run-a", status().get("acknowledgedRunId").getAsString());
        assertEquals(request.requestId(), status().get("acknowledgedResetId").getAsString());
        new StatusFileWriter("a", directory).write(() -> 0);
        assertFalse(status().has("acknowledgedRunId"));
    }

    private JsonObject status() throws Exception {
        return JsonParser.parseString(Files.readString(directory.resolve("status.json"))).getAsJsonObject();
    }

    private void preparedWorld() throws Exception {
        Files.writeString(directory.resolve("world-generation.json"),
            "{\"schemaVersion\":2,\"serverId\":\"a\",\"generationId\":\"new-world\",\"used\":false}");
    }

    @Test void placeholderAndStringFlagsNeverProduceFreshEvidence() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new StatusFileWriter("change-me", directory));
        assertFalse(Files.exists(directory.resolve("world-generation.json")));
        preparedWorld();
        Path path = directory.resolve("world-generation.json");
        String bad = Files.readString(path).replace("false", "\"invalid\"");
        Files.writeString(path, bad);
        assertThrows(IllegalStateException.class, () -> new StatusFileWriter("a", directory).generationId());
        assertEquals(bad, Files.readString(path));
    }

    @Test void unchangedHeartbeatsDoNotReplaceWorldMetadata() throws Exception {
        preparedWorld();
        var writer = new StatusFileWriter("a", directory);
        writer.markWorldUsed();
        Path path = directory.resolve("world-generation.json");
        var marker = java.nio.file.attribute.FileTime.fromMillis(1000);
        Files.setLastModifiedTime(path, marker);
        for (int i = 0; i < 20; i++) writer.write(() -> 0);
        assertEquals(marker, Files.getLastModifiedTime(path));
    }

}
