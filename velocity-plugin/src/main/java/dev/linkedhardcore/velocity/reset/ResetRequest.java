package dev.linkedhardcore.velocity.reset;

import java.time.Instant;
import java.util.UUID;

/** The same request is retained in reset.pending.json until its new world is acknowledged. */
public record ResetRequest(int schemaVersion, String serverId, String requestId, String requestedAt,
                           String previousGenerationId, String previousBootId, String previousRunId) {
    public static ResetRequest create(String serverId, String generationId, String bootId, String runId) {
        return new ResetRequest(2, serverId, UUID.randomUUID().toString(), Instant.now().toString(), generationId, bootId, runId);
    }

    public ResetRequest withPreviousBootId(String bootId) {
        return new ResetRequest(schemaVersion, serverId, requestId, requestedAt, previousGenerationId, bootId, previousRunId);
    }

    public boolean validFor(String id) {
        if (requestedAt == null || !requestedAt.endsWith("Z")) return false;
        try {
            if (Instant.parse(requestedAt).isAfter(Instant.now().plusSeconds(5))) return false;
        } catch (java.time.format.DateTimeParseException invalid) {
            return false;
        }
        return schemaVersion == 2 && id.equals(serverId) && requestId != null && !requestId.isBlank()
            && previousRunId != null && !previousRunId.isBlank()
            && previousGenerationId != null && !previousGenerationId.isBlank()
            && previousBootId != null && !previousBootId.isBlank() && !requestId.equals(previousGenerationId);
    }
}
