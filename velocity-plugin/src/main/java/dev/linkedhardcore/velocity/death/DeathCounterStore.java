package dev.linkedhardcore.velocity.death;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import dev.linkedhardcore.velocity.death.DeathCounterState.DeathRecord;
import dev.linkedhardcore.velocity.reset.FileResetSignaller;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Persists the proxy death totals outside backend world directories. */
public final class DeathCounterStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path file;
    private final Logger logger;
    private boolean loadFailed;

    public DeathCounterStore(Path file, Logger logger) {
        this.file = file.toAbsolutePath();
        this.logger = logger;
    }

    public synchronized void loadInto(DeathCounterState state) {
        loadFailed = true;
        try {
            Map<UUID, DeathRecord> records = readSnapshot();
            if (records != null) {
                state.restoreAll(records);
                logger.info("[linkedhardcore] Loaded {} death-counter record(s) from {}", records.size(), file);
            }
            loadFailed = false;
        } catch (IOException e) {
            throw new IllegalStateException("Could not restore death counters from " + file, e);
        }
    }

    private Map<UUID, DeathRecord> readSnapshot() throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a regular death-counter file");
        }
        try (JsonReader json = new JsonReader(Files.newBufferedReader(file))) {
            json.setStrictness(Strictness.STRICT);
            Map<UUID, DeathRecord> records = new HashMap<>();
            json.beginArray();
            while (json.hasNext()) {
                DeathRecord record = readRecord(json);
                if (records.putIfAbsent(record.playerUuid(), record) != null) {
                    throw new IOException("Duplicate death counter for " + record.playerUuid());
                }
            }
            json.endArray();
            if (json.peek() != JsonToken.END_DOCUMENT) throw new IOException("Trailing death-counter data");
            return records;
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw new IOException("Invalid death-counter snapshot", e);
        }
    }

    private static DeathRecord readRecord(JsonReader json) throws IOException {
        UUID uuid = null;
        String name = null;
        Integer deaths = null;
        json.beginObject();
        while (json.hasNext()) {
            String field = json.nextName();
            if (field.equals("playerUuid") && uuid == null && json.peek() == JsonToken.STRING) {
                String raw = json.nextString();
                uuid = UUID.fromString(raw);
                if (!uuid.toString().equalsIgnoreCase(raw)) throw new IOException("Invalid player UUID");
            } else if (field.equals("playerName") && name == null && json.peek() == JsonToken.STRING) {
                name = json.nextString();
            } else if (field.equals("deaths") && deaths == null && json.peek() == JsonToken.NUMBER) {
                deaths = Integer.parseInt(json.nextString());
            } else {
                throw new IOException("Invalid or duplicate death-counter field at " + json.getPath());
            }
        }
        json.endObject();
        if (deaths == null) throw new IOException("Missing death count at " + json.getPath());
        return new DeathRecord(uuid, name, deaths);
    }

    public synchronized void save(DeathCounterState state) {
        if (loadFailed) throw new IllegalStateException("Reload death counters before saving " + file);
        try {
            // A journal replay may only carry the latest death, never the other players' totals.
            Map<UUID, DeathRecord> previous = readSnapshot();
            var snapshot = state.snapshot();
            if (previous != null) {
                for (DeathRecord record : snapshot) {
                    DeathRecord old = previous.remove(record.playerUuid());
                    if (old != null && old.deaths() > record.deaths()) {
                        throw new IOException("Refusing to decrease a saved death count");
                    }
                }
                if (!previous.isEmpty()) throw new IOException("Refusing to discard saved players");
            }
            FileResetSignaller.writeAtomic(file, GSON.toJson(snapshot));
        } catch (IOException e) {
            logger.warn("[linkedhardcore] Could not save death counters to {}: {}", file, e.toString());
            throw new UncheckedIOException("Could not persist death counters", e);
        }
    }
}
