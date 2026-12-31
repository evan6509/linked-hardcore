package dev.linkedhardcore.velocity.death;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Persists the proxy death totals outside backend world directories. */
public final class DeathCounterStore {
    private static final Type RECORD_LIST = new TypeToken<List<DeathCounterState.DeathRecord>>() {}.getType();
    private static final Gson GSON = new GsonBuilder().setStrictness(com.google.gson.Strictness.STRICT).setPrettyPrinting().create();

    private final Path file;
    private final Logger logger;

    public DeathCounterStore(Path file, Logger logger) {
        this.file = file;
        this.logger = logger;
    }

    private boolean blocked;

    public synchronized void loadInto(DeathCounterState state) {
        blocked = true;
        if (Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            blocked = false;
            return;
        }
        try {
            if (!Files.isRegularFile(file)) throw new IOException("Not a regular file");
            var json = GSON.fromJson(Files.readString(file), com.google.gson.JsonArray.class);
            List<DeathCounterState.DeathRecord> records = GSON.fromJson(json, RECORD_LIST);
            if (records == null || !GSON.toJsonTree(records, RECORD_LIST).equals(json))
                throw new IOException("Invalid counter schema");
            var seen = new java.util.HashSet<java.util.UUID>();
            for (var row : records) {
                if (row == null || row.playerUuid() == null || !seen.add(row.playerUuid())
                        || row.playerName() == null || row.playerName().isBlank() || row.playerName().length() > 32767
                        || row.deaths() < 0) throw new IOException("Invalid or duplicate counter");
            }
            records.forEach(state::restore);
            blocked = false;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot restore history. Preserve and repair " + file, e);
        }
    }

    public synchronized void save(DeathCounterState state) {
        if (blocked) throw new IllegalStateException("History not restored: " + file);
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temporary, GSON.toJson(state.snapshot(), RECORD_LIST), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            logger.warn("[linkedhardcore] Could not save death counters to {}: {}", file, e.toString());
            throw new UncheckedIOException("Could not persist death counters", e);
        }
    }
}
