package dev.linkedhardcore.fabric.status;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.linkedhardcore.fabric.config.Metadata;
import dev.linkedhardcore.fabric.config.ModConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

import static dev.linkedhardcore.fabric.status.Assignment.State.*;

/** Publishes ordered lifecycle snapshots and remembers world use outside the world directory. */
public final class StatusFileWriter {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("linkedhardcore");
    private final String serverId;
    private final Path directory;
    private final Path identity;
    private final String bootId = UUID.randomUUID().toString();
    private WorldGeneration world;
    private BooleanSupplier pendingDeath = () -> false;
    private boolean useRequested;
    private boolean endRequested;
    private boolean warned;
    private java.util.Set<String> installedModifiers = java.util.Set.of();

    public synchronized void setInstalledModifiers(java.util.Set<String> installed) {
        installedModifiers = java.util.Set.copyOf(installed);
    }

    public StatusFileWriter(ModConfig config) {
        this(config.serverId(), ModConfig.configDirectory());
    }

    public StatusFileWriter(String serverId, Path directory) {
        ModConfig.requireServerId(serverId);
        this.serverId = serverId;
        this.directory = directory;
        this.identity = directory.resolve("world-generation.json");
    }

    /** Never overwrite a changed, malformed or removed identity under a running server. */
    private void checkIdentity() throws IOException {
        if (world == null && Files.notExists(identity, LinkOption.NOFOLLOW_LINKS)) {
            // Only the external executor can prove a world is new.
            commit(new WorldGeneration(2, serverId, UUID.randomUUID().toString(), null, true, null, false));
            LOGGER.warn("[linkedhardcore] Missing preparation identity; preserving world as used");
            return;
        }
        Metadata raw = Metadata.read(identity);
        WorldGeneration disk = new WorldGeneration(raw.integer("schemaVersion", -1), raw.string("serverId"),
            raw.string("generationId"), raw.optionalString("completedResetId"), raw.bool("used", null),
            raw.optionalString("runId"), raw.bool("ended", false));
        if (disk.schemaVersion != 2 || !serverId.equals(disk.serverId)
            || (disk.completedResetId != null && !disk.completedResetId.equals(disk.generationId))
            || (disk.ended && !disk.used) || (world != null && !world.equals(disk))) {
            throw new IOException("Invalid or changed world-generation.json");
        }
        world = disk;
    }

    private void commit(WorldGeneration next) throws IOException {
        if (!next.equals(world)) {
            atomicWrite(identity, GSON.toJson(next));
            world = next;
        }
    }

    public synchronized String generationId() {
        try {
            if (world == null) checkIdentity();
            return world.generationId;
        } catch (IOException e) {
            throw new IllegalStateException("Could not identify the death's world generation", e);
        }
    }

    public synchronized void markWorldUsed() {
        useRequested = true;
        checkpoint();
    }

    /** Persist before removing the last matching local death, even if ENDED hasn't arrived yet. */
    public synchronized void markWorldEnded() {
        useRequested = endRequested = true;
        checkpoint();
    }

    private void checkpoint() {
        try {
            checkIdentity();
            persistLatches();
        } catch (IOException e) {
            throw new IllegalStateException("Could not persist world use or death", e);
        }
    }

    private void persistLatches() throws IOException {
        commit(new WorldGeneration(2, serverId, world.generationId, world.completedResetId,
            world.used || useRequested, world.runId, world.ended || endRequested));
    }

    public synchronized void trackPendingDeath(BooleanSupplier pendingDeath) {
        this.pendingDeath = pendingDeath;
    }

    private Assignment observe() throws IOException {
        checkIdentity();
        // Persist use even when a missing or invalid assignment or journal blocks the joiner.
        persistLatches();
        try {
            if (pendingDeath.getAsBoolean() && !world.ended) {
                useRequested = endRequested = true;
                persistLatches();
            }
        } catch (IllegalStateException error) {
            throw new IOException("Could not verify the current world's death journal", error);
        }
        Path path = directory.resolve("modifier.json");
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!world.used && world.runId != null) throw new IOException("Missing assigned run");
            return null;
        }
        Assignment assignment = Assignment.read(path);
        if (!world.generationId.equals(assignment.generationId())) {
            // The executor leaves the previous generation's assignment behind after a reset.
            if (!world.used && world.runId == null) return null;
            throw new IOException("Assignment generation disagrees with world");
        }
        if (world.runId != null && !world.runId.equals(assignment.runId())) {
            throw new IOException("Assignment run disagrees with world");
        }
        if (!"none".equals(assignment.modifier()) && !installedModifiers.contains(assignment.modifier()))
            throw new IOException("Assigned modifier unavailable");
        Path pin = directory.resolve("admitted-modifier.json");
        if (!Files.notExists(pin, LinkOption.NOFOLLOW_LINKS)) {
            Metadata admitted = Metadata.read(pin);
            if (world.generationId.equals(admitted.string("generationId"))
                && (!assignment.runId().equals(admitted.string("runId"))
                    || !assignment.modifier().equals(admitted.string("modifier"))))
                throw new IOException("Assignment disagrees with admitted run");
        }
        boolean retiring = assignment.state() == RETIRED;
        if (retiring && world.runId == null) {
            throw new IOException("Retirement cannot establish its own run identity");
        }
        boolean ended = world.ended || assignment.state() == ENDED || retiring;
        commit(new WorldGeneration(2, serverId, world.generationId, world.completedResetId,
            world.used || ended, assignment.runId(), ended));
        if (ended && (assignment.state() == ACTIVE || assignment.state() == HOLD)) return null;
        return assignment;
    }

    /** Null means no permission to play or act on a countdown frame. */
    public synchronized Assignment assignment(boolean joining, boolean localDeath) {
        useRequested |= joining || localDeath;
        endRequested |= localDeath;
        try {
            Assignment assignment = observe();
            return resetPending() ? null : assignment;
        } catch (IOException e) {
            unavailable(e);
            return null;
        }
    }

    private boolean resetPending() {
        return !Files.notExists(directory.resolve("reset.request.json"), LinkOption.NOFOLLOW_LINKS);
    }

    private String observedRequest(String retired) {
        if (retired == null) return null;
        try {
            Metadata request = Metadata.read(directory.resolve("reset.request.json"));
            if (request.integer("schemaVersion", 0) == 2 && serverId.equals(request.string("serverId"))
                && bootId.equals(request.string("previousBootId"))
                && retired.equals(request.string("previousRunId"))
                && world.generationId.equals(request.string("previousGenerationId"))) {
                return request.string("requestId");
            }
        } catch (IOException ignored) {
            // Keep reporting actual occupancy. Incomplete proof cannot authorize a stop or wipe.
        }
        return null;
    }

    /** Capture the player count inside the publication lock, never before queuing a write. */
    public synchronized void write(IntSupplier onlinePlayers) {
        int count = onlinePlayers.getAsInt();
        useRequested |= count > 0;
        try {
            Assignment assignment = observe();
            String state = resetPending() ? "resetting" : world.used ? "live" : "ready";
            String retired = count == 0 && assignment != null && assignment.state() == RETIRED ? world.runId : null;
            Status body = new Status(2, serverId, state, count, Instant.now().toString(),
                bootId, world.generationId, world.completedResetId, world.used, retired,
                "resetting".equals(state) ? observedRequest(retired) : null, installedModifiers,
                dev.linkedhardcore.fabric.net.Protocol.PROTOCOL_VERSION);
            atomicWrite(directory.resolve("status.json"), GSON.toJson(body));
            warned = false;
        } catch (IOException e) {
            unavailable(e);
        }
    }

    private void unavailable(IOException failure) {
        // A recently published ready/retired heartbeat could still be fresh for several seconds.
        try {
            Path status = directory.resolve("status.json");
            if (Files.isRegularFile(status)) Files.deleteIfExists(status);
        } catch (IOException error) {
            failure.addSuppressed(error);
        }
        if (!warned) LOGGER.warn("[linkedhardcore] Backend unavailable until metadata is valid: {}", failure.toString());
        warned = true;
    }

    private static void atomicWrite(Path path, String json) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), path.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, json);
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private record WorldGeneration(int schemaVersion, String serverId, String generationId,
                                   String completedResetId, boolean used, String runId, boolean ended) { }
    private record Status(int schemaVersion, String serverId, String state, int playerCount, String updatedAt,
                          String bootId, String generationId, String completedResetId, boolean worldUsed,
                          String retiredRunId, String resettingRequestId, java.util.Set<String> installedModifiers,
                          int protocolVersion) { }
}
