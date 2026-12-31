package dev.linkedhardcore.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import dev.linkedhardcore.velocity.command.StatusCommand;
import dev.linkedhardcore.velocity.config.PluginConfig;
import dev.linkedhardcore.velocity.death.DeathCounterState;
import dev.linkedhardcore.velocity.death.DeathCounterStore;
import dev.linkedhardcore.velocity.model.ServerState;
import dev.linkedhardcore.velocity.model.ServerStatus;
import dev.linkedhardcore.velocity.net.Protocol;
import dev.linkedhardcore.velocity.net.ProxyMessageListener;
import dev.linkedhardcore.velocity.reset.FileResetSignaller;
import dev.linkedhardcore.velocity.reset.ResetSignaller;
import dev.linkedhardcore.velocity.routing.ServerLifecycleListener;
import dev.linkedhardcore.velocity.routing.TransferHandler;
import dev.linkedhardcore.velocity.timer.RunTimer;
import dev.linkedhardcore.velocity.timer.RunTimerState;
import dev.linkedhardcore.velocity.timer.RunTimerStore;
import dev.linkedhardcore.velocity.status.StatusPoller;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Velocity plugin for Linked Hardcore.
 *
 * <p>Tracks the lifecycle of the backend servers (which is live vs resetting),
 * routes transfer of the whole linked player pool, and polls each backend's
 * status file so transfers only happen once a server is ready.
 */
@Plugin(
    id = "linkedhardcore",
    name = "Linked Hardcore",
    version = BuildVersion.VERSION,
    description = "Linked life pool across multiple Fabric backends behind Velocity.",
    authors = {"linked-hardcore"}
)
public final class LinkedHardcorePlugin {

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;

    private Map<String, ServerStatus> servers;
    private TransferHandler transferHandler;
    private StatusPoller statusPoller;
    private DeathCounterStore deathCounterStore;
    private DeathCounterState deathCounters;
    private RunTimer runTimer;
    private volatile boolean routingInitialized;

    @Inject
    public LinkedHardcorePlugin(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        // Register the messaging channel so backend->proxy plugin messages fire our listener.
        proxy.getChannelRegistrar().register(Protocol.CHANNEL);

        PluginConfig config;
        try {
            config = PluginConfig.load(dataDirectory.resolve("config.json"), logger);
        } catch (IOException e) {
            logger.error("[linkedhardcore] Fatal: could not load plugin config. Plugin will not start routing.", e);
            return;
        }

        // A backend is not routable until its fresh status.json reports that it
        // is ready. This prevents a proxy restart from routing players to a
        // server that is offline or still resetting.
        Map<String, ServerStatus> serverStatuses = new LinkedHashMap<>();
        config.backendServers().keySet().forEach(name ->
            serverStatuses.put(name, new ServerStatus(name, ServerState.UNAVAILABLE)));
        this.servers = serverStatuses;

        this.deathCounters = new DeathCounterState();
        this.deathCounterStore = new DeathCounterStore(dataDirectory.resolve("death-counters.json"), logger);
        deathCounterStore.loadInto(deathCounters);

        RunTimerState runState = new RunTimerState();
        RunTimerStore runStore = new RunTimerStore(dataDirectory.resolve("run-timer.json"), logger);
        runStore.loadInto(runState);
        this.runTimer = new RunTimer(proxy, config, runState, runStore);

        ResetSignaller resetSignaller = new FileResetSignaller(config, logger);
        this.transferHandler = new TransferHandler(proxy, config, servers, resetSignaller, logger,
            deathCounters, deathCounterStore::save, runTimer::endRun, (java.util.function.Consumer<String>) runTimer::startNewRun, dataDirectory.resolve("current-world.json"));

        var restoredRun = runState.snapshot();
        transferHandler.recoverRunState(restoredRun.ended(), restoredRun.runId());

        proxy.getEventManager().register(this, new ProxyMessageListener(transferHandler, logger));
        proxy.getEventManager().register(this, new ServerLifecycleListener(transferHandler, deathCounters));
        proxy.getEventManager().register(this, runTimer);
        runTimer.start(this);

        registerCommand(config);

        // Poll each backend's status.json so transfers only fire once a server is ready.
        this.statusPoller = new StatusPoller(this, proxy, config, servers, transferHandler, logger);
        statusPoller.start();
        routingInitialized = true;

        logger.info("[linkedhardcore] Linked Hardcore initialized. Backends: {}", servers.keySet());
    }

    private void registerCommand(PluginConfig config) {
        CommandMeta meta = proxy.getCommandManager().metaBuilder("linkedhardcore")
            .aliases("lh")
            .plugin(this)
            .build();
        proxy.getCommandManager().register(meta, new StatusCommand(proxy, config, servers, deathCounters, transferHandler));
    }

    /** A missing/corrupt lifecycle must not fall through to Velocity's default old-world routing. */
    @Subscribe
    public void onServerPreConnect(ServerPreConnectEvent event) {
        if (!routingInitialized) event.setResult(ServerPreConnectEvent.ServerResult.denied());
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        routingInitialized = false;
        if (statusPoller != null) {
            statusPoller.stop();
        }
        if (runTimer != null) {
            runTimer.stop();
        }
        logger.info("[linkedhardcore] Shutting down.");
    }
}
