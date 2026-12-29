package dev.linkedhardcore.common;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Never let a last-wins key, coercion, or dropped field change the meaning of recovery evidence. */
public final class CheckpointJson {
    private static final Gson JSON = new Gson();

    private CheckpointJson() { }

    public static JsonObject object(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing checkpoint " + file);
        try (JsonReader input = new JsonReader(Files.newBufferedReader(file))) {
            input.setStrictness(Strictness.STRICT);
            JsonElement value = read(input, 0);
            if (input.peek() != JsonToken.END_DOCUMENT || !value.isJsonObject()) throw new IOException("Expected one object");
            return value.getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("Invalid checkpoint " + file, e);
        }
    }

    public static <T> T exact(Path file, Class<T> type) throws IOException {
        return exact(object(file), type);
    }

    public static <T> T exact(JsonObject json, Class<T> type) throws IOException {
        try {
            T value = JSON.fromJson(json, type);
            if (!json.equals(JSON.toJsonTree(value))) throw new IOException("Unexpected fields or types in " + type);
            return value;
        } catch (RuntimeException e) {
            throw new IOException("Malformed " + type, e);
        }
    }

    private static JsonElement read(JsonReader input, int depth) throws IOException {
        if (depth > 16) throw new IOException("Excessive checkpoint nesting");
        if (input.peek() == JsonToken.BEGIN_OBJECT) {
            JsonObject object = new JsonObject();
            input.beginObject();
            while (input.hasNext()) {
                String key = input.nextName();
                if (object.has(key)) throw new IOException("Duplicate checkpoint field " + key);
                object.add(key, read(input, depth + 1));
            }
            input.endObject();
            return object;
        }
        if (input.peek() == JsonToken.BEGIN_ARRAY) {
            JsonArray array = new JsonArray();
            input.beginArray();
            while (input.hasNext()) array.add(read(input, depth + 1));
            input.endArray();
            return array;
        }
        if (input.peek() == JsonToken.NUMBER) {
            // Every numeric checkpoint field is a bounded integer. Tree adapters otherwise
            // truncate fractional numbers and wrap values larger than Integer.MAX_VALUE.
            return new com.google.gson.JsonPrimitive(Integer.parseInt(input.nextString()));
        }
        return JsonParser.parseReader(input);
    }
}
