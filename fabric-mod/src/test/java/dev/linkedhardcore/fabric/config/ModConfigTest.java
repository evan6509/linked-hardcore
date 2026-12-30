package dev.linkedhardcore.fabric.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModConfigTest {
    @Test
    void firstBootStopsAtTheTemplateUntilConfigured(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("linkedhardcore/config.json");
        assertThrows(IllegalStateException.class, () -> ModConfig.load(config));
        assertTrue(Files.readString(config).contains("change-me"));
        assertThrows(IllegalStateException.class, () -> ModConfig.load(config));
        assertFalse(Files.exists(config.resolveSibling("world-generation.json")));
        assertFalse(Files.exists(config.resolveSibling("status.json")));
        for (String invalid : List.of("{}", "{\"serverId\":4}", "{\"serverId\":\" CHANGE-ME \"}",
            "{\"serverId\":\"a\",\"ackTimeoutSeconds\":0}", "{\"serverId\":\"a\",\"serverId\":\"b\"}")) {
            Files.writeString(config, invalid);
            assertThrows(IllegalStateException.class, () -> ModConfig.load(config), invalid);
            assertEquals(invalid, Files.readString(config));
        }
        Files.writeString(config, "{\"serverId\":\"alpha\"}");
        assertEquals("alpha", ModConfig.load(config).serverId());
    }
}
