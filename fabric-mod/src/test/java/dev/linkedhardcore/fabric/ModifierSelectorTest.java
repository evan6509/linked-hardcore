package dev.linkedhardcore.fabric;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ModifierSelectorTest {
    @TempDir Path directory;

    @Test
    void threeInstalledDefaultOffAndSwitchExclusivelyBeforeLogin() throws Exception {
        Path file = directory.resolve("modifier.json");
        var selector = new ModifierSelector(file, "world", id -> true);
        var modes = Set.of("deathswap", "sharedvitals", "manhunt");
        assertEquals(modes, selector.installed());
        assertFalse(modes.stream().anyMatch(selector::active));
        for (String mode : modes) {
            Files.writeString(file, "{\"generationId\":\"world\",\"modifier\":\"" + mode + "\"}");
            selector.refresh();
            assertTrue(selector.active(mode));
            assertEquals(1, modes.stream().filter(selector::active).count());
            assertTrue(new ModifierSelector(file, "world", id -> true).active(mode));
            var fresh = new ModifierSelector(file, "new-world", id -> true);
            assertFalse(modes.stream().anyMatch(fresh::active));
        }
        Files.writeString(file, "{\"modifier\":\"none\"}");
        selector.refresh();
        assertFalse(modes.stream().anyMatch(selector::active));
        assertFalse(selector.active("none"));
    }

    @Test
    void mapsSingleFabricIdAndRejectsUnavailableAssignment() throws Exception {
        Path file = directory.resolve("modifier.json");
        var selector = new ModifierSelector(file, "world", "shared_vitals"::equals);
        assertTrue(selector.active("sharedvitals"));
        assertFalse(selector.active("shared_vitals"));
        Files.writeString(file, "{\"modifier\":\"manhunt\"}");
        assertThrows(IllegalStateException.class, selector::refresh);
    }

    @Test void admissionRequiresPinnedScopedAssignmentEvenWithOneInstalled() throws Exception {
        Path file = directory.resolve("modifier.json");
        var selector = new ModifierSelector(file, "world", "manhunt"::equals);
        assertThrows(IllegalStateException.class, selector::admit);
        for (String invalid : new String[]{"{}", "{\"modifier\":\"none\"}",
                "{\"generationId\":\"world\",\"modifier\":\"none\"}",
                "{\"generationId\":\"other\",\"runId\":\"one\",\"modifier\":\"none\"}"}) {
            Files.writeString(file, invalid);
            assertThrows(IllegalStateException.class, selector::admit);
        }
        String valid = "{\"protocolVersion\":5,\"state\":\"ACTIVE\",\"generationId\":\"world\",\"runId\":\"one\",\"modifier\":\"none\"}";
        Files.writeString(file, valid);
        selector.admit();
        assertFalse(selector.active("manhunt"));
        Files.writeString(file, valid.replace("\"one\"", "\"two\""));
        assertThrows(IllegalStateException.class, selector::admit);
        var rebooted = new ModifierSelector(file, "world", "manhunt"::equals);
        assertThrows(IllegalStateException.class, rebooted::admit);
        Files.writeString(file, valid.replace("none", "manhunt"));
        assertThrows(IllegalStateException.class, selector::admit);
        assertFalse(selector.active("manhunt"));
    }

}
