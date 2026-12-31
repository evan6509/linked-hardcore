package dev.linkedhardcore.fabric.status;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.linkedhardcore.fabric.config.ModConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.time.Instant;
import java.util.UUID;
import java.util.function.IntSupplier;

/** Publishes ordered lifecycle snapshots and remembers world use outside the world directory. */
public final class StatusFileWriter {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("linkedhardcore");
    private final String serverId;
    private final Path directory;
    private final String bootId = UUID.randomUUID().toString();
    private WorldGeneration world;
    private boolean dirty;
    private java.util.Set<String> installedModifiers = java.util.Set.of();

    public void setInstalledModifiers(java.util.Set<String> installed) {
        installedModifiers = java.util.Set.copyOf(installed);
    }

    public StatusFileWriter(ModConfig config) {
        this(config.serverId(), ModConfig.CONFIG_DIR);
    }

    public StatusFileWriter(String serverId, Path directory) {
        if (serverId == null || serverId.isBlank() || "change-me".equals(serverId.trim()))
            throw new IllegalArgumentException("Set a real serverId before provisioning a world");
        this.serverId = serverId;
        this.directory = directory;
    }

    /** Unknown/legacy worlds are preserved and classified as used, never as prepared. */
    private void initialize() throws IOException {
        if (world != null) return;
        Path path = directory.resolve("world-generation.json");
        if (!Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try {
                var raw = GSON.fromJson(Files.readString(path), com.google.gson.JsonObject.class);
                if (!raw.getAsJsonPrimitive("used").isBoolean()) throw new IOException("Expected boolean used");
                world = GSON.fromJson(raw, WorldGeneration.class);
                if (world == null || world.schemaVersion != 2 || !serverId.equals(world.serverId)
                    || world.generationId == null || world.generationId.isBlank() || world.used == null) {
                    world = null;
                    throw new IOException("Invalid world-generation.json; refusing to advertise readiness");
                }
            } catch (RuntimeException e) {
                throw new IOException("Invalid world-generation.json", e);
            }
        } else {
            var legacy = new WorldGeneration(2, serverId, UUID.randomUUID().toString(), null, true);
            atomicWrite(path, GSON.toJson(legacy));
            world = legacy;
            LOGGER.warn("[linkedhardcore] Existing world has no preparation identity; preserving it as a used world");
        }
    }

    /** Returns the executor's world identity for death retry correlation. */
    public synchronized String generationId() {
        try {
            initialize();
            return world.generationId;
        } catch (IOException e) {
            throw new IllegalStateException("Could not identify the death's world generation", e);
        }
    }

    /** Called on the server thread before the first arriving player enters play. */
    public synchronized void markWorldUsed() {
        try {
            initialize();
            if (world.used && !dirty) return;
            dirty = true;
            // Keep the in-memory latch set even if persistence fails; publication retries it.
            world = new WorldGeneration(2, serverId, world.generationId, world.completedResetId, true);
            persistUse();
        } catch (IOException e) {
            throw new IllegalStateException("Could not persist world use", e);
        }
    }

    private void persistUse() throws IOException {
        atomicWrite(directory.resolve("world-generation.json"), GSON.toJson(world));
        dirty = false;
    }

    /** Capture the player count inside the publication lock, never before queuing a write. */
    public synchronized void write(IntSupplier onlinePlayers) {
        try {
            initialize();
            int playerCount = onlinePlayers.getAsInt();
            if (playerCount > 0 && !world.used) markWorldUsed();
            if (dirty) persistUse();
            boolean resetPending = Files.exists(directory.resolve("reset.request.json"));
            String state = resetPending ? "resetting" : world.used ? "live" : "ready";
            Reset ack = resetPending && playerCount == 0 ? acknowledgedReset() : null;
            Status body = new Status(2, serverId, state, playerCount, Instant.now().toString(),
                bootId, world.generationId, world.completedResetId, world.used,
                ack == null ? null : ack.requestId, ack == null ? null : ack.completedRunId, installedModifiers);
            atomicWrite(directory.resolve("status.json"), GSON.toJson(body));
        } catch (IOException e) {
            LOGGER.warn("[linkedhardcore] Failed to publish status: {}", e.toString());
        }
    }

    private record Reset(int schemaVersion, String serverId, String previousGenerationId,
                         String previousBootId, String requestId, String completedRunId) { }

    private record RunAssignment(String generationId, String runId) { }

    private Reset acknowledgedReset() {
        try {
            Reset request = GSON.fromJson(Files.readString(directory.resolve("reset.request.json")), Reset.class);
            RunAssignment assignment = GSON.fromJson(Files.readString(directory.resolve("modifier.json")), RunAssignment.class);
            Path pin = directory.resolve("admitted-modifier.json");
            if (!Files.notExists(pin) && (assignment == null
                    || !assignment.equals(GSON.fromJson(Files.readString(pin), RunAssignment.class)))) return null;
            if (assignment != null && world.generationId.equals(assignment.generationId)
                && request != null && request.schemaVersion == 2 && serverId.equals(request.serverId)
                && world.generationId.equals(request.previousGenerationId) && bootId.equals(request.previousBootId)
                && request.requestId != null && !request.requestId.isBlank()
                && request.completedRunId != null && request.completedRunId.equals(assignment.runId) && !request.completedRunId.isBlank()
                && request.equals(GSON.fromJson(Files.readString(directory.resolve("reset.pending.json")), Reset.class))) {
                return request;
            }
        } catch (IOException | com.google.gson.JsonParseException ignored) {
            // Missing, conflicting or partially published evidence cannot authorize deletion.
        }
        return null;
    }

    private static void atomicWrite(Path path, String json) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), path.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, json, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private record WorldGeneration(int schemaVersion, String serverId, String generationId,
                                   String completedResetId, Boolean used) { }
    private record Status(int schemaVersion, String serverId, String state, int playerCount, String updatedAt,
                          String bootId, String generationId, String completedResetId, boolean worldUsed,
                          String acknowledgedResetId, String acknowledgedRunId,
                          java.util.Set<String> installedModifiers) { }
}
