package dev.linkedhardcore.fabric.net;

import dev.linkedhardcore.fabric.config.ModConfig;
import dev.linkedhardcore.fabric.death.DeathCounterDisplay;
import dev.linkedhardcore.fabric.death.TransferCountdown;
import dev.linkedhardcore.fabric.death.TransferReadyNotifier;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Handles all communication with the Velocity proxy over the
 * {@code linkedhardcore:main} channel.
 *
 * <p>Two responsibilities:
 * <ol>
 *   <li>Send PLAYER_DIED (death event), RESET_COMPLETE (after reset), and
 *       TRANSFER_READY (countdown finished) to the proxy.</li>
 *   <li>Receive PREPARE_TRANSFER (start the on-screen countdown) and ACK.</li>
 * </ol>
 *
 * <p><b>Reliability:</b> {@code ServerPlayNetworking#send} does NOT verify the
 * receiving side declared the channel — a misconfigured channel fails silently.
 * Every world-scoped death stays pending until its matching ACK. After
 * {@code ackTimeoutSeconds}, retry the same event over a current player connection.
 * This round-trip proves both directions:
 * mod-&gt;proxy (payload registered here, channel registered on the proxy) and
 * proxy-&gt;mod (receiver registered here, proxy send).
 */
public final class ProxyMessenger implements TransferReadyNotifier {

    private static final Logger LOGGER = LoggerFactory.getLogger("linkedhardcore");

    private final ModConfig config;
    private final Supplier<String> generationId;
    private final LongSupplier clock;
    private final DeathOutbox outbox;
    private record Attempt(ServerPlayer carrier, long sentAt) { }
    private final Map<DeathOutbox.Death, Attempt> lastSent = new HashMap<>();
    private int nextReload;
    private boolean journalUnavailable;
    private volatile TransferCountdown transferCountdown;

    public ProxyMessenger(ModConfig config, Supplier<String> generationId) {
        this(config, generationId, System::currentTimeMillis, ModConfig.configDirectory().resolve("death-outbox.json"));
    }

    ProxyMessenger(ModConfig config, Supplier<String> generationId, LongSupplier clock) {
        this(config, generationId, clock, ModConfig.configDirectory().resolve("death-outbox.json"));
    }

    public ProxyMessenger(ModConfig config, Supplier<String> generationId, LongSupplier clock, Path outboxFile) {
        this.config = config;
        this.generationId = generationId;
        this.clock = clock;
        this.outbox = new DeathOutbox(outboxFile, config.serverId());
    }

    /**
     * Wires the countdown back-reference (the countdown is constructed with this
     * messenger as its notifier). Called once during mod init.
     */
    public void setTransferCountdown(TransferCountdown transferCountdown) {
        this.transferCountdown = transferCountdown;
    }

    /** Registers payload types + the inbound receiver. Call once during mod init. */
    public void register() {
        // Outbound (mod -> proxy): PLAYER_DIED, RESET_COMPLETE, TRANSFER_READY.
        PayloadTypeRegistry.clientboundPlay().register(LinkedHardcorePayload.TYPE, LinkedHardcorePayload.STREAM_CODEC);
        // Inbound (proxy -> mod): PREPARE_TRANSFER, ACK.
        PayloadTypeRegistry.serverboundPlay().register(LinkedHardcorePayload.TYPE, LinkedHardcorePayload.STREAM_CODEC);

        ServerPlayNetworking.registerGlobalReceiver(LinkedHardcorePayload.TYPE, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = ((ServerLevel) player.level()).getServer();
            server.execute(() -> handleInbound(server, payload.data()));
        });
    }

    /**
     * Reports a player death to the proxy. The frame travels over the dead
     * player's own connection (which terminates at Velocity). We do NOT gate on
     * {@code canSend} — the vanilla client will never declare our channel, but
     * the proxy intercepts registered channels regardless. Instead, the pending
     * ACK entry is our failure detector.
     */
    public void sendPlayerDied(ServerPlayer player) {
        DeathOutbox.Death death = prepareIfPlaying(player.getUUID());
        if (death == null || lastSent.containsKey(death)) return;
        sendDeath(player, death);
    }

    /** Companion API: commit the exact report before persisting its completion latch. No send. */
    public DeathOutbox.Death preparePlayerDeath(UUID player) {
        DeathOutbox.Death death = prepareIfPlaying(player);
        if (death == null) throw new IllegalStateException("Cannot commit a new death outside active play");
        return death;
    }

    private DeathOutbox.Death prepareIfPlaying(UUID player) {
        if (transferCountdown != null && !transferCountdown.acceptsDeath()) {
            // The companion might have crashed after committing this exact intent but before
            // saving its own completion latch. Do not manufacture an intent while protected.
            outbox.refresh();
            DeathOutbox.Death existing = new DeathOutbox.Death(player, generationId.get());
            return outbox.current(existing.generationId()).contains(existing) ? existing : null;
        }
        try {
            return outbox.prepare(player, generationId.get());
        } finally {
            // Freeze the group even if the journal failed and the caller must abort completion.
            if (transferCountdown != null) transferCountdown.recordDeath();
        }
    }

    public String currentGenerationId() {
        return generationId.get();
    }

    private void sendDeath(ServerPlayer carrier, DeathOutbox.Death death) {
        lastSent.put(death, new Attempt(carrier, clock.getAsLong()));
        sendRetryable(carrier, Protocol.encodePlayerDied(death.playerUuid(), death.generationId()));
    }

    private static void sendRetryable(ServerPlayer carrier, byte[] frame) {
        try {
            ServerPlayNetworking.send(carrier, new LinkedHardcorePayload(frame));
        } catch (RuntimeException error) {
            // The selected connection can close between lookup and send. Neither the pending
            // death nor the reservation deadline depends on a successful first attempt.
            LOGGER.warn("[linkedhardcore] Could not send opcode {}. Will retry: {}", frame[0], error.toString());
        }
    }

    /**
     * Reports that the transfer countdown finished; the proxy may now transfer
     * everyone to the other backend.
     *
     * <p>Best-effort: requires at least one connected player to carry the frame.
     * Without a carrier, the proxy progresses offline handoffs through polling.
     */
    @Override
    public void notifyTransferReady(MinecraftServer server, UUID token) {
        var players = server.getPlayerList().getPlayers();
        if (!players.isEmpty()) sendRetryable(players.getFirst(), Protocol.encodeTransferReady(token));
    }

    /**
     * Reports that this server finished resetting and is ready again.
     *
     * <p>Best-effort: if no player is connected there is no live connection to
     * carry our channel to the proxy, so the message may not arrive. The proxy
     * ALSO polls {@code status.json}, so a missed RESET_COMPLETE is not fatal.
     */
    public void sendResetComplete(MinecraftServer server, String serverId) {
        byte[] frame = Protocol.encodeResetComplete(serverId);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            ServerPlayNetworking.send(player, new LinkedHardcorePayload(frame));
            LOGGER.info("[linkedhardcore] RESET_COMPLETE sent for server '{}'", serverId);
            return;
        }
        LOGGER.info("[linkedhardcore] No connected client to carry RESET_COMPLETE for '{}'; proxy will detect readiness via status.json", serverId);
    }

    /**
     * Retry expired deaths on a current connection. Respawn replaces the original
     * player entity, and another player can carry the event after a disconnect.
     */
    public void checkPendingAcks(MinecraftServer server) {
        if (--nextReload <= 0) {
            try {
                hasPendingDeath();
            } catch (IllegalStateException error) {
                return; // A validated replacement is required before retrying.
            }
        }
        if (journalUnavailable) return;
        var pending = outbox.current(generationId.get());
        if (!lastSent.isEmpty()) lastSent.keySet().retainAll(pending);
        if (pending.isEmpty()) return;
        if (transferCountdown != null) transferCountdown.recordDeath();
        var playerList = server.getPlayerList();
        var players = playerList.getPlayers();
        if (players.isEmpty()) {
            lastSent.clear();
            return;
        }
        long now = clock.getAsLong();
        long timeout = config.ackTimeoutSeconds() * 1000L;
        for (DeathOutbox.Death death : pending) {
            ServerPlayer carrier = playerList.getPlayer(death.playerUuid());
            if (carrier == null) carrier = players.getFirst();
            Attempt attempt = lastSent.get(death);
            if (attempt == null || attempt.carrier != carrier || now - attempt.sentAt >= timeout) {
                sendDeath(carrier, death);
            }
        }
    }

    @Override
    public boolean hasPendingDeath() {
        nextReload = 20;
        try {
            outbox.refresh();
            boolean pending = !outbox.current(generationId.get()).isEmpty();
            journalUnavailable = false;
            return pending;
        } catch (IllegalStateException error) {
            if (!journalUnavailable) LOGGER.error("[linkedhardcore] Cannot verify pending deaths", error);
            journalUnavailable = true;
            throw error;
        }
    }

    void handleInbound(MinecraftServer server, byte[] data) {
        Protocol.Inbound msg = Protocol.decode(data);
        if (msg.isAck() && msg.playerUuid() != null) {
            // A legacy ACK or an ACK for a retired world cannot clear an event.
            try {
                if (!generationId.get().equals(msg.generationId())) return;
                DeathOutbox.Death event = new DeathOutbox.Death(msg.playerUuid(), msg.generationId());
                if (!hasPendingDeath() || !outbox.current(msg.generationId()).contains(event)) return;
                if (transferCountdown != null) transferCountdown.checkpointDeath();
                if (outbox.acknowledge(msg.playerUuid(), msg.generationId())) {
                    lastSent.remove(event);
                    LOGGER.info("[linkedhardcore] Durable ACK received for {} in {}", msg.playerUuid(), msg.generationId());
                }
            } catch (IllegalStateException error) {
                LOGGER.warn("[linkedhardcore] Retaining death until its ACK can be committed", error);
            }
            return;
        }
        if (msg.isDeathCounters()) {
            DeathCounterDisplay.apply(server, msg.deathCounters());
            LOGGER.debug("[linkedhardcore] Updated death counter display with {} record(s)", msg.deathCounters().size());
            return;
        }
        if (msg.isRunTimer()) {
            DeathCounterDisplay.applyRunTimer(server, msg.runTimer());
            return;
        }
        if (msg.isWaitForServer()) {
            if (transferCountdown != null) transferCountdown.waitForServer(server);
            return;
        }
        if (msg.isPrepareTransfer()) {
            if (transferCountdown != null) transferCountdown.start(server, msg.playerUuid());
            return;
        }
        LOGGER.warn("[linkedhardcore] Dropped unrecognized proxy message: opcode=0x{}", Integer.toHexString(msg.opcode()));
    }

}
