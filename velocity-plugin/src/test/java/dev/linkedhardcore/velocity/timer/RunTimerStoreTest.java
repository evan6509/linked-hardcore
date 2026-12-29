package dev.linkedhardcore.velocity.timer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RunTimerStoreTest {
    @TempDir Path directory;
    private Path file;
    private RunTimerStore store;
    private final RunTimerState state = new RunTimerState();

    @BeforeEach
    void setUp() {
        file = directory.resolve("run-timer.json");
        store = new RunTimerStore(file, LoggerFactory.getLogger("test"));
    }

    @Test
    void onlyAnAbsentFileDefaultsToANewTimerAndLegacyTimersRemainReadable() throws IOException {
        store.loadInto(state);
        assertEquals(new RunTimerState.Snapshot(0, false), state.snapshot());
        assertFalse(Files.exists(file));
        Files.writeString(file, "{\"elapsedMillis\":123,\"ended\":true}");
        store.loadInto(state);
        assertEquals(new RunTimerState.Snapshot(123, true), state.snapshot());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "null", "[]", "{", "{}", "{\"elapsedMillis\":0}", "{\"ended\":true}",
        "{\"elapsedMillis\":0,\"ended\":false} {}",
        "{/* comment */\"elapsedMillis\":0,\"ended\":false}",
        "{\"elapsedMillis\":0,\"ended\":false,\"ended\":true}",
        "{\"elapsedMillis\":0,\"ended\":false,\"unknown\":1}",
        "{\"elapsedMillis\":-1,\"ended\":true}",
        "{\"elapsedMillis\":9223372036854775808,\"ended\":true}",
        "{\"elapsedMillis\":1.25,\"ended\":true}",
        "{\"elapsedMillis\":\"2\",\"ended\":true}",
        "{\"elapsedMillis\":null,\"ended\":true}",
        "{\"elapsedMillis\":2,\"ended\":\"false\"}",
        "{\"elapsedMillis\":2,\"ended\":0}",
        "{\"elapsedMillis\":2,\"ended\":null}",
        "{\"elapsedMillis\":2,\"ended\":false,\"runId\":\" \"}",
        "{\"elapsedMillis\":2,\"ended\":false,\"runId\":42}",
        "{\"elapsedMillis\":2,\"ended\":false,\"runId\":null}"
    })
    void malformedTimerCannotReplaceStateOrBeOverwrittenOnShutdown(String contents) throws IOException {
        Files.writeString(file, contents);
        var previous = new RunTimerState.Snapshot(123, true, "finished");
        state.restore(previous);
        assertThrows(IllegalStateException.class, () -> store.loadInto(state));
        assertEquals(previous, state.snapshot());
        assertThrows(IllegalStateException.class, () -> store.save(state.snapshot()));
        assertEquals(contents, Files.readString(file));
    }

    @Test
    void directoryBlocksStartupAndSavesUntilRepairedHistoryIsLoaded() throws IOException {
        Files.createDirectory(file);
        assertThrows(IllegalStateException.class, () -> store.loadInto(state));
        Files.delete(file);
        Files.writeString(file, "{\"elapsedMillis\":200,\"ended\":false,\"runId\":\"current\"}");
        assertThrows(IllegalStateException.class, () -> store.save(state.snapshot()));
        store.loadInto(state);
        assertEquals(new RunTimerState.Snapshot(200, false, "current"), state.snapshot());
        store.save(state.snapshot());
    }
}
