package dev.linkedhardcore.velocity.death;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DeathCounterStoreTest {

    @Test
    void persistsCountsAcrossStateReload(@TempDir Path tempDir) {
        Path file = tempDir.resolve("death-counters.json");
        DeathCounterStore store = new DeathCounterStore(file, LoggerFactory.getLogger("test"));
        UUID player = UUID.randomUUID();

        DeathCounterState first = new DeathCounterState();
        first.recordDeath(player, "Player");
        first.recordDeath(player, "Player");
        store.save(first);

        DeathCounterState second = new DeathCounterState();
        store.loadInto(second);
        assertEquals(2, second.count(player));
    }

    @Test void corruptHistoryCannotBeReplacedByPartialState(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("history.json");
        var store = new DeathCounterStore(path, LoggerFactory.getLogger("test"));
        var state = new DeathCounterState();
        UUID user = UUID.randomUUID();
        state.recordDeath(user, "one");
        store.save(state);
        String good = java.nio.file.Files.readString(path);
        for (String bad : java.util.List.of("null", "{}", good.replace("1\n", "-1\n"),
                good.replace("1\n", "\"1\"\n"), good.replace("]", ",null]"))) {
            java.nio.file.Files.writeString(path, bad);
            var fresh = new DeathCounterState();
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> store.loadInto(fresh));
            assertEquals(0, fresh.count(user));
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> store.save(fresh));
            assertEquals(bad, java.nio.file.Files.readString(path));
        }
        java.nio.file.Files.writeString(path, good);
        store.loadInto(state);
        store.save(state);
    }

    @Test void timerCannotOverwriteUnreadableOrMalformedSnapshot(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("timer.json");
        var store = new dev.linkedhardcore.velocity.timer.RunTimerStore(path, LoggerFactory.getLogger("test"));
        var state = new dev.linkedhardcore.velocity.timer.RunTimerState();
        java.nio.file.Files.createDirectory(path);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> store.loadInto(state));
        java.nio.file.Files.delete(path);
        for (String bad : java.util.List.of("{}", "null", "{\"elapsedMillis\":123,\"ended\":\"false\"}")) {
            java.nio.file.Files.writeString(path, bad);
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> store.loadInto(state));
            state.setPlayersOnline(true);
            state.endRun();
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> store.save(state.snapshot()));
            assertEquals(bad, java.nio.file.Files.readString(path));
        }
    }

    @Test void largeRankingsRemainBoundedAndConcurrentReadersGetIndependentFrames() {
        var state = new DeathCounterState();
        for (int i = 1; i <= 10001; i++) {
            state.restore(new DeathCounterState.DeathRecord(new UUID(1, i), "界".repeat(64), i));
            if (i >= 10000) {
                var bytes = state.frame();
                org.junit.jupiter.api.Assertions.assertTrue(bytes.length < 32767);
                assertEquals(i, state.ranked().size());
                assertEquals(i, state.ranked().getFirst().deaths());
                java.util.stream.IntStream.range(0, 12).parallel().forEach(n -> {
                    var copy = state.frame();
                    org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, copy);
                    copy[0] = 0;
                });
            }
        }
    }

}
