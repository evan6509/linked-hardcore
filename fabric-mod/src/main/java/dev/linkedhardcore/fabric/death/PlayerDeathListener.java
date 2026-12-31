package dev.linkedhardcore.fabric.death;

import dev.linkedhardcore.fabric.LinkedHardcoreMod;
import dev.linkedhardcore.fabric.net.ProxyMessenger;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.minecraft.server.level.ServerPlayer;

/** Manhunt owns runner eligibility through preparePlayerDeath. Other modes report every death. */
public final class PlayerDeathListener {
    private final ProxyMessenger messenger;

    public PlayerDeathListener(ProxyMessenger messenger) {
        this.messenger = messenger;
    }

    public void register() {
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            if (!(entity instanceof ServerPlayer player)) {
                return; // only players participate in the linked life pool
            }
            // Only the Manhunt companion knows the runner. It calls preparePlayerDeath
            // for that role, regardless of which AFTER_DEATH listener executes first.
            afterDeath(player, LinkedHardcoreMod.isModifierActive("manhunt"));
        });
    }

    void afterDeath(ServerPlayer player, boolean manhunt) {
        if (manhunt) return;
        try {
            messenger.sendPlayerDied(player);
        } catch (IllegalStateException failure) {
            // Keep ticking so survivors are spectated and the original report can retry.
            org.slf4j.LoggerFactory.getLogger("linkedhardcore").error(
                "Death report failed. Play remains closed. Repair storage before restarting.", failure);
        }
    }

}
