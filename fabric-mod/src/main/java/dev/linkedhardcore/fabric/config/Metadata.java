package dev.linkedhardcore.fabric.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Gson's default record adapters coerce strings into booleans and numbers into IDs. */
public final class Metadata {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final TypeToken<Map<String, JsonElement>> OBJECT = new TypeToken<>() {};
    private final Map<String, JsonElement> fields;

    private Metadata(Map<String, JsonElement> fields) {
        this.fields = fields;
    }

    public static Metadata read(Path file) throws IOException {
        try {
            String json = Files.readString(file);
            // Gson also accepts arrays of key-value pairs as maps. Require an actual object.
            if (!json.stripLeading().startsWith("{")) throw new IOException("Expected object in " + file);
            return new Metadata(JSON.fromJson(json, OBJECT));
        } catch (JsonParseException e) {
            throw new IOException("Malformed JSON in " + file, e);
        }
    }

    public String string(String key) throws IOException {
        JsonElement value = fields.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
            || value.getAsString().isBlank() || value.getAsString().length() > 32_767) {
            throw new IOException("Expected nonblank string for " + key);
        }
        return value.getAsString();
    }

    public String optionalString(String key) throws IOException {
        return fields.containsKey(key) ? string(key) : null;
    }

    public boolean bool(String key, Boolean fallback) throws IOException {
        JsonElement value = fields.get(key);
        if (value == null && fallback != null) return fallback;
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IOException("Expected boolean for " + key);
        }
        return value.getAsBoolean();
    }

    public int integer(String key, int fallback) throws IOException {
        JsonElement value = fields.get(key);
        if (value == null) return fallback;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                return Integer.parseInt(value.getAsString());
            } catch (NumberFormatException ignored) { }
        }
        throw new IOException("Expected integer for " + key);
    }
}
