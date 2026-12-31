package dev.linkedhardcore.velocity.net;

import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Wire protocol between the Velocity plugin and the Fabric mod.
 *
 * <p>This is THE seam between the two codebases: both sides implement the exact
 * byte layout below independently (the modules have zero compile-time coupling).
 * Any change here MUST be mirrored in {@code fabric-mod/.../net/Protocol.java}
 * and documented in {@code docs/PROTOCOL.md}.
 *
 * <p>All players form a single linked life pool — there are no groups, so the
 * messages carry no group identifier.
 *
 * <p>Encoding follows Minecraft conventions:
 * <ul>
 *   <li>Integers are big-endian.</li>
 *   <li>Strings are {@code varint length + UTF-8 bytes} (Minecraft's
 *       {@code String} encoding).</li>
 *   <li>UUIDs are 16 raw bytes: 8-byte most-significant half, then 8-byte
 *       least-significant half.</li>
 * </ul>
 *
 * <pre>
 *  Channel: linkedhardcore:main
 *
 *  [0x01] PLAYER_DIED      mod -> proxy
 *      byte  opcode = 0x01
 *      byte[16] playerUuid
 *
 *  [0x02] legacy, ignored
 *      byte  opcode = 0x02
 *
 *  [0x03] RESET_COMPLETE   mod -> proxy
 *      byte  opcode = 0x03
 *      varint + utf8  serverId
 *
 *  [0x04] ACK              proxy -> mod
 *      byte  opcode = 0x04
 *      byte[16] playerUuid
 *
 *  [0x05] legacy, ignored
 *      byte  opcode = 0x05
 *
 *  [0x06] WAIT_FOR_SERVER  proxy -> mod
 *      byte  opcode = 0x06
 *
 *  [0x07] DEATH_COUNTERS   proxy -> mod
 *      varint count, then UUID + UTF-8 name + varint deaths per player
 *
 *  [0x08] RUN_TIMER        proxy -> mod
 *      long elapsedMillis, byte ended (0 or 1)
 *  [0x09,0x0a] WORLD_PLAYER_DIED, WORLD_ACK: UUID then generation string
 *  [0x0d,0x0e] scoped PREPARE, READY: reservation UUID
 *  [0x0b,0x0c] DRAGON_VICTORY, COMPLETION_ACK: UUID then generation string
 * </pre>
 */
public final class Protocol {

    public static final String CHANNEL_NAME = "linkedhardcore:main";
    public static final int PROTOCOL_VERSION = 5;
    public static final ChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from(CHANNEL_NAME);

    public static final byte OP_PLAYER_DIED = 0x01;
    public static final byte OP_PREPARE_TRANSFER = 0x02;
    public static final byte OP_RESET_COMPLETE = 0x03;
    public static final byte OP_ACK = 0x04;
    public static final byte OP_TRANSFER_READY = 0x05;
    public static final byte OP_WAIT_FOR_SERVER = 0x06;
    public static final byte OP_DEATH_COUNTERS = 0x07;
    public static final byte OP_RUN_TIMER = 0x08;
    public static final byte OP_WORLD_PLAYER_DIED = 0x09;
    public static final byte OP_DRAGON_VICTORY = 0x0b;
    public static final byte OP_COMPLETION_ACK = 0x0c;
    public static final byte OP_SCOPED_PREPARE = 0x0d;
    public static final byte OP_SCOPED_READY = 0x0e;
    public static final byte OP_WORLD_ACK = 0x0a;

    private Protocol() {
    }

    /** A proxy-authoritative death total for one player. */
    public record DeathCounter(UUID playerUuid, String playerName, int deaths) {
    }

    /** A decoded inbound message from a backend server. */
    public record Inbound(byte opcode, UUID playerUuid, String serverId, String generationId) {
        public boolean isPlayerDied() {
            return opcode == OP_PLAYER_DIED || opcode == OP_WORLD_PLAYER_DIED;
        }

        public boolean isResetComplete() {
            return opcode == OP_RESET_COMPLETE;
        }

        public boolean isTransferReady() {
            return opcode == OP_SCOPED_READY;
        }
    }

    /** Tries to decode a raw plugin-message payload. Returns empty if malformed or unknown opcode. */
    public static Optional<Inbound> decodeInbound(byte[] data) {
        if (data == null || data.length < 1 || data.length > 1_048_576) {
            return Optional.empty();
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            byte opcode = in.readByte();
            Optional<Inbound> result = switch (opcode) {
                case OP_PLAYER_DIED -> Optional.of(new Inbound(opcode, readUuid(in), null, null));
                case OP_WORLD_PLAYER_DIED, OP_DRAGON_VICTORY -> {
                    UUID player = readUuid(in);
                    String generation = readString(in);
                    yield !generation.isBlank() && generation.length() <= 32_767 && in.available() == 0
                        ? Optional.of(new Inbound(opcode, player, null, generation)) : Optional.empty();
                }
                case OP_RESET_COMPLETE -> Optional.of(new Inbound(opcode, null, readString(in), null));
                case OP_SCOPED_READY -> in.available() == 16 ? Optional.of(new Inbound(opcode, readUuid(in), null, null)) : Optional.empty();
                default -> {
                    // Unknown opcode — protocol drift between mod and plugin. Surface it rather than silently ignore.
                    yield Optional.empty();
                }
            };
            return in.available() == 0 ? result : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public static byte[] encodePrepareTransfer(UUID token) {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeByte(OP_SCOPED_PREPARE);
        writeUuid(out, token);
        return out.toByteArray();
    }

    /** Legacy test vector only. */
    @Deprecated
    public static byte[] encodePrepareTransfer() {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeByte(OP_PREPARE_TRANSFER);
        return out.toByteArray();
    }

    /** Encodes WAIT_FOR_SERVER (proxy -> mod): no destination server is ready yet. */
    public static byte[] encodeWaitForServer() {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeByte(OP_WAIT_FOR_SERVER);
        return out.toByteArray();
    }

    /** Encodes ACK for a received PLAYER_DIED (proxy -> mod), correlated by playerUuid. */
    public static byte[] encodeAck(UUID playerUuid) {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeByte(OP_ACK);
        writeUuid(out, playerUuid);
        return out.toByteArray();
    }

    /** ACK the exact world-scoped event, retaining the legacy encoder for older senders. */
    public static byte[] encodeAck(UUID playerUuid, String generationId) {
        return encodeEventAck(playerUuid, generationId, true);
    }

    public static byte[] encodeEventAck(UUID playerUuid, String generationId, boolean death) {
        if (generationId == null && death) return encodeAck(playerUuid);
        if (generationId.isBlank() || generationId.length() > 32_767) {
            throw new IllegalArgumentException("Invalid death world generation");
        }
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeByte(death ? OP_WORLD_ACK : OP_COMPLETION_ACK);
        writeUuid(out, playerUuid);
        writeString(out, generationId);
        return out.toByteArray();
    }

    /** Encodes the complete proxy-authoritative death-counter snapshot. */
    public static byte[] encodeDeathCounters(List<DeathCounter> counters) {
        if (counters == null || counters.size() > 10_000) {
            throw new IllegalArgumentException("Invalid death-counter snapshot");
        }
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeByte(OP_DEATH_COUNTERS);
        writeVarInt(out, counters.size());
        int size = 1 + varIntSize(counters.size());
        var seen = new java.util.HashSet<UUID>();
        for (DeathCounter counter : counters) {
            if (counter == null || counter.playerUuid() == null || counter.playerName() == null || counter.deaths() < 0
                    || counter.playerName().isBlank() || counter.playerName().length() > 32767 || !seen.add(counter.playerUuid())) {
                throw new IllegalArgumentException("Invalid death counter");
            }
            writeUuid(out, counter.playerUuid());
            writeString(out, counter.playerName());
            writeVarInt(out, counter.deaths());
            int bytes = counter.playerName().getBytes(StandardCharsets.UTF_8).length;
            size += 16 + varIntSize(bytes) + bytes + varIntSize(counter.deaths());
            if (size > 1_048_576) throw new IllegalArgumentException("Oversized counter frame");
        }
        return out.toByteArray();
    }

    /** RUN_TIMER: opcode + elapsed milliseconds (long) + ended flag (0 or 1). */
    public static byte[] encodeRunTimer(long elapsedMillis, boolean ended) {
        if (elapsedMillis < 0) {
            throw new IllegalArgumentException("Negative run duration");
        }
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeByte(OP_RUN_TIMER);
        out.writeLong(elapsedMillis);
        out.writeBoolean(ended);
        return out.toByteArray();
    }

    private static void writeUuid(ByteArrayDataOutput out, UUID uuid) {
        out.writeLong(uuid.getMostSignificantBits());
        out.writeLong(uuid.getLeastSignificantBits());
    }

    private static UUID readUuid(DataInputStream in) throws IOException {
        long msb = in.readLong();
        long lsb = in.readLong();
        return new UUID(msb, lsb);
    }

    private static void writeString(ByteArrayDataOutput out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int length = readVarInt(in);
        if (length < 0 || length > 3 * 32767 || length > in.available()) {
            throw new IOException("Invalid string length: " + length);
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        String value = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        if (value.isBlank() || value.length() > 32767) throw new IOException("Invalid string");
        return value;
    }

    /** Minecraft varint (7 bits per byte, high bit = continuation). */
    private static int varIntSize(int n) {
        return Math.max(1, (32 - Integer.numberOfLeadingZeros(n) + 6) / 7);
    }

    private static void writeVarInt(ByteArrayDataOutput out, int value) {
        int remaining = value;
        while ((remaining & ~0x7F) != 0) {
            out.writeByte((remaining & 0x7F) | 0x80);
            remaining >>>= 7;
        }
        out.writeByte(remaining);
    }

    /** Canonical nonnegative Minecraft VarInt. */
    private static int readVarInt(DataInputStream in) throws IOException {
        int value = 0;
        int shift = 0;
        while (shift < 35) {
            int b = in.readByte() & 0xFF;
            if ((shift == 28 && b > 7) || (shift > 0 && b == 0)) throw new IOException("Invalid VarInt");
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
            shift += 7;
        }
        throw new IOException("VarInt too big");
    }
}
