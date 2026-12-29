package dev.linkedhardcore.fabric.death;

import net.minecraft.server.MinecraftServer;

import java.util.UUID;

/** The durable death queue and scoped countdown transport for the current backend. */
public interface TransferReadyNotifier {
    boolean hasPendingDeath();
    void notifyTransferReady(MinecraftServer server, UUID token);
}
