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
    private DeathOutbox.Terminal terminal;
    // AFTER_DEATH is irreversible, unlike a companion asking to prepare a completion.
    private DeathOutbox.Death observedDeath;
    private long retryWriteAt;
    private Long lastSent;
    private UUID countdownToken;
    private boolean countdownFinished;
    private volatile TransferCountdown transferCountdown;

    public ProxyMessenger(ModConfig config, Supplier<String> generationId) {
        this(config, generationId, System::currentTimeMillis, ModConfig.CONFIG_DIR.resolve("death-outbox.json"));
    }

    ProxyMessenger(ModConfig config, Supplier<String> generationId, LongSupplier clock) {
        this(config, generationId, clock, ModConfig.CONFIG_DIR.resolve("death-outbox.json"));
    }

    public ProxyMessenger(ModConfig config, Supplier<String> generationId, LongSupplier clock, Path outboxFile) {
        this.config = config;
        this.generationId = generationId;
        this.clock = clock;
        var legacy = new RunCompletionStore(outboxFile.resolveSibling("run-completion.json"), config.serverId());
        this.outbox = new DeathOutbox(outboxFile, config.serverId());
        terminal = outbox.recover(generationId.get(), legacy.read());
    }

    /**
     * Wires the countdown back-reference (the countdown is constructed with this
     * messenger as its notifier). Called once during mod init.
     */
    public void setTransferCountdown(TransferCountdown transferCountdown) {
        this.transferCountdown = transferCountdown;
        if (terminal != null || observedDeath != null) transferCountdown.endLocally();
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
    public synchronized void sendPlayerDied(ServerPlayer player) {
        if (terminal == null && observedDeath == null) {
            observedDeath = new DeathOutbox.Death(player.getUUID(), generationId.get());
            if (transferCountdown != null) transferCountdown.endLocally();
            persistObservedDeath();
        }
        if (terminal == null) return; // A previous death is awaiting its write retry.
        DeathOutbox.Death death = terminal.event();
        if (terminal.victory() || terminal.acknowledged() || !death.playerUuid().equals(player.getUUID())) return;
        sendDeath(player, death);
        LOGGER.info("[linkedhardcore] PLAYER_DIED sent for {}", player.getName().getString());
    }

    private void persistObservedDeath() {
        retryWriteAt = clock.getAsLong() + 1000;
        terminal = outbox.end(observedDeath, false);
        observedDeath = null;
    }

    /** Companion API: commit the exact report before persisting its completion latch. No send. */
    public DeathOutbox.Death preparePlayerDeath(UUID player) {
        return end(player, false).event();
    }

    public String prepareRunCompletion(UUID player, String reason) {
        if (!"dragon_victory".equals(reason)) throw new IllegalArgumentException("Unknown completion reason");
        return end(player, true).event().generationId();
    }

    private synchronized DeathOutbox.Terminal end(UUID player, boolean victory) {
        if (observedDeath != null) throw new IllegalStateException("An observed death is awaiting persistence");
        // A failed companion proposal must leave both the game and its retry decision to the caller.
        if (terminal == null) terminal = outbox.end(new DeathOutbox.Death(player, generationId.get()), victory);
        if (transferCountdown != null) transferCountdown.endLocally();
        return terminal;
    }

    public String currentGenerationId() {
        return generationId.get();
    }

    private void sendDeath(ServerPlayer carrier, DeathOutbox.Death death) {
        lastSent = clock.getAsLong();
        ServerPlayNetworking.send(carrier, new LinkedHardcorePayload(
            Protocol.encodePlayerDied(death.playerUuid(), death.generationId())));
    }

    /**
     * Reports that the transfer countdown finished; the proxy may now transfer
     * everyone to the other backend.
     *
     * <p>Best-effort: requires at least one connected player to carry the frame.
     * Without a carrier, the proxy progresses offline handoffs through polling.
     */
    @Override
    public void notifyTransferReady(MinecraftServer server) {
        countdownFinished = true;
        byte[] frame = countdownToken == null ? Protocol.encodeTransferReady() : Protocol.encodeTransferReady(countdownToken);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            ServerPlayNetworking.send(player, new LinkedHardcorePayload(frame));
            LOGGER.info("[linkedhardcore] TRANSFER_READY sent");
            return;
        }
        LOGGER.warn("[linkedhardcore] No connected player to carry TRANSFER_READY; transfer will not happen");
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
    public synchronized void checkPendingAcks(MinecraftServer server) {
        if (observedDeath != null && clock.getAsLong() >= retryWriteAt) {
            try {
                persistObservedDeath();
                LOGGER.info("[linkedhardcore] Recovered death journal. Resuming delivery.");
            } catch (IllegalStateException unavailable) {
                return; // Already logged on the initial attempt. Keep the first death and retry.
            }
        }
        if (terminal == null || terminal.acknowledged()) return;
        long now = clock.getAsLong();
        if (lastSent != null && now - lastSent <= config.ackTimeoutSeconds() * 1000L) return;
        var players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) return;
        var event = terminal.event();
        if (terminal.victory()) {
            ServerPlayNetworking.send(players.getFirst(), new LinkedHardcorePayload(Protocol.encodeWorldEvent(
                Protocol.OP_DRAGON_VICTORY, event.playerUuid(), event.generationId())));
            lastSent = now;
        } else {
            sendDeath(players.stream().filter(p -> event.playerUuid().equals(p.getUUID()))
                .findFirst().orElse(players.getFirst()), event);
        }
    }

    synchronized void handleInbound(MinecraftServer server, byte[] data) {
        Protocol.Inbound msg = Protocol.decode(data);
        if (msg.isAck() || msg.opcode() == Protocol.OP_COMPLETION_ACK) {
            if (terminal != null && !terminal.acknowledged()
                    && terminal.victory() == (msg.opcode() == Protocol.OP_COMPLETION_ACK)
                    && terminal.event().equals(new DeathOutbox.Death(msg.playerUuid(), msg.generationId()))) {
                terminal = outbox.acknowledge(terminal);
            }
            return;
        }
        if (msg.opcode() == Protocol.OP_SCOPED_PREPARE) {
            if (!msg.playerUuid().equals(countdownToken)) {
                countdownToken = msg.playerUuid();
                countdownFinished = false;
                transferCountdown.start(server);
            } else if (countdownFinished) {
                notifyTransferReady(server);
            }
            return;
        }
        if (!config.sidebar() && (msg.isDeathCounters() || msg.isRunTimer())) return;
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
            countdownToken = null;
            transferCountdown.waitForServer(server);
            return;
        }
        LOGGER.warn("[linkedhardcore] Dropped unrecognized proxy message: opcode=0x{}", Integer.toHexString(msg.opcode()));
    }

}
