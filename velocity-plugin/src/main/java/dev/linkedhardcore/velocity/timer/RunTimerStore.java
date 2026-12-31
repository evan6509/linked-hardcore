package dev.linkedhardcore.velocity.timer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Keeps the timer outside resettable backend worlds. */
public final class RunTimerStore {
    private static final Gson GSON = new GsonBuilder().setStrictness(com.google.gson.Strictness.STRICT).setPrettyPrinting().create();
    private final Path file;
    private final Logger logger;

    public RunTimerStore(Path file, Logger logger) {
        this.file = file;
        this.logger = logger;
    }

    private boolean blocked;

    public synchronized void loadInto(RunTimerState state) {
        blocked = true;
        if (Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            blocked = false;
            return;
        }
        try {
            if (!Files.isRegularFile(file)) throw new IOException("Not a regular file");
            var json = GSON.fromJson(Files.readString(file), com.google.gson.JsonObject.class);
            var snapshot = GSON.fromJson(json, RunTimerState.Snapshot.class);
            if (snapshot == null || !GSON.toJsonTree(snapshot).equals(json)
                    || (snapshot.runId() != null && snapshot.runId().isBlank()))
                throw new IOException("Invalid timer schema");
            state.restore(snapshot);
            blocked = false;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot restore history. Preserve and repair " + file, e);
        }
    }

    public synchronized void save(RunTimerState.Snapshot snapshot) {
        if (blocked) throw new IllegalStateException("History not restored: " + file);
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temporary, GSON.toJson(snapshot), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            logger.warn("[linkedhardcore] Could not save run timer to {}: {}", file, e.toString());
        }
    }
}
