package dev.linkedhardcore.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import org.bukkit.GameMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Single writer under the game's monitor. No world paths or reset acknowledgements. */
final class Journal {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final int LIMIT = 1_048_576;

    enum Phase { IDLE, PREPARED, PLAYING, PENDING, ENDED }

    record Run(int schemaVersion, String serverId, String generationId, Phase phase,
               UUID victim, Map<UUID, GameMode> restore) {
        Run {
            restore = Map.copyOf(restore);
            if (schemaVersion != 1 || serverId == null || generationId == null || phase == null
                    || (phase == Phase.PENDING && victim == null)
                    || (victim != null && phase != Phase.ENDED && phase != Phase.PENDING)
                    || restore.containsValue(GameMode.SPECTATOR)
                    || (serverId.isEmpty() ? !generationId.isEmpty() || phase == Phase.PENDING
                        || phase == Phase.PREPARED || (phase == Phase.ENDED && victim == null)
                        : generationId.isBlank() || phase == Phase.IDLE || !restore.isEmpty())) {
                throw new IllegalArgumentException("Invalid linked life record");
            }
        }

        boolean ended() { return phase == Phase.PENDING || phase == Phase.ENDED; }

        Run change(Phase next, UUID killed) {
            return new Run(1, serverId, generationId, next, killed, restore);
        }

    }

    private record Restoration(UUID player, GameMode mode) {}
    private final Map<UUID, GameMode> restorations = new HashMap<>();

    GameMode restoration(UUID player) { return restorations.get(player); }
    int restorationCount() { return restorations.size(); }

    // A single fixed-size record per offline or spectating player. Migrate the old
    // map only after all its records exist, so an interrupted upgrade is repeatable.
    private void loadRestorations() throws IOException {
        Path folder = Files.createDirectories(directory.resolve("restore"));
        try (var paths = Files.list(folder)) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".json")).toList()) {
                var record = read("restore/" + path.getFileName(), Restoration.class);
                if (record.player == null || record.mode == null || record.mode == GameMode.SPECTATOR
                        || !path.getFileName().toString().equals(record.player + ".json"))
                    throw new IOException("Invalid restoration " + path);
                restorations.put(record.player, record.mode);
            }
        }
        if (!current.restore.isEmpty()) {
            for (var entry : current.restore.entrySet()) {
                GameMode prior = restoration(entry.getKey());
                if (prior != null && prior != entry.getValue()) throw new IOException("Conflicting restoration");
                remember(entry.getKey(), entry.getValue());
            }
            save(new Run(1, "", "", current.phase, current.victim, Map.of()));
        }
    }

    void remember(UUID id, GameMode mode) throws IOException {
        String name = "restore/" + id + ".json";
        if (mode == null) {
            Files.delete(directory.resolve(name));
            restorations.remove(id);
        } else {
            write(name, new Restoration(id, mode));
            restorations.put(id, mode);
        }
    }

    private record World(int schemaVersion, String serverId, String generationId, Boolean used,
                         String completedResetId) {}
    private record Assignment(String generationId, String runId, String modifier) {}
    private record Status(int schemaVersion, String serverId, String generationId, String bootId,
                          String updatedAt, String state, int playerCount, boolean worldUsed,
                          Set<String> installedModifiers) {}

    private final Path directory;
    private final String boot = UUID.randomUUID().toString();
    private final String serverId;
    private World world;
    private Run current;

    Journal(Path directory, String serverId) throws IOException {
        this.directory = directory;
        this.serverId = serverId;
        Files.createDirectories(directory);
        if (backend()) {
            world = read("world-generation.json", World.class);
            if (world.schemaVersion != 2 || !serverId.equals(world.serverId)
                    || world.generationId == null || !world.generationId.matches("[a-zA-Z0-9._-]{1,256}")
                    || world.used == null || world.completedResetId != null) {
                throw new IOException("Expected a first-boot schema-2 generation for " + serverId);
            }
            verifyWorld();
        } else if (!Files.notExists(directory.resolve("world-generation.json"))) {
            throw new IOException("Cannot run standalone with backend metadata");
        }

        if (Files.notExists(directory.resolve("life.json"))) {
            if (backend() && world.used) throw new IOException("Missing journal for a used backend");
            var initial = new Run(1, serverId, backend() ? world.generationId : "",
                    backend() ? Phase.PREPARED : Phase.IDLE, null, Map.of());
            if (backend()) save(initial);
            else current = initial;
        } else {
            current = read("life.json", Run.class);
            if (!serverId.equals(current.serverId) || (backend() &&
                    (!world.generationId.equals(current.generationId)
                    || (!world.used && current.phase != Phase.PREPARED)))) {
                throw new IOException("Journal does not match the configured backend and generation");
            }
            // A crash between the use latch and PLAYING can only consume a standby.
            if (backend() && world.used && current.phase == Phase.PREPARED) {
                save(current.change(Phase.PLAYING, null));
            }
        }
        if (!backend()) loadRestorations();
    }

    boolean backend() { return !serverId.isEmpty(); }
    Run run() { return current; }

    void save(Run next) throws IOException {
        write("life.json", next);
        current = next;
    }

    void verifyWorld() throws IOException {
        if (!backend()) return;
        if (!Files.notExists(directory.resolve("reset.request.json"))
                || !Files.notExists(directory.resolve("reset.pending.json"))
                || !world.equals(read("world-generation.json", World.class))) {
            throw new IOException("Reset marker or conflicting generation. Backend locked.");
        }
    }

    private void verifyAssignment() throws IOException {
        Assignment assignment = read("modifier.json", Assignment.class);
        if (!world.generationId.equals(assignment.generationId) || !"none".equals(assignment.modifier)
                || assignment.runId == null || assignment.runId.isBlank()) {
            throw new IOException("Missing or unsupported Velocity assignment");
        }
    }

    void arrive() throws IOException {
        if (!backend()) return;
        verifyWorld();
        if (!world.used) {
            world = new World(2, serverId, world.generationId, true, null);
            write("world-generation.json", world);
            save(current.change(Phase.PLAYING, null));
        }
        verifyAssignment();
    }

    void heartbeat(int players) throws IOException {
        verifyWorld();
        if (players > 0) {
            if (!world.used) throw new IOException("Occupied unused backend");
            verifyAssignment();
        }
        write("status.json", new Status(2, serverId, world.generationId, boot, Instant.now().toString(),
                world.used ? "live" : "ready", players, world.used, Set.of()));
    }

    private <T> T read(String name, Class<T> type) throws IOException {
        Path path = directory.resolve(name);
        if (Files.size(path) > LIMIT) throw new IOException("Oversize " + name);
        try {
            var input = JSON.fromJson(Files.readString(path), JsonObject.class);
            if (input == null) throw new IOException("Empty " + name);
            T result = JSON.fromJson(input, type);
            // Gson otherwise converts arbitrary strings to false, which could advertise a used world as ready.
            if (!JSON.toJsonTree(result).equals(input)) throw new IOException("Unexpected fields or types in " + name);
            return result;
        } catch (RuntimeException error) {
            throw new IOException("Invalid " + name, error);
        }
    }

    private void write(String name, Object data) throws IOException {
        byte[] bytes = JSON.toJson(data).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length > LIMIT) throw new IOException("Oversize " + name);
        Path tmp = Files.createTempFile(directory, directory.resolve(name).getFileName().toString(), ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
