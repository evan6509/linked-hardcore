package dev.linkedhardcore.fabric.status;

import dev.linkedhardcore.fabric.config.Metadata;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** A proxy assignment is authoritative only for its exact world and previously observed run. */
public record Assignment(String generationId, String runId, String modifier, State state, UUID transferToken) {
    public enum State { ACTIVE, HOLD, ENDED, RETIRED }

    public static Assignment read(Path file) throws IOException {
        Metadata raw = Metadata.read(file);
        if (raw.integer("protocolVersion", -1) != dev.linkedhardcore.fabric.net.Protocol.PROTOCOL_VERSION)
            throw new IOException("Incompatible Velocity assignment. Upgrade proxy and backends together");
        try {
            State state = State.valueOf(raw.string("state"));
            String text = raw.optionalString("transferToken");
            UUID token = text == null ? null : UUID.fromString(text);
            if (token != null && (state != State.ENDED || !token.toString().equalsIgnoreCase(text))) {
                throw new IOException("Unexpected or malformed transfer token");
            }
            return new Assignment(raw.string("generationId"), raw.string("runId"), raw.string("modifier"), state, token);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid assignment state or transfer token", e);
        }
    }
}
