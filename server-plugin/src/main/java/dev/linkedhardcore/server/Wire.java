package dev.linkedhardcore.server;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Protocol v4. Unscoped commands and ACKs are deliberately unsupported. */
final class Wire {
    static final int VERSION = 5;
    static final String CHANNEL = "linkedhardcore:main";

    sealed interface Message {}
    record Wait() implements Message {}
    record Prepare(UUID token) implements Message {}
    record Ack(UUID player, String generation) implements Message {}
    record Timer(long millis, boolean ended) implements Message {}
    record Counters(Map<UUID, Integer> totals) implements Message {}

    static byte[] death(UUID id, String generation) {
        byte[] utf = generation.getBytes(StandardCharsets.UTF_8);
        var out = ByteBuffer.allocate(22 + utf.length);
        out.put((byte) 9).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        int n = utf.length;
        while (n >= 128) {
            out.put((byte) (n | 128));
            n >>>= 7;
        }
        out.put((byte) n).put(utf);
        return java.util.Arrays.copyOf(out.array(), out.position());
    }

    static byte[] ready(UUID token) {
        return ByteBuffer.allocate(17).put((byte) 14).putLong(token.getMostSignificantBits())
                .putLong(token.getLeastSignificantBits()).array();
    }

    static Message decode(byte[] bytes) {
        if (bytes == null || bytes.length > 1_048_576) return null;
        var in = ByteBuffer.wrap(bytes);
        try {
            Message result = switch (in.get()) {
                case 6 -> new Wait();
                case 7 -> {
                    int size = number(in);
                    if (size > 10_000) yield null;
                    var totals = new HashMap<UUID, Integer>();
                    for (int i = 0; i < size; i++) {
                        UUID player = uuid(in);
                        string(in);
                        if (totals.put(player, number(in)) != null) yield null;
                    }
                    yield new Counters(Map.copyOf(totals));
                }
                case 8 -> {
                    long time = in.getLong();
                    int flag = Byte.toUnsignedInt(in.get());
                    yield time < 0 || flag > 1 ? null : new Timer(time, flag == 1);
                }
                case 10 -> new Ack(uuid(in), string(in));
                case 13 -> new Prepare(uuid(in));
                default -> null;
            };
            return in.hasRemaining() ? null : result;
        } catch (IOException | BufferUnderflowException malformed) {
            return null;
        }
    }

    private static UUID uuid(ByteBuffer in) { return new UUID(in.getLong(), in.getLong()); }

    private static int number(ByteBuffer in) throws IOException {
        int n = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            int b = Byte.toUnsignedInt(in.get());
            if (shift == 28 && b > 7) break;
            n |= (b & 127) << shift;
            if (b < 128) {
                if (b == 0 && shift != 0) break;
                return n;
            }
        }
        throw new IOException("Invalid nonnegative VarInt");
    }

    private static String string(ByteBuffer in) throws IOException {
        int length = number(in);
        if (length > in.remaining() || length > 3 * 32767) throw new IOException("Invalid length");
        String value = StandardCharsets.UTF_8.newDecoder().decode(in.slice(in.position(), length)).toString();
        in.position(in.position() + length);
        if (value.isBlank() || value.length() > 32767) throw new IOException("Invalid string");
        return value;
    }
}
