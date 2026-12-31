package dev.linkedhardcore.velocity.death;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Authoritative proxy-side death totals; backend world wipes do not reset them. */
public final class DeathCounterState {
    private final Map<UUID, DeathRecord> records = new HashMap<>();

    private List<DeathRecord> ranked;
    private byte[] frame;
    private List<UUID> audience = List.of();

    private void put(DeathRecord record) {
        records.put(record.playerUuid(), record);
        ranked = null;
        frame = null;
    }

    public synchronized DeathRecord lookup(UUID id) { return records.get(id); }

    public synchronized List<DeathRecord> ranked() {
        if (ranked == null) ranked = records.values().stream()
            .sorted(java.util.Comparator.comparingInt(DeathRecord::deaths).reversed()
                .thenComparing(DeathRecord::playerName).thenComparing(DeathRecord::playerUuid)).toList();
        return ranked;
    }

    synchronized byte[] frame() {
        return frame(List.of());
    }

    synchronized byte[] frame(java.util.Collection<com.velocitypowered.api.proxy.Player> players) {
        List<UUID> online = records.size() <= 128 ? List.of() : players.stream()
            .map(com.velocitypowered.api.proxy.Player::getUniqueId).filter(records::containsKey)
            .distinct().sorted().limit(112).toList();
        if (frame == null || !online.equals(audience)) {
            var rows = new java.util.LinkedHashSet<DeathRecord>();
            online.forEach(id -> rows.add(records.get(id)));
            for (var record : ranked()) {
                if (rows.size() == 128) break;
                rows.add(record);
            }
            frame = DeathCounterBroadcaster.encode(List.copyOf(rows));
            audience = online;
        }
        return frame.clone();
    }

    public synchronized DeathRecord ensurePlayer(UUID playerUuid, String playerName) {
        DeathRecord previous = records.get(playerUuid);
        if (previous == null) {
            previous = new DeathRecord(playerUuid, playerName, 0);
            put(previous);
        } else if (!previous.playerName().equals(playerName)) {
            previous = new DeathRecord(playerUuid, playerName, previous.deaths());
            put(previous);
        }
        return previous;
    }

    public synchronized DeathRecord recordDeath(UUID playerUuid, String playerName) {
        DeathRecord previous = ensurePlayer(playerUuid, playerName);
        DeathRecord updated = new DeathRecord(playerUuid, playerName, Math.incrementExact(previous.deaths()));
        put(updated);
        return updated;
    }

    public synchronized void restore(DeathRecord record) {
        if (record == null || record.playerUuid() == null || record.playerName() == null
                || record.playerName().isBlank() || record.deaths() < 0) throw new IllegalArgumentException("Invalid counter");
        DeathRecord previous = records.get(record.playerUuid());
        if (previous == null || previous.deaths() < record.deaths()) put(record);
    }

    /** Publish a complete, validated file in a single state change. */
    synchronized void restoreAll(Map<UUID, DeathRecord> restored) {
        ranked = null;
        frame = null;
        records.clear();
        records.putAll(restored);
    }

    public synchronized int count(UUID playerUuid) {
        DeathRecord record = records.get(playerUuid);
        return record == null ? 0 : record.deaths();
    }

    public synchronized List<DeathRecord> snapshot() {
        return new ArrayList<>(records.values());
    }

    public record DeathRecord(UUID playerUuid, String playerName, int deaths) {
        public DeathRecord {
            if (playerUuid == null || playerName == null || playerName.isBlank() || deaths < 0) {
                throw new IllegalArgumentException("Invalid death counter");
            }
        }
    }
}
