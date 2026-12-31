package dev.linkedhardcore.server;

import org.bukkit.GameMode;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

import static dev.linkedhardcore.server.Journal.Phase.*;

/** Serialize decisions and disk commits. Bukkit calls run outside the lock on the player's owner. */
final class Game {
    static final String LOCKED = "Linked Hardcore is locked. Check the server log.";
    private static final class Session {
        final UUID id;
        final Player player;
        final AtomicBoolean queued = new AtomicBoolean();
        boolean spectator;
        String lastMessage = "";
        boolean arrival = true;

        Session(UUID id, Player player) {
            this.id = id;
            this.player = player;
        }
    }

    private final Platform platform;
    private final Journal journal;
    private final int countdownTicks;
    private final Map<UUID, Session> online = new HashMap<>();
    private long revision;
    private long tick;
    private long nextDeath;
    private long nextReady;
    private UUID token;
    private long deadline;
    private Wire.Timer timer;
    private Map<UUID, Integer> totals = Map.of();
    private boolean changed = true;
    private boolean locked;
    private boolean closed;

    Game(Platform platform, Journal journal, int seconds) {
        this.platform = platform;
        this.journal = journal;
        countdownTicks = seconds * 20;
    }

    private synchronized void lock(Exception failure) {
        if (locked) return;
        locked = true;
        changed = true;
        platform.plugin.getLogger().log(Level.SEVERE, LOCKED, failure);
    }

    synchronized boolean locked() { return locked; }
    synchronized boolean ended() { return locked || journal.run().ended(); }
    synchronized void close() { closed = true; online.clear(); }

    void join(UUID id, Player player) {
        var session = new Session(id, player);
        synchronized (this) {
            if (closed) return;
            online.put(id, session);
            changed = true;
            if (locked) return;
            try {
                journal.arrive();
            } catch (IOException error) {
                lock(error);
                return;
            }
            if (!journal.run().ended()) return;
        }
        // Close the reconnect window on the join thread. Dead players wait for the next entity tick.
        try {
            if (platform.owns(player) && player.isOnline() && !player.isDead()) reconcile(session, false);
        } catch (RuntimeException error) {
            lock(error);
        }
    }

    synchronized void quit(UUID id, Player player) {
        Session current = online.get(id);
        if (current != null && current.player == player) online.remove(id);
    }

    synchronized void respawn(UUID id, Player player) {
        Session session = online.get(id);
        if (session != null && session.player == player) {
            session.spectator = false;
            changed = true;
        }
    }

    synchronized void death(UUID id, Player player) {
        Session session = online.get(id);
        if (locked || closed || session == null || session.player != player) return;
        session.spectator = false;
        changed = true;
        if (journal.run().phase() == PLAYING) commit(journal.run().change(journal.backend() ? PENDING : ENDED, id));
    }

    private void commit(Journal.Run run) {
        try {
            journal.save(run);
            revision++;
            changed = true;
        } catch (IOException error) {
            lock(error);
        }
    }

    synchronized String command(String action, UUID player) {
        if (locked || closed) return LOCKED;
        if (action.equals("status")) return status(player);
        if (journal.backend()) return "Velocity controls this run.";
        switch (action) {
            case "start" -> {
                if (journal.run().phase() == PLAYING) return "Already playing.";
                commit(journal.run().change(PLAYING, null));
            }
            case "stop" -> commit(journal.run().change(IDLE, null));
            default -> { return "Use /linkedlives [status|start|stop]"; }
        }
        return locked ? LOCKED : status(player);
    }

    private String phaseMessage() {
        return switch (journal.run().phase()) {
            case IDLE -> "Linked lives idle.";
            case PLAYING -> "One shared life remaining.";
            case PREPARED -> "Waiting for first arrival.";
            case PENDING -> "Run ended. Awaiting Velocity death ACK.";
            case ENDED -> !journal.backend() ? "Run ended. Everyone spectates."
                    : token == null ? "Run ended. Waiting for available server."
                    : "Run ended. Transfer in " + Math.max(0, (deadline - tick + 19) / 20) + "s.";
        };
    }

    private String status(UUID player) {
        String text = phaseMessage();
        var run = journal.run();
        if (run.victim() != null && !journal.backend()) text += " Death: " + run.victim();
        if (timer != null) {
            long s = timer.millis() / 1000;
            text += " %s %02d:%02d:%02d".formatted(timer.ended() ? "Final" : "Time", s / 3600, s / 60 % 60, s % 60);
        }
        if (player != null && totals.containsKey(player)) text += " Deaths: " + totals.get(player);
        return text;
    }

    synchronized void receive(Player carrier, byte[] frame) {
        if (closed || locked || !journal.backend() || online.values().stream().noneMatch(s -> s.player == carrier)) return;
        var run = journal.run();
        switch (Wire.decode(frame)) {
            case Wire.Ack ack -> {
                if (run.phase() == PENDING && run.victim().equals(ack.player())
                        && run.generationId().equals(ack.generation()) && identityValid()) {
                    commit(run.change(ENDED, run.victim()));
                }
            }
            case Wire.Prepare prepare -> {
                if (!run.ended()) commit(run.change(ENDED, null));
                if (!prepare.token().equals(token)) deadline = tick + countdownTicks;
                token = prepare.token();
                nextReady = deadline;
                changed = true;
            }
            case Wire.Wait wait -> {
                if (!run.ended()) commit(run.change(ENDED, null));
                token = null;
                changed = true;
            }
            case Wire.Timer update -> timer = update;
            case Wire.Counters counters -> totals = counters.totals();
            case null -> { }
        }
    }

    private boolean identityValid() {
        try {
            journal.verifyWorld();
            return true;
        } catch (IOException error) {
            lock(error);
            return false;
        }
    }

    void tick() {
        List<Session> sessions;
        synchronized (this) {
            if (closed) return;
            tick++;
            if (!locked && journal.backend() && tick % 20 == 1) {
                try {
                    journal.heartbeat(online.size());
                } catch (IOException error) {
                    lock(error);
                }
            }
            if (!changed && tick % 20 != 1 && tick != deadline && tick != nextDeath && tick != nextReady) return;
            changed = false;
            sessions = List.copyOf(online.values());
        }
        for (var session : sessions) {
            if (!session.queued.compareAndSet(false, true)) {
                synchronized (this) { changed = true; }
                continue;
            }
            platform.dispatch(session.player, () -> {
                try {
                    if (!current(session) || !platform.owns(session.player) || !session.player.isOnline()) return;
                    reconcile(session, true);
                } catch (RuntimeException error) {
                    lock(error);
                } finally {
                    session.queued.set(false);
                }
            }, () -> quit(session.id, session.player));
        }
    }

    private synchronized boolean current(Session s) { return online.get(s.id) == s && !closed; }

    private void remember(UUID id, GameMode mode) {
        try {
            journal.remember(id, mode);
        } catch (IOException error) {
            lock(error);
        }
    }

    private void reconcile(Session session, boolean allowMessages) {
        // Commands may commit on another region while Bukkit applies the mode.
        // Re-read the decision on this owner before releasing its queue slot.
        while (current(session)) {
            long before;
            synchronized (this) { before = revision; }
            applyDecision(session, allowMessages);
            synchronized (this) {
                if (before == revision || locked || !current(session)) return;
            }
            if (!platform.owns(session.player) || !session.player.isOnline()) return;
        }
    }

    private void applyDecision(Session session, boolean allowMessages) {
        Player player = session.player;
        if (locked()) {
            player.kickPlayer(LOCKED);
            return;
        }
        boolean carrier = allowMessages && journal.backend() && player.getListeningPluginChannels().contains(Wire.CHANNEL);
        if (player.isDead()) {
            synchronized (this) { session.spectator = false; }
            if (carrier) sendIfDue(session);
            if (!locked() && ended()) player.spigot().respawn();
            return;
        }
        if (!player.isValid()) return;

        GameMode mode = player.getGameMode();
        GameMode restore;
        boolean spectate;
        String message;
        long decision;
        synchronized (this) {
            if (!current(session) || locked) return;
            var run = journal.run();
            decision = revision;
            restore = journal.restoration(session.id);
            spectate = run.ended();
            if (spectate && !journal.backend() && restore == null && mode != GameMode.SPECTATOR) {
                remember(session.id, mode);
                if (locked) return;
            }
            message = spectate ? phaseMessage() : "";
        }

        if (spectate) {
            if (mode != GameMode.SPECTATOR) player.setGameMode(GameMode.SPECTATOR);
            boolean confirmed = player.getGameMode() == GameMode.SPECTATOR;
            synchronized (this) {
                if (decision != revision || !current(session)) return;
                session.spectator = confirmed;
            }
            if (carrier) sendIfDue(session);
            if (!confirmed && ended()) {
                player.kickPlayer("Run ended. Spectator mode was blocked.");
                return;
            }
        } else if (restore != null) {
            if (mode == GameMode.SPECTATOR) player.setGameMode(restore);
            if (player.getGameMode() == GameMode.SPECTATOR) return;
            player.saveData();
            synchronized (this) {
                if (current(session) && decision == revision && !ended()) remember(session.id, null);
            }
        } else if (journal.backend() && session.arrival && mode == GameMode.SPECTATOR) {
            player.setGameMode(GameMode.SURVIVAL);
            if (player.getGameMode() == GameMode.SPECTATOR) return;
        }
        session.arrival = false;
        if (!message.isEmpty() && !message.equals(session.lastMessage)) player.sendMessage(message);
        session.lastMessage = message;
    }

    private void sendIfDue(Session session) {
        byte[] frame;
        synchronized (this) {
            if (!current(session) || locked) return;
            var run = journal.run();
            if (run.phase() == PENDING && tick >= nextDeath) {
                if (!identityValid()) return;
                frame = Wire.death(run.victim(), run.generationId());
                nextDeath = tick + 200;
            } else if (run.phase() == ENDED && token != null && tick >= nextReady
                    && online.values().stream().allMatch(s -> s.spectator)) {
                if (!identityValid()) return;
                frame = Wire.ready(token);
                nextReady = tick + 100;
            } else return;
        }
        session.player.sendPluginMessage(platform.plugin, Wire.CHANNEL, frame);
    }
}
