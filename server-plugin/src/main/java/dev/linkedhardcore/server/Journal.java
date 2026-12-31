package dev.linkedhardcore.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.linkedhardcore.common.CheckpointJson;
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

    enum Phase { IDLE, PREPARED, HOLD, PLAYING, PENDING, ENDED, RETIRED }

    record Run(int schemaVersion, String serverId, String generationId, String runId, Phase phase,
               UUID victim, Map<UUID, GameMode> restore) {
        Run {
            restore = Map.copyOf(restore);
            boolean bound = serverId != null && !serverId.isEmpty() && phase != Phase.PREPARED;
            if (serverId == null || generationId == null || phase == null
                    || (bound ? schemaVersion != 2 || runId == null || runId.isBlank()
                              : schemaVersion != 1 || runId != null)
                    || (phase == Phase.PENDING && victim == null)
                    || (victim != null && phase != Phase.ENDED && phase != Phase.PENDING && phase != Phase.RETIRED)
                    || restore.containsValue(GameMode.SPECTATOR)
                    || (serverId.isEmpty() ? !generationId.isEmpty()
                        || !(phase == Phase.IDLE || phase == Phase.PLAYING || phase == Phase.ENDED && victim != null)
                        : generationId.isBlank() || phase == Phase.IDLE || !restore.isEmpty())) {
                throw new IllegalArgumentException("Invalid linked life record");
            }
        }

        boolean protectedMode() {
            return phase == Phase.HOLD || phase == Phase.PENDING || phase == Phase.ENDED || phase == Phase.RETIRED;
        }

        Run change(Phase next, UUID killed) {
            return new Run(schemaVersion, serverId, generationId, runId, next, killed, restore);
        }

        Run withModes(Map<UUID, GameMode> modes) {
            return new Run(schemaVersion, serverId, generationId, runId, phase, victim, modes);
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
            save(current.withModes(Map.of()));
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
    enum State { ACTIVE, HOLD, ENDED, RETIRED }
    record Assignment(String generationId, String runId, String modifier, State state, UUID transferToken, int protocolVersion) {
        boolean authorizes(UUID token) {
            return state == State.ENDED && java.util.Objects.equals(transferToken, token);
        }
    }
    private record Status(int schemaVersion, String serverId, String generationId, String bootId,
                          String updatedAt, String state, int playerCount, boolean worldUsed,
                          Set<String> installedModifiers, boolean resetSupported, int protocolVersion) {}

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
            var initial = new Run(1, serverId, backend() ? world.generationId : "", null,
                    backend() ? Phase.PREPARED : Phase.IDLE, null, Map.of());
            if (backend()) save(initial);
            else current = initial;
        } else {
            current = read("life.json", Run.class);
            if (!serverId.equals(current.serverId) || (backend() &&
                    (!world.generationId.equals(current.generationId)
                    || world.used != (current.phase != Phase.PREPARED)))) {
                throw new IOException("Journal does not match the configured backend and generation");
            }
            // Never infer a used world's missing run ID from a possibly newer assignment.
            if (backend() && world.used) refresh();
        }
        if (!backend()) loadRestorations();
    }

    boolean backend() { return !serverId.isEmpty(); }
    Run run() { return current; }

    void save(Run next) throws IOException {
        write("life.json", next);
        current = next;
    }

    private void verifyWorld() throws IOException {
        if (!Files.notExists(directory.resolve("reset.request.json"))
                || !Files.notExists(directory.resolve("reset.pending.json"))
                || !world.equals(read("world-generation.json", World.class))) {
            throw new IOException("Reset marker or conflicting generation. Backend locked.");
        }
    }

    Assignment arrive() throws IOException {
        if (!backend()) return null;
        verifyWorld();
        if (!world.used) {
            // Even a rejected arrival can create player data. Consume readiness first.
            world = new World(2, serverId, world.generationId, true, null);
            write("world-generation.json", world);
        }
        return applyAssignment();
    }

    Assignment refresh() throws IOException {
        verifyWorld();
        return world.used ? applyAssignment() : null;
    }

    private Assignment applyAssignment() throws IOException {
        Assignment assignment = read("modifier.json", Assignment.class);
        if (assignment.protocolVersion != Wire.VERSION || !world.generationId.equals(assignment.generationId) || !"none".equals(assignment.modifier)
                || assignment.runId == null || assignment.runId.isBlank() || assignment.state == null
                || (current.runId != null && !current.runId.equals(assignment.runId))
                || (assignment.transferToken != null && assignment.state != State.ENDED)) {
            throw new IOException("Conflicting or unsupported Velocity assignment");
        }
        if (current.phase == Phase.RETIRED && assignment.state != State.RETIRED
                || current.phase == Phase.ENDED && assignment.state != State.ENDED && assignment.state != State.RETIRED
                || (current.phase == Phase.PLAYING || current.phase == Phase.PENDING) && assignment.state == State.HOLD) {
            throw new IOException("Velocity assignment regressed from " + current.phase + " to " + assignment.state);
        }
        // Only a matching death ACK may clear PENDING. A source never reopens for play.
        Phase next = current.phase == Phase.PENDING ? Phase.PENDING : switch (assignment.state) {
            case HOLD -> Phase.HOLD;
            case ACTIVE -> Phase.PLAYING;
            case ENDED -> Phase.ENDED;
            case RETIRED -> Phase.RETIRED;
        };
        if (current.phase != next) {
            save(new Run(2, serverId, world.generationId, assignment.runId, next, current.victim, Map.of()));
        }
        return assignment;
    }

    Assignment heartbeat(int players) throws IOException {
        Assignment assignment = refresh();
        if (players > 0 && !world.used) throw new IOException("Occupied unused backend");
        write("status.json", new Status(2, serverId, world.generationId, boot, Instant.now().toString(),
                world.used ? "live" : "ready", players, world.used, Set.of(), false, Wire.VERSION));
        return assignment;
    }

    private <T> T read(String name, Class<T> type) throws IOException {
        Path path = directory.resolve(name);
        if (Files.size(path) > LIMIT) throw new IOException("Oversize " + name);
        return CheckpointJson.exact(path, type);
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
