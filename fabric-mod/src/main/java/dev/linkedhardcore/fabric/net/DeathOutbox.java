package dev.linkedhardcore.fabric.net;

import com.google.gson.Gson;
import dev.linkedhardcore.common.CheckpointJson;
import com.google.gson.GsonBuilder;
import com.google.gson.Strictness;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** One server owns the journal. Atomic replacement protects process crashes, not power loss. */
public final class DeathOutbox {
    private static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final int MAX_JOURNAL_BYTES = 1_048_576;
    private final Path file;
    private final String serverId;
    private Snapshot committed = new Snapshot(null, List.of(), Map.of());

    public DeathOutbox(Path file, String serverId) {
        this.file = file;
        this.serverId = serverId;
        refresh();
    }

    public record Death(UUID playerUuid, String generationId) {
        private boolean valid() {
            return playerUuid != null && generationId != null && !generationId.isBlank()
                && generationId.length() <= 32_767;
        }
    }

    private record Stamp(Object key, FileTime modified, long size) { }
    private record Snapshot(Stamp stamp, List<Death> deaths, Map<String, Set<Death>> index) { }

    private static Stamp stamp(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.size() > MAX_JOURNAL_BYTES) throw new IOException("Invalid outbox file");
        return new Stamp(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size());
    }

    private static Snapshot snapshot(Stamp stamp, List<Death> deaths) throws IOException {
        Map<String, Set<Death>> index = new HashMap<>();
        for (Death event : deaths) {
            if (event == null || !event.valid()
                || !index.computeIfAbsent(event.generationId(), ignored -> new LinkedHashSet<>()).add(event)) {
                throw new IOException("Invalid or duplicate death");
            }
        }
        index.replaceAll((generation, events) -> Collections.unmodifiableSet(events));
        return new Snapshot(stamp, List.copyOf(deaths), Map.copyOf(index));
    }

    /** Poll metadata at admission, before edits and periodically, never parse an unchanged journal per tick. */
    synchronized void refresh() {
        try {
            Stamp current;
            try {
                current = stamp(file);
            } catch (NoSuchFileException missing) {
                if (!committed.deaths.isEmpty()) throw missing;
                committed = new Snapshot(null, List.of(), Map.of());
                return;
            }
            if (current.key != null && current.equals(committed.stamp)) return;
            Saved saved = CheckpointJson.exact(file, Saved.class);
            // Version 4 adds reservation frames. The durable world-scoped death layout is unchanged.
            if (saved == null || saved.schemaVersion != 1 || (saved.protocolVersion != 3 && saved.protocolVersion != 4)
                || !serverId.equals(saved.serverId) || saved.deaths == null || !current.equals(stamp(file))) {
                throw new IOException("Invalid or changing outbox; preserve it for operator recovery");
            }
            committed = snapshot(current, saved.deaths);
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("Could not load death outbox " + file, error);
        }
    }

    public synchronized List<Death> pending() {
        refresh();
        return committed.deaths;
    }

    /** Constant-time lookup even with a large quarantined history from other worlds. */
    synchronized Set<Death> current(String generation) {
        return committed.index.getOrDefault(generation, Set.of());
    }

    /** Commit BEFORE a companion hook may save a completion latch or send a frame. */
    public synchronized Death prepare(UUID player, String generation) {
        Death event = new Death(player, generation);
        if (!event.valid()) throw new IllegalArgumentException("Death requires player and world identity");
        refresh();
        if (!current(generation).contains(event)) {
            List<Death> deaths = new ArrayList<>(committed.deaths);
            deaths.add(event);
            save(deaths);
        }
        return event;
    }

    /** Publish removal before forgetting the event; an interrupted removal only causes replay. */
    public synchronized boolean acknowledge(UUID player, String generation) {
        refresh();
        List<Death> deaths = new ArrayList<>(committed.deaths);
        if (!deaths.remove(new Death(player, generation))) return false;
        save(deaths);
        return true;
    }

    private void save(List<Death> deaths) {
        Path temporary = null;
        try {
            byte[] data = GSON.toJson(new Saved(1, Protocol.PROTOCOL_VERSION, serverId, deaths))
                .getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_JOURNAL_BYTES) throw new IOException("Outbox capacity exceeded; preserving committed deaths");
            Path parent = file.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            temporary = Files.createTempFile(parent, "death-outbox-", ".tmp");
            Files.write(temporary, data);
            Snapshot next = snapshot(stamp(temporary), deaths);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            committed = next;
        } catch (IOException error) {
            throw new IllegalStateException("Could not commit death outbox " + file, error);
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) { /* Never read unpublished files. */ }
            }
        }
    }

    private record Saved(int schemaVersion, int protocolVersion, String serverId, List<Death> deaths) { }
}
