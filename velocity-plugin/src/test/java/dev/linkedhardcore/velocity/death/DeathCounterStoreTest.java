package dev.linkedhardcore.velocity.death;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DeathCounterStoreTest {
    private static final String FIRST = """
        {"playerUuid":"7c7cffca-18b7-4625-aec3-b6d0dec71f3c","playerName":"First","deaths":7}""";
    private static final String SECOND = """
        {"playerUuid":"f35d31dd-5419-4a66-b42f-dbda522c4ed6","playerName":"Second","deaths":3}""";

    @TempDir Path directory;
    private Path file;
    private DeathCounterStore store;

    @BeforeEach
    void setUp() {
        file = directory.resolve("death-counters.json");
        store = new DeathCounterStore(file, LoggerFactory.getLogger("test"));
    }

    @Test
    void persistsCountsAcrossStateReload() {
        UUID player = UUID.randomUUID();
        DeathCounterState first = new DeathCounterState();
        store.loadInto(first);
        assertFalse(Files.exists(file));
        first.recordDeath(player, "Player");
        first.recordDeath(player, "Player");
        store.save(first);

        DeathCounterState second = new DeathCounterState();
        store.loadInto(second);
        assertEquals(2, second.count(player));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "{}", "[", "[null]", "[{}]", "[] []", "[/* comment */]", "[1]",
        "[" + FIRST + ",null]", "[" + FIRST + "," + FIRST + "]",
        "[" + FIRST + ",{\"playerName\":\"Second\",\"deaths\":1}]",
        "[" + FIRST + ",{\"playerUuid\":\"1-2-3-4-5\",\"playerName\":\"Second\",\"deaths\":1}]"
    })
    void rejectsInvalidOrDuplicateEntriesWithoutPublishingAPartialSnapshot(String contents) throws IOException {
        assertInvalid(contents);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"playerName\":\" \"", "\"playerName\":12", "\"playerName\":null",
        "\"deaths\":-1", "\"deaths\":1.5", "\"deaths\":\"4\"", "\"deaths\":2147483648",
        "\"deaths\":null", "\"deaths\":1,\"deaths\":2", "\"other\":1", "\"deaths\":0,\"other\":1"
    })
    void rejectsInvalidFieldsAfterAValidPlayer(String replacement) throws IOException {
        String field = replacement.startsWith("\"playerName\"") ? "\"playerName\":\"Second\"" : "\"deaths\":3";
        assertInvalid("[" + FIRST + "," + SECOND.replace(field, replacement) + "]");
    }

    private void assertInvalid(String contents) throws IOException {
        Files.writeString(file, contents);
        DeathCounterState state = new DeathCounterState();
        state.recordDeath(UUID.randomUUID(), "Existing");
        var previous = state.snapshot();

        assertThrows(IllegalStateException.class, () -> store.loadInto(state));
        assertEquals(previous, state.snapshot());
        assertThrows(IllegalStateException.class, () -> store.save(state));
        assertEquals(contents, Files.readString(file));
    }

    @Test
    void failedSaveAndBlockedRestartPreserveOtherPlayersAfterRepair() throws IOException {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        DeathCounterState state = new DeathCounterState();
        state.recordDeath(first, "First");
        state.restore(new DeathCounterState.DeathRecord(second, "Second", 17));
        store.save(state);
        var accepted = state.recordDeath(first, "First");

        Path backup = Files.move(file, directory.resolve("original.json"));
        Files.createDirectory(file);
        Path sentinel = Files.writeString(file.resolve("keep"), "untouched");
        assertThrows(UncheckedIOException.class, () -> store.save(state));
        DeathCounterState restarted = new DeathCounterState();
        DeathCounterStore recovery = new DeathCounterStore(file, LoggerFactory.getLogger("test"));
        assertThrows(IllegalStateException.class, () -> recovery.loadInto(restarted));
        assertEquals("untouched", Files.readString(sentinel));

        Files.delete(sentinel);
        Files.delete(file);
        Files.move(backup, file);
        assertThrows(IllegalStateException.class, () -> recovery.save(restarted));
        recovery.loadInto(restarted);
        assertEquals(1, restarted.count(first));
        restarted.restore(accepted);
        recovery.save(restarted);

        DeathCounterState restored = new DeathCounterState();
        new DeathCounterStore(file, LoggerFactory.getLogger("test")).loadInto(restored);
        assertEquals(2, restored.count(first));
        assertEquals(17, restored.count(second));
        assertEquals(2, restored.snapshot().size());
    }

    @Test
    void journalRecordAloneCannotReplaceAnExistingMultiPlayerFile() throws IOException {
        String original = "[" + FIRST + "," + SECOND + "]";
        Files.writeString(file, original);
        var first = UUID.fromString("7c7cffca-18b7-4625-aec3-b6d0dec71f3c");
        var accepted = new DeathCounterState.DeathRecord(first, "First", 8);
        var partial = new DeathCounterState();
        partial.restore(accepted);
        assertThrows(UncheckedIOException.class, () -> store.save(partial));
        assertEquals(original, Files.readString(file));

        store.loadInto(partial);
        partial.restore(accepted);
        partial.restore(new DeathCounterState.DeathRecord(first, "First", 6));
        store.save(partial);
        assertEquals(8, partial.count(first));
        assertEquals(2, partial.snapshot().size());
    }

    @Test
    void damagedFileAfterStartupCannotBeReplacedByJournalReplay() throws IOException {
        Files.writeString(file, "[" + FIRST + "," + SECOND + "]");
        DeathCounterState state = new DeathCounterState();
        store.loadInto(state);
        String damaged = "[" + FIRST + ",";
        Files.writeString(file, damaged);
        assertThrows(UncheckedIOException.class, () -> store.save(state));
        assertEquals(damaged, Files.readString(file));
    }
}
