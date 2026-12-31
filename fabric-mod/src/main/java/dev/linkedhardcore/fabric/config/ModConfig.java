package dev.linkedhardcore.fabric.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Mod-side configuration, loaded from {@code config/linkedhardcore/config.json}.
 *
 * <p>All players form a single linked life pool — there are no groups. When any
 * player dies, the whole server's population is spectated, counted down, and
 * transferred by the proxy.
 *
 * <p>Example:
 * <pre>{@code
 * {
 *   "serverId": "a",
 *   "ackTimeoutSeconds": 10,
 *   "transferCountdownSeconds": 5
 * }
 * }</pre>
 */
public final class ModConfig {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static Path configDirectory() {
        return FabricLoader.getInstance().getConfigDir().resolve("linkedhardcore");
    }

    private final String serverId;
    private boolean sidebar = true;

    public boolean sidebar() { return sidebar; }
    private final int ackTimeoutSeconds;
    private final int transferCountdownSeconds;

    public ModConfig(String serverId, int ackTimeoutSeconds, int transferCountdownSeconds) {
        requireServerId(serverId);
        if (ackTimeoutSeconds <= 0 || transferCountdownSeconds < 0) {
            throw new IllegalArgumentException("ackTimeoutSeconds must be positive and transferCountdownSeconds nonnegative");
        }
        this.serverId = serverId;
        this.ackTimeoutSeconds = ackTimeoutSeconds;
        this.transferCountdownSeconds = transferCountdownSeconds;
    }

    public String serverId() {
        return serverId;
    }

    public int ackTimeoutSeconds() {
        return ackTimeoutSeconds;
    }

    /** Seconds the on-screen "transferring" countdown runs before the proxy moves the group. */
    public int transferCountdownSeconds() {
        return transferCountdownSeconds;
    }

    public static void requireServerId(String id) {
        if (id == null || id.isBlank() || !id.equals(id.strip()) || "change-me".equalsIgnoreCase(id)) {
            throw new IllegalArgumentException("Set serverId to this backend's real ID before starting Linked Hardcore");
        }
    }

    public static ModConfig load() {
        return load(configDirectory().resolve("config.json"));
    }

    /** Generate a template, but never start play or stamp a world with a placeholder ID. */
    static ModConfig load(Path file) {
        try {
            if (Files.notExists(file)) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, GSON.toJson(new JsonConfig("change-me", 10, 5, true)), StandardOpenOption.CREATE_NEW);
            }
            Metadata raw = Metadata.read(file);
            ModConfig config = new ModConfig(raw.string("serverId"), raw.integer("ackTimeoutSeconds", 10),
                raw.integer("transferCountdownSeconds", 5));
            config.sidebar = raw.bool("sidebar", true);
            return config;
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("Invalid mod config " + file + ": " + e.getMessage(), e);
        }
    }

    private record JsonConfig(String serverId, Integer ackTimeoutSeconds, Integer transferCountdownSeconds, boolean sidebar) {
    }
}
