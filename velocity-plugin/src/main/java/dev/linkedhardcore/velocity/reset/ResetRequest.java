package dev.linkedhardcore.velocity.reset;

import java.time.Instant;
import java.util.UUID;

/** The same request is retained in reset.pending.json until its new world is acknowledged. */
public record ResetRequest(int schemaVersion, String serverId, String requestId, String requestedAt,
                           String previousGenerationId, String previousBootId, String completedRunId) {
    public static ResetRequest create(String serverId, String generationId, String bootId, String completedRunId) {
        return new ResetRequest(2, serverId, UUID.randomUUID().toString(), Instant.now().toString(), generationId, bootId, completedRunId);
    }

    public ResetRequest withPreviousBootId(String bootId) {
        return new ResetRequest(schemaVersion, serverId, requestId, requestedAt, previousGenerationId, bootId, completedRunId);
    }

    public boolean validFor(String id) {
        return completedRunId != null && !completedRunId.isBlank() && schemaVersion == 2 && id.equals(serverId) && requestId != null && !requestId.isBlank()
            && previousGenerationId != null && !previousGenerationId.isBlank()
            && previousBootId != null && !previousBootId.isBlank() && !requestId.equals(previousGenerationId);
    }
}
