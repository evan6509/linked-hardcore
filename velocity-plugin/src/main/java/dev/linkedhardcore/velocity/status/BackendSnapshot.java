package dev.linkedhardcore.velocity.status;

import com.google.gson.Gson;
import dev.linkedhardcore.common.CheckpointJson;
import com.google.gson.JsonObject;
import dev.linkedhardcore.velocity.config.PluginConfig;
import dev.linkedhardcore.velocity.reset.ResetRequest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;

/** A heartbeat is useful for routing only when it agrees with the durable world identity. */
public record BackendSnapshot(int schemaVersion, String serverId, String state, Integer playerCount,
                              String updatedAt, String bootId, String generationId,
                              String completedResetId, Boolean worldUsed, String retiredRunId,
                              Boolean resetSupported, String worldRunId, java.util.Set<String> installedModifiers,
                              int protocolVersion) {
    private static final Gson GSON = new Gson();

    public static BackendSnapshot read(PluginConfig.BackendServer backend, int staleSeconds) {
        return read(backend, staleSeconds, true);
    }

    /** Multiple arrivals can straddle the first player's durable use latch and its heartbeat. */
    public static BackendSnapshot readContinuation(PluginConfig.BackendServer backend, int staleSeconds) {
        return read(backend, staleSeconds, false);
    }

    /** Only for correlating death reports and checking generation replacement, never admission. */
    public static BackendSnapshot readIdentity(PluginConfig.BackendServer backend) {
        return read(backend, null, false);
    }

    private static BackendSnapshot read(PluginConfig.BackendServer backend, Integer staleSeconds, boolean requireUseAgreement) {
        try {
            Path path = Path.of(backend.statusFile());
            JsonObject status = CheckpointJson.object(path);
            JsonObject durable = CheckpointJson.object(path.resolveSibling("world-generation.json"));
            if (!status.getAsJsonPrimitive("protocolVersion").isNumber()
                || !Integer.toString(dev.linkedhardcore.velocity.net.Protocol.PROTOCOL_VERSION)
                    .equals(status.get("protocolVersion").getAsString())) return null;
            if (status.has("installedModifiers")) {
                for (var id : status.getAsJsonArray("installedModifiers")) {
                    if (!id.getAsJsonPrimitive().isString()
                        || !java.util.Set.of("manhunt", "deathswap", "sharedvitals").contains(id.getAsString())) return null;
                }
            }
            // Gson otherwise silently converts arbitrary Boolean strings into false.
            if (!status.getAsJsonPrimitive("worldUsed").isBoolean() || !durable.getAsJsonPrimitive("used").isBoolean()
                || !status.getAsJsonPrimitive("playerCount").isNumber()
                || (status.has("resetSupported") && !status.getAsJsonPrimitive("resetSupported").isBoolean())
                || !status.getAsJsonPrimitive("generationId").isString() || !durable.getAsJsonPrimitive("generationId").isString()
                || !status.getAsJsonPrimitive("bootId").isString()) return null;
            for (JsonObject record : new JsonObject[] {status, durable}) {
                if (!record.getAsJsonPrimitive("schemaVersion").isNumber()
                    || !record.getAsJsonPrimitive("serverId").isString()) return null;
                for (String key : new String[] {"runId", "completedResetId", "retiredRunId"}) {
                    if (record.has(key) && (!record.getAsJsonPrimitive(key).isString()
                        || record.get(key).getAsString().isBlank())) return null;
                }
            }
            if (durable.has("ended") && (!durable.getAsJsonPrimitive("ended").isBoolean()
                || (durable.get("ended").getAsBoolean() && !durable.get("used").getAsBoolean()))) return null;
            // Only the durable backend latch is proof that the world has observed an assignment.
            status.add("worldRunId", durable.get("runId"));
            BackendSnapshot snapshot = GSON.fromJson(status, BackendSnapshot.class);
            WorldGeneration world = GSON.fromJson(durable, WorldGeneration.class);
            if (snapshot.schemaVersion != 2 || world.schemaVersion != 2
                || !backend.serverId().equals(snapshot.serverId) || !backend.serverId().equals(world.serverId)
                || snapshot.playerCount < 0 || (snapshot.playerCount > 0 && !snapshot.worldUsed)
                || ("ready".equals(snapshot.state) && snapshot.worldUsed)
                || ("live".equals(snapshot.state) && !snapshot.worldUsed)
                || snapshot.bootId.isBlank() || snapshot.generationId.isBlank()
                || !snapshot.generationId.equals(world.generationId)
                || !Objects.equals(snapshot.completedResetId, world.completedResetId)
                || (world.completedResetId != null && !world.generationId.equals(world.completedResetId))
                || (requireUseAgreement && !snapshot.worldUsed.equals(world.used))
                || !("ready".equals(snapshot.state) || "live".equals(snapshot.state) || "resetting".equals(snapshot.state))
                || (snapshot.retiredRunId != null && (!world.used || !world.ended || snapshot.playerCount != 0
                    || !snapshot.retiredRunId.equals(world.runId)))) return null;
            if (staleSeconds != null) {
                Instant now = Instant.now();
                Instant oldest = now.minusSeconds(staleSeconds);
                Instant published = Instant.parse(snapshot.updatedAt);
                if (Files.getLastModifiedTime(path).toInstant().isBefore(oldest)
                    || published.isBefore(oldest) || published.isAfter(now.plusSeconds(5))) return null;
            }
            return snapshot;
        } catch (Exception ignored) {
            return null; // Missing, partial or malformed evidence is never proof of readiness.
        }
    }

    public boolean prepared() {
        return "ready".equals(state) && playerCount == 0 && Boolean.FALSE.equals(worldUsed);
    }

    public boolean confirmsRetirement(String generation, String runId) {
        return !Boolean.FALSE.equals(resetSupported) && playerCount == 0 && worldUsed
            && generationId.equals(generation) && runId != null && runId.equals(retiredRunId);
    }

    public boolean completes(ResetRequest request) {
        return prepared() && generationId.equals(request.requestId())
            && generationId.equals(completedResetId)
            && !generationId.equals(request.previousGenerationId())
            && !bootId.equals(request.previousBootId());
    }

    private record WorldGeneration(int schemaVersion, String serverId, String generationId,
                                   String completedResetId, Boolean used, String runId, boolean ended) { }
}
