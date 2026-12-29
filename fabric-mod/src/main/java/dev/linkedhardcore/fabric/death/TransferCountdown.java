package dev.linkedhardcore.fabric.death;

import dev.linkedhardcore.fabric.config.ModConfig;
import dev.linkedhardcore.fabric.status.Assignment;
import dev.linkedhardcore.fabric.status.StatusFileWriter;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

import static dev.linkedhardcore.fabric.status.Assignment.State.ACTIVE;
import static dev.linkedhardcore.fabric.status.Assignment.State.ENDED;

/** Admission, spectator protection and the scoped transfer countdown all run on the server thread. */
public final class TransferCountdown {
    private static final Component WAITING_TEXT = Component.literal("§eWaiting for available server...");
    private final ModConfig config;
    private final TransferReadyNotifier notifier;
    private final StatusFileWriter status;
    private final LongSupplier clock;
    private MinecraftServer server;
    private boolean active;
    private boolean localDeath;
    private boolean waiting;
    private UUID token;
    private long deadline;
    private long nextReady;
    private long nextBar;
    private long nextCheck;

    public TransferCountdown(ModConfig config, TransferReadyNotifier notifier, StatusFileWriter status) {
        this(config, notifier, status, System::currentTimeMillis);
    }

    public TransferCountdown(ModConfig config, TransferReadyNotifier notifier, StatusFileWriter status, LongSupplier clock) {
        this.config = config;
        this.notifier = notifier;
        this.status = status;
        status.trackPendingDeath(notifier::hasPendingDeath);
        this.clock = clock;
    }

    public void serverStarted(MinecraftServer server) {
        this.server = server;
        refresh(false);
    }

    /** A protected spectator can still die (for example, /kill). Never count that as a new life. */
    public boolean acceptsDeath() {
        if (!active) return false;
        // A missing assignment cannot undo a death that occurred during admitted play.
        // Persist that intent for the already-bound generation and stay protected.
        Assignment latest = refresh(false);
        return latest == null || active;
    }

    /** Freeze living players in the death hook. Vanilla must finish dying before we request respawn. */
    public void recordDeath() {
        boolean first = !localDeath;
        localDeath = true;
        active = false;
        if (first && server != null) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.getHealth() > 0) protect(player);
            }
        }
    }

    /** The outbox is durable until the ACK. Persist the ended latch before that ACK can remove it. */
    public void checkpointDeath() {
        recordDeath();
        status.markWorldEnded();
    }

    private Assignment refresh(boolean joining) {
        nextCheck = clock.getAsLong() + 1000;
        Assignment assignment = status.assignment(joining, localDeath);
        boolean allow = assignment != null && assignment.state() == ACTIVE && !localDeath;
        if (allow && !active && server != null) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) release(player);
        }
        active = allow;
        if (assignment == null || assignment.state() != ENDED) {
            token = null;
            waiting = false;
        } else if (assignment.transferToken() == null) {
            token = null;
        } else {
            waiting = false;
            if (!assignment.transferToken().equals(token)) token = null;
        }
        return assignment;
    }

    /** A frame can act only on the proxy's current assignment, including the absence of a WAIT token. */
    public void waitForServer(MinecraftServer server) {
        if (waiting && clock.getAsLong() < nextCheck) return;
        Assignment assignment = refresh(false);
        if (assignment == null || assignment.state() != ENDED || assignment.transferToken() != null || waiting) return;
        waiting = true;
        spectateAll(server);
        showBar(server, WAITING_TEXT);
    }

    public void start(MinecraftServer server, UUID requested) {
        if (requested.equals(token) && clock.getAsLong() < nextCheck) return;
        Assignment assignment = refresh(false);
        if (assignment == null || assignment.state() != ENDED || !requested.equals(assignment.transferToken())
            || requested.equals(token)) return;
        token = requested;
        deadline = clock.getAsLong() + config.transferCountdownSeconds() * 1000L;
        nextReady = deadline;
        spectateAll(server);
        showBar(server, countdownText(config.transferCountdownSeconds()));
    }

    public void tick(MinecraftServer server) {
        long now = clock.getAsLong();
        boolean due = token != null && now >= nextReady;
        // Validate again at the send boundary even when the token changed between periodic reads.
        if (due || now >= nextCheck) refresh(false);
        if (active) return;
        spectateAll(server);
        if (token != null && now >= nextReady) {
            nextReady = now + 1000;
            // Re-read the live list after respawn. Vanilla or another mod can refuse a
            // game-mode change, in which case this reservation must wait and retry.
            if (server.getPlayerList().getPlayers().stream()
                .allMatch(player -> player.getHealth() > 0 && player.gameMode() == GameType.SPECTATOR)) {
                notifier.notifyTransferReady(server, token);
            }
        } else if (now >= nextBar) {
            if (waiting) showBar(server, WAITING_TEXT);
            else if (token != null && now < deadline) showBar(server, countdownText((int) ((deadline - now + 999) / 1000)));
        }
    }

    /** Persist first use and re-read both the assignment and the death journal before admitting anyone. */
    public void respawnOnJoin(ServerPlayer player) {
        refresh(true);
        if (active) release(player);
        else spectatePlayer(player);
    }

    public void afterRespawn(ServerPlayer replacement) {
        if (active) refresh(false);
        if (!active) protect(replacement);
    }

    private static void release(ServerPlayer player) {
        if (player.gameMode() == GameType.SPECTATOR) player.setGameMode(GameType.SURVIVAL);
    }

    private static void spectateAll(MinecraftServer server) {
        // The vanilla respawn handler replaces an entry in the live player list.
        for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
            spectatePlayer(player);
        }
    }

    static void spectatePlayer(ServerPlayer player) {
        if (player.getHealth() <= 0) {
            var connection = player.connection;
            connection.handleClientCommand(new ServerboundClientCommandPacket(
                ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
            player = connection.player;
        }
        protect(player);
    }

    private static void protect(ServerPlayer player) {
        if (player.gameMode() != GameType.SPECTATOR) player.setGameMode(GameType.SPECTATOR);
    }

    private static Component countdownText(int remaining) {
        return Component.literal("§cTransferring in §e" + remaining + "§c...");
    }

    private void showBar(MinecraftServer server, Component text) {
        nextBar = clock.getAsLong() + 1000;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            player.connection.send(new ClientboundSetActionBarTextPacket(text));
        }
    }
}
