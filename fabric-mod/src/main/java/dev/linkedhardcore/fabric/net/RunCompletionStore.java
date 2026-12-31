package dev.linkedhardcore.fabric.net;

import dev.linkedhardcore.common.CheckpointJson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.UUID;

/** Read-only migration of the former separate victory journal. */
final class RunCompletionStore {
    private final Path path;
    private final String serverId;

    record Entry(int schemaVersion, String serverId, UUID playerUuid, String generationId,
                 String reason, Boolean acknowledged) { }

    RunCompletionStore(Path path, String serverId) {
        this.path = path;
        this.serverId = serverId;
    }

    Entry read() {
        if (Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            Entry entry = CheckpointJson.exact(path, Entry.class);
            if (entry == null || entry.schemaVersion != 1 || !serverId.equals(entry.serverId)
                    || entry.playerUuid == null || entry.generationId == null || entry.generationId.isBlank() || entry.generationId.length() > 32767
                    || !"dragon_victory".equals(entry.reason) || entry.acknowledged == null) {
                throw new IOException("Invalid run completion");
            }
            return entry;
        } catch (IOException | com.google.gson.JsonParseException e) {
            throw new IllegalStateException("Cannot read " + path, e);
        }
    }
}
