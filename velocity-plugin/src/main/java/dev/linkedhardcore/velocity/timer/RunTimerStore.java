package dev.linkedhardcore.velocity.timer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import dev.linkedhardcore.velocity.reset.FileResetSignaller;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Keeps the timer outside resettable backend worlds. */
public final class RunTimerStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private final Path file;
    private final Logger logger;
    private boolean loadFailed;

    public RunTimerStore(Path file, Logger logger) {
        this.file = file.toAbsolutePath();
        this.logger = logger;
    }

    public synchronized void loadInto(RunTimerState state) {
        loadFailed = true;
        try {
            var snapshot = readSnapshot();
            if (snapshot != null) state.restore(snapshot);
            loadFailed = false;
        } catch (IOException e) {
            throw new IllegalStateException("Could not restore run timer from " + file, e);
        }
    }

    private RunTimerState.Snapshot readSnapshot() throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a regular run-timer file");
        }
        try (JsonReader json = new JsonReader(Files.newBufferedReader(file))) {
            json.setStrictness(Strictness.STRICT);
            Long elapsed = null;
            Boolean ended = null;
            String runId = null; // Legacy checkpoints predate run IDs.
            json.beginObject();
            while (json.hasNext()) {
                String field = json.nextName();
                if (field.equals("elapsedMillis") && elapsed == null && json.peek() == JsonToken.NUMBER) {
                    elapsed = Long.parseLong(json.nextString());
                } else if (field.equals("ended") && ended == null && json.peek() == JsonToken.BOOLEAN) {
                    ended = json.nextBoolean();
                } else if (field.equals("runId") && runId == null && json.peek() == JsonToken.STRING) {
                    runId = json.nextString();
                } else {
                    throw new IOException("Invalid or duplicate run-timer field at " + json.getPath());
                }
            }
            json.endObject();
            if (json.peek() != JsonToken.END_DOCUMENT || elapsed == null || ended == null) {
                throw new IOException("Incomplete or invalid run timer");
            }
            return new RunTimerState.Snapshot(elapsed, ended, runId);
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw new IOException("Invalid run-timer snapshot", e);
        }
    }

    public synchronized void save(RunTimerState.Snapshot snapshot) {
        if (loadFailed) throw new IllegalStateException("Reload run timer before saving " + file);
        if (snapshot == null) throw new IllegalArgumentException("Missing timer snapshot");
        try {
            // The file may have become unreadable since startup, including on shutdown.
            readSnapshot();
            FileResetSignaller.writeAtomic(file, GSON.toJson(snapshot));
        } catch (IOException e) {
            logger.warn("[linkedhardcore] Could not save run timer to {}: {}", file, e.toString());
            throw new UncheckedIOException("Could not persist run timer", e);
        }
    }
}
