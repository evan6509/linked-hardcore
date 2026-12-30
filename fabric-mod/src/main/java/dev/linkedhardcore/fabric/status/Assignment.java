package dev.linkedhardcore.fabric.status;

import dev.linkedhardcore.fabric.config.Metadata;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** A proxy assignment is authoritative only for its exact world and previously observed run. */
public record Assignment(String generationId, String runId, State state, UUID transferToken) {
    public enum State { ACTIVE, HOLD, ENDED, RETIRED }

    static Assignment read(Path file) throws IOException {
        Metadata raw = Metadata.read(file);
        if (!"none".equals(raw.string("modifier"))) throw new IOException("Unsupported modifier");
        try {
            State state = State.valueOf(raw.string("state"));
            String text = raw.optionalString("transferToken");
            UUID token = text == null ? null : UUID.fromString(text);
            if (token != null && (state != State.ENDED || !token.toString().equalsIgnoreCase(text))) {
                throw new IOException("Unexpected or malformed transfer token");
            }
            return new Assignment(raw.string("generationId"), raw.string("runId"), state, token);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid assignment state or transfer token", e);
        }
    }
}
