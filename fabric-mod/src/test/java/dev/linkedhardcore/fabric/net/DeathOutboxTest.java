package dev.linkedhardcore.fabric.net;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DeathOutboxTest {
    @TempDir Path directory;

    @Test
    void preparationIsIdempotentAndAckRemovalSurvivesReload() {
        Path file = directory.resolve("outbox.json");
        UUID player = UUID.randomUUID();
        DeathOutbox outbox = new DeathOutbox(file, "a");
        var event = outbox.prepare(player, "generation");
        assertEquals(event, outbox.prepare(player, "generation"));
        outbox = new DeathOutbox(file, "a");
        assertEquals(List.of(event), outbox.pending());
        assertFalse(outbox.acknowledge(player, "other-generation"));
        assertFalse(outbox.acknowledge(UUID.randomUUID(), "generation"));
        assertEquals(List.of(event), new DeathOutbox(file, "a").pending());
        assertTrue(outbox.acknowledge(player, "generation"));
        assertTrue(new DeathOutbox(file, "a").pending().isEmpty());
    }

    @Test
    void malformedLegacyAndForeignStateFailClosed() throws Exception {
        Path file = directory.resolve("outbox.json");
        for (String invalid : List.of("null", "{}", "[]", "{broken",
            "{\"schemaVersion\":1,\"protocolVersion\":3,\"serverId\":\"a\",\"deaths\":[{\"playerUuid\":\"" + UUID.randomUUID() + "\"}]}")) {
            Files.writeString(file, invalid);
            assertThrows(IllegalStateException.class, () -> new DeathOutbox(file, "a"));
            assertEquals(invalid, Files.readString(file));
        }
        Files.delete(file);
        new DeathOutbox(file, "a").prepare(UUID.randomUUID(), "generation");
        assertThrows(IllegalStateException.class, () -> new DeathOutbox(file, "b"));
    }

    @Test
    void duplicateKeysNeverReplaceCommittedDeathHistory() throws Exception {
        Path file = directory.resolve("outbox.json");
        UUID id = UUID.randomUUID();
        for (String bad : List.of(
            """
            {"schemaVersion":1,"protocolVersion":4,"serverId":"a","deaths":[
              {"playerUuid":"%s","generationId":"world"}],"deaths":[]}
            """.formatted(id),
            """
            {"schemaVersion":1,"protocolVersion":4,"serverId":"a","deaths":[
              {"playerUuid":"%s","generationId":"world","generationId":"other"}]}
            """.formatted(id))) {
            Files.writeString(file, bad);
            assertThrows(IllegalStateException.class, () -> new DeathOutbox(file, "a"));
            assertEquals(bad, Files.readString(file));
        }
    }

    @Test
    void failedAckIoKeepsTheCommittedEventRetryable() throws Exception {
        Path file = directory.resolve("outbox.json");
        DeathOutbox outbox = new DeathOutbox(file, "a");
        UUID player = UUID.randomUUID();
        var event = outbox.prepare(player, "generation");
        Path backup = directory.resolve("committed.json");
        Files.move(file, backup);
        Files.createDirectory(file);
        Files.writeString(file.resolve("blocker"), "fixture");
        assertThrows(IllegalStateException.class, () -> outbox.acknowledge(player, "generation"));
        Files.delete(file.resolve("blocker"));
        Files.delete(file);
        Files.move(backup, file);
        assertEquals(List.of(event), new DeathOutbox(file, "a").pending());
    }
    @Test
    void v3JournalIsIndexedOnceAndReloadsAReplacementEvenWithMatchingSizeAndTime() throws Exception {
        Path file = directory.resolve("outbox.json");
        UUID player = UUID.randomUUID();
        String legacy = """
            {"schemaVersion":1,"protocolVersion":3,"serverId":"a","deaths":[
              {"playerUuid":"%s","generationId":"world-a"}]}
            """.formatted(player);
        Files.writeString(file, legacy);
        DeathOutbox outbox = new DeathOutbox(file, "a");
        var first = outbox.pending();
        assertEquals(legacy, Files.readString(file));
        assertSame(first, outbox.pending());
        assertEquals(first, List.copyOf(outbox.current("world-a")));
        assertTrue(outbox.current("world-b").isEmpty());
        var replacement = directory.resolve("replacement");
        Files.writeString(replacement, legacy.replace("world-a", "world-b"));
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(file));
        Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        outbox.refresh();
        assertTrue(outbox.current("world-a").isEmpty());
        assertEquals(List.of(new DeathOutbox.Death(player, "world-b")), outbox.pending());
        assertTrue(outbox.acknowledge(player, "world-b"));
        assertTrue(Files.readString(file).contains("\"protocolVersion\":5"));
        assertTrue(new DeathOutbox(file, "a").pending().isEmpty());
    }

    @Test
    void invalidReplacementCannotBecomeTheCommittedSnapshotOrBeOverwritten() throws Exception {
        Path file = directory.resolve("outbox.json");
        DeathOutbox outbox = new DeathOutbox(file, "a");
        DeathOutbox.Death first = outbox.prepare(UUID.randomUUID(), "current");
        Files.writeString(file, "{broken");
        assertThrows(IllegalStateException.class, outbox::pending);
        assertThrows(IllegalStateException.class, () -> outbox.prepare(UUID.randomUUID(), "current"));
        assertEquals(List.of(first), List.copyOf(outbox.current("current")));
        assertEquals("{broken", Files.readString(file));
    }

    @Test
    void capacityFailureMustNotCommitAnUnreadableJournal() {
        Path file = directory.resolve("outbox.json");
        DeathOutbox outbox = new DeathOutbox(file, "a");
        String generation = "界".repeat(32_767);
        for (int i = 0; i < 10; i++) outbox.prepare(UUID.randomUUID(), generation);
        var committed = outbox.pending();
        assertThrows(IllegalStateException.class, () -> outbox.prepare(UUID.randomUUID(), generation));
        assertEquals(committed, new DeathOutbox(file, "a").pending(),
            "A refused new intent must preserve every previously committed report");
    }

    @Test
    void migratedVictorySuppressesOnlyItsOwnGenerationEvenWhenAlreadyAcknowledged() {
        for (boolean acknowledged : List.of(false, true)) {
            Path file = directory.resolve("outbox-" + acknowledged + ".json");
            DeathOutbox outbox = new DeathOutbox(file, "a");
            var retired = outbox.prepare(UUID.randomUUID(), "old");
            var competing = outbox.prepare(UUID.randomUUID(), "current");
            var victory = new RunCompletionStore.Entry(1, "a", UUID.randomUUID(), "current", "dragon_victory", acknowledged);
            var terminal = outbox.recover("current", victory);
            assertTrue(terminal.victory());
            assertEquals(victory.playerUuid(), terminal.event().playerUuid());
            assertEquals(acknowledged, terminal.acknowledged());
            DeathOutbox reloaded = new DeathOutbox(file, "a");
            assertEquals(terminal, reloaded.recover("current", null));
            assertEquals(acknowledged ? List.of(retired) : List.of(retired, competing), reloaded.pending());
            if (!acknowledged) reloaded.acknowledge(terminal);
            assertEquals(List.of(retired), new DeathOutbox(file, "a").pending());
        }
    }
}
