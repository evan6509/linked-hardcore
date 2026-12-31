package dev.linkedhardcore.fabric;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;

/** The proxy publishes one assignment before routing a login to this generation. */
final class ModifierSelector {
    private static final Gson GSON = new Gson();
    private final Path file;
    private final String generation;
    private final Set<String> installed;
    private volatile String active;

    private Assignment pinned;
    record Assignment(String generationId, String runId, String modifier) { }

    ModifierSelector(Path file, String generation, Predicate<String> loaded) {
        this.file = file;
        this.generation = generation;
        Set<String> ids = new LinkedHashSet<>();
        if (loaded.test("manhunt")) ids.add("manhunt");
        if (loaded.test("shared_vitals")) ids.add("sharedvitals");
        if (loaded.test("deathswap")) ids.add("deathswap");
        installed = Set.copyOf(ids);
        refresh();
        Path pin = file.resolveSibling("admitted-modifier.json");
        if (!Files.notExists(pin)) {
            try {
                var raw = GSON.fromJson(Files.readString(pin), com.google.gson.JsonObject.class);
                var saved = GSON.fromJson(raw, Assignment.class);
                if (saved == null || !GSON.toJsonTree(saved).equals(raw) || saved.generationId == null
                        || saved.runId == null || saved.runId.isBlank() || saved.modifier == null)
                    throw new IOException("Invalid assignment pin");
                if (generation.equals(saved.generationId)) {
                    pinned = saved;
                    active = saved.modifier;
                }
            } catch (IOException | com.google.gson.JsonParseException e) {
                throw new IllegalStateException("Cannot recover " + pin, e);
            }
        }
    }

    Set<String> installed() { return installed; }

    boolean active(String id) {
        return !"none".equals(active) && active.equals(id);
    }

    synchronized void admit() {
        try {
            var raw = GSON.fromJson(Files.readString(file), com.google.gson.JsonObject.class);
            Assignment assignment = GSON.fromJson(raw, Assignment.class);
            if (assignment == null || !GSON.toJsonTree(assignment).equals(raw)
                    || !generation.equals(assignment.generationId) || assignment.runId == null || assignment.runId.isBlank()
                    || assignment.modifier == null || (!"none".equals(assignment.modifier) && !installed.contains(assignment.modifier))
                    || (pinned != null && !pinned.equals(assignment))) {
                throw new IOException("Missing, stale or changed assignment");
            }
            if (pinned == null) {
                Path pin = file.resolveSibling("admitted-modifier.json");
                Path tmp = Files.createTempFile(pin.getParent(), "admission-", ".tmp");
                try {
                    Files.writeString(tmp, GSON.toJson(assignment));
                    Files.move(tmp, pin, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                pinned = assignment;
            }
            active = assignment.modifier;
        } catch (IOException | com.google.gson.JsonParseException error) {
            throw new IllegalStateException("Cannot admit player with " + file, error);
        }
    }

    void refresh() {
        String selected = installed.size() == 1 ? installed.iterator().next() : "none";
        try {
            if (!Files.notExists(file)) {
                Assignment assignment = GSON.fromJson(Files.readString(file), Assignment.class);
                if (assignment == null) throw new IOException("Missing modifier selection");
                if (assignment.generationId == null || generation.equals(assignment.generationId)) {
                    selected = assignment.modifier;
                    if (selected == null || (!"none".equals(selected) && !installed.contains(selected))) {
                        throw new IOException("Invalid or unavailable modifier " + selected);
                    }
                }
            }
            active = selected;
        } catch (IOException | com.google.gson.JsonParseException error) {
            throw new IllegalStateException("Cannot load " + file, error);
        }
    }
}
