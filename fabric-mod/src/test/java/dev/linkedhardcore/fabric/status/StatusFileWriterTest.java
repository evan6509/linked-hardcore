package dev.linkedhardcore.fabric.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
    void invalidOrReplacedIdentityCannotBeCoercedOrOverwrittenByHeartbeat() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new StatusFileWriter("change-me", directory));
        Path identity = directory.resolve("world-generation.json");
        preparedWorld();
        String valid = Files.readString(identity);
        StatusFileWriter writer = new StatusFileWriter("a", directory);
        writer.write(() -> 0);
        assertEquals("ready", status().get("state").getAsString());
        for (String invalid : List.of(valid.replace("false", "\"false\""), valid.replace("false", "\"garbage\""),
            valid.replace("false", "0"), valid.replace("false", "null"), valid.replace("false", "true,\"used\":false"),
            valid.replace("false", "false,\"ended\":\"false\""), valid.replace("false", "false,\"completedResetId\":\"old\""),
            valid.replace("\"new-world\"", "123"), valid.replace("\"a\"", "\"b\""))) {
            Files.writeString(identity, invalid);
            writer.write(() -> 0);
            assertFalse(Files.exists(directory.resolve("status.json")), invalid);
            new StatusFileWriter("a", directory).write(() -> 0);
            assertFalse(Files.exists(directory.resolve("status.json")), invalid);
            assertEquals(invalid, Files.readString(identity));
        }
        String replacement = valid.replace("new-world", "another-world");
        Files.writeString(identity, replacement);
        writer.write(() -> 1);
        assertFalse(Files.exists(directory.resolve("status.json")));
        assertEquals(replacement, Files.readString(identity));
    }

    @Test
    void unusedWorldToleratesOldAssignmentButRejectsInvalidOrConflictingMetadata() throws Exception {
        preparedWorld();
        Path modifier = directory.resolve("modifier.json");
        StatusFileWriter writer = new StatusFileWriter("a", directory);
        assignment("other", "old-run", "RETIRED");
        writer.write(() -> 0);
        assertEquals("ready", status().get("state").getAsString());
        assertFalse(status().has("retiredRunId"));
        assignment("new-world", "run", "ACTIVE");
        String valid = Files.readString(modifier);
        for (String invalid : List.of("{}", "{broken", valid.replace("none", "unknown"),
            valid.replace("\"protocolVersion\":5", "\"protocolVersion\":4"),
            valid.replace("\"protocolVersion\":5,", ""),
            valid.replace("ACTIVE", "active"), valid.replace("\"run\"", "123"),
            valid.replace("}", ",\"transferToken\":\"1-1-1-1-1\"}"),
            valid.replace("}", ",\"transferToken\":\"abcd1234-abcd-4321-abcd-abcdef123456\"}"))) {
            Files.writeString(modifier, invalid);
            writer.write(() -> 0);
            assertFalse(Files.exists(directory.resolve("status.json")), invalid);
        }
        Files.writeString(modifier, valid);
        writer.write(() -> 0);
        assertEquals("run", identity().get("runId").getAsString());
        assignment("new-world", "different", "ACTIVE");
        writer.write(() -> 0);
        assertFalse(Files.exists(directory.resolve("status.json")));
        assertEquals("run", identity().get("runId").getAsString());
    }

    @Test
    void retirementRequiresPriorProofAndAnEmptyMatchingWorldEvenWhileResetting() throws Exception {
        preparedWorld();
        StatusFileWriter writer = new StatusFileWriter("a", directory);
        assignment("new-world", "run-a", "RETIRED");
        writer.write(() -> 0);
        assertFalse(Files.exists(directory.resolve("status.json")));
        assertFalse(identity().has("runId"));
        assignment("new-world", "run-a", "ACTIVE");
        writer.write(() -> 1);
        assertEquals("run-a", identity().get("runId").getAsString());
        assertFalse(status().has("retiredRunId"));
        // The source may miss ENDED while offline.
        writer = new StatusFileWriter("a", directory);
        assignment("old-world", "run-a", "RETIRED");
        writer.write(() -> 0);
        assertFalse(Files.exists(directory.resolve("status.json")));
        assignment("new-world", "other-run", "RETIRED");
        writer.write(() -> 0);
        assertFalse(Files.exists(directory.resolve("status.json")));
        assignment("new-world", "run-a", "RETIRED");
        writer.write(() -> 1);
        assertFalse(status().has("retiredRunId"));
        writer.write(() -> 0);
        assertEquals("run-a", status().get("retiredRunId").getAsString());
        Files.writeString(directory.resolve("reset.request.json"), "{}");
        writer.write(() -> 0);
        assertEquals("resetting", status().get("state").getAsString());
        assertEquals("run-a", status().get("retiredRunId").getAsString());
        assertFalse(status().has("resettingRequestId"));
        Files.writeString(directory.resolve("reset.request.json"), new com.google.gson.Gson().toJson(java.util.Map.of(
            "schemaVersion", 2, "serverId", "a", "requestId", "fresh-world",
            "previousGenerationId", "new-world", "previousRunId", "run-a",
            "previousBootId", status().get("bootId").getAsString())));
        writer.write(() -> 0);
        assertEquals("fresh-world", status().get("resettingRequestId").getAsString());
        writer.write(() -> 1);
        assertFalse(status().has("retiredRunId"));
    }

    @Test
    void pendingDeathPreventsReadyAndStaleActiveEvenAfterRestart() throws Exception {
        preparedWorld();
        assignment("new-world", "run", "ACTIVE");
        StatusFileWriter writer = new StatusFileWriter("a", directory);
        writer.trackPendingDeath(() -> true);
        writer.write(() -> 0);
        assertEquals("live", status().get("state").getAsString());
        assertTrue(identity().get("ended").getAsBoolean());
        assertNull(new StatusFileWriter("a", directory).assignment(true, false));
    }

    private void assignment(String generation, String run, String state) throws Exception {
        Files.writeString(directory.resolve("modifier.json"), """
            {"protocolVersion":5,"generationId":"%s","runId":"%s","modifier":"none","state":"%s"}
            """.formatted(generation, run, state));
    }

    private JsonObject identity() throws Exception {
        return JsonParser.parseString(Files.readString(directory.resolve("world-generation.json"))).getAsJsonObject();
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

    @Test void conflictingAdmissionPinBlocksRetirementAndOnlyCurrentBootCanAck() throws Exception {
        preparedWorld();
        var writer = new StatusFileWriter("a", directory);
        assignment("new-world", "run-a", "ACTIVE");
        writer.write(() -> 1);
        var request = dev.linkedhardcore.velocity.reset.ResetRequest.create("a", writer.generationId(),
            status().get("bootId").getAsString(), "run-a");
        for (String file : List.of("reset.request.json", "reset.pending.json"))
            Files.writeString(directory.resolve(file), new com.google.gson.Gson().toJson(request));
        assignment("new-world", "run-a", "RETIRED");
        Path pin = directory.resolve("admitted-modifier.json");
        String valid = """
            {"generationId":"new-world","runId":"run-a","modifier":"none"}
            """;
        for (String bad : List.of(valid.replace("run-a", "other"), valid.replace("none", "manhunt"))) {
            Files.writeString(pin, bad);
            writer.write(() -> 0);
            assertFalse(Files.exists(directory.resolve("status.json")));
        }
        Files.writeString(pin, valid);
        writer.write(() -> 1);
        assertFalse(status().has("resettingRequestId"));
        writer.write(() -> 0);
        assertEquals(request.requestId(), status().get("resettingRequestId").getAsString());
        new StatusFileWriter("a", directory).write(() -> 0);
        assertFalse(status().has("resettingRequestId"));
    }
}
