package dev.linkedhardcore.velocity.routing;

import com.google.gson.Gson;
import dev.linkedhardcore.common.CheckpointJson;
import dev.linkedhardcore.velocity.net.Protocol;
import dev.linkedhardcore.velocity.reset.FileResetSignaller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

/** The shared, generation-bound play gate. A missed plugin message cannot open a held world. */
record RunAssignment(String generationId, String runId, String modifier, State state, UUID transferToken, int protocolVersion) {
    enum State { ACTIVE, HOLD, ENDED, RETIRED }
    private static final Gson JSON = new Gson();

    static final java.util.Set<String> MODIFIERS = java.util.Set.of("none", "manhunt", "sharedvitals", "deathswap");

    RunAssignment(String generationId, String runId, String modifier, State state, UUID token) {
        this(generationId, runId, modifier, state, token, Protocol.PROTOCOL_VERSION);
    }

    static RunAssignment read(Path file) {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            RunAssignment assignment = CheckpointJson.exact(file, RunAssignment.class);
            if (assignment == null || assignment.generationId == null || assignment.generationId.isBlank()
                || assignment.runId == null || assignment.runId.isBlank() || assignment.modifier == null
                || !MODIFIERS.contains(assignment.modifier) || assignment.protocolVersion != Protocol.PROTOCOL_VERSION
                || assignment.state == null || (assignment.state != State.ENDED && assignment.transferToken != null)) {
                throw new IOException("Invalid run assignment");
            }
            return assignment;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read run assignment " + file, e);
        }
    }

    void publish(Path file) {
        RunAssignment previous = read(file);
        if (equals(previous)) return;
        if (previous != null && generationId.equals(previous.generationId)) {
            if (!runId.equals(previous.runId) || !modifier.equals(previous.modifier) || previous.state == State.RETIRED
                || (previous.state == State.ENDED && state != State.ENDED && state != State.RETIRED)
                || (previous.state == State.ACTIVE && state == State.HOLD)) {
                throw new IllegalStateException("Conflicting run assignment for " + file);
            }
        }
        try {
            FileResetSignaller.writeAtomic(file, JSON.toJson(this));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot publish run assignment " + file, e);
        }
    }
}
