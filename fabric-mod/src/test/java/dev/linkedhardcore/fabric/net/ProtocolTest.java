package dev.linkedhardcore.fabric.net;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProtocolTest {
    @Test
    void scopedPreparationAndReadyInteroperateWithVelocityAndRequireExactFrames() {
        assertEquals(5, Protocol.PROTOCOL_VERSION);
        assertEquals(Protocol.PROTOCOL_VERSION, dev.linkedhardcore.velocity.net.Protocol.PROTOCOL_VERSION);
        UUID token = UUID.randomUUID();
        byte[] prepare = dev.linkedhardcore.velocity.net.Protocol.encodePrepareTransfer(token);
        assertEquals(0x0d, prepare[0]);
        assertTrue(Protocol.decode(prepare).isPrepareTransfer());
        assertEquals(token, Protocol.decode(prepare).playerUuid());
        for (int size : List.of(1, 16, 18)) {
            assertFalse(Protocol.decode(java.util.Arrays.copyOf(prepare, size)).isPrepareTransfer());
        }
        assertFalse(Protocol.decode(new byte[]{2}).isPrepareTransfer());
        assertFalse(Protocol.decode(new byte[]{6, 1}).isWaitForServer());
        assertTrue(Protocol.decode(new byte[]{6}).isWaitForServer());

        byte[] ready = Protocol.encodeTransferReady(token);
        assertEquals(0x0e, ready[0]);
        assertEquals(17, ready.length);
        var received = dev.linkedhardcore.velocity.net.Protocol.decodeInbound(ready).orElseThrow();
        assertTrue(received.isTransferReady());
        assertEquals(token, received.playerUuid());
    }


    @Test
    void decodesWorldScopedAcknowledgements() {
        UUID player = UUID.randomUUID();
        byte[] generation = "world-a".getBytes(StandardCharsets.UTF_8);
        byte[] frame = ByteBuffer.allocate(18 + generation.length).put((byte) 0x0a)
            .putLong(player.getMostSignificantBits()).putLong(player.getLeastSignificantBits())
            .put((byte) generation.length).put(generation).array();
        Protocol.Inbound inbound = Protocol.decode(frame);
        assertTrue(inbound.isAck());
        assertEquals(player, inbound.playerUuid());
        assertEquals("world-a", inbound.generationId());
        assertFalse(Protocol.decode(java.util.Arrays.copyOf(frame, frame.length - 1)).isAck());
        assertFalse(Protocol.decode(java.util.Arrays.copyOf(frame, frame.length + 1)).isAck());
        frame[17] = 0;
        assertFalse(Protocol.decode(java.util.Arrays.copyOf(frame, 18)).isAck());
    }

    @Test
    void decodesRunTimersAndRejectsMalformedSnapshots() {
        byte[] frame = ByteBuffer.allocate(10).put(Protocol.OP_RUN_TIMER)
            .putLong(3_723_456L).put((byte) 1).array();
        Protocol.Inbound inbound = Protocol.decode(frame);
        assertTrue(inbound.isRunTimer());
        assertEquals(new Protocol.RunTimer(3_723_456L, true), inbound.runTimer());
        frame[9] = 0;
        assertEquals(new Protocol.RunTimer(3_723_456L, false), Protocol.decode(frame).runTimer());
        frame[9] = 2;
        assertFalse(Protocol.decode(frame).isRunTimer());
        assertFalse(Protocol.decode(new byte[] {Protocol.OP_RUN_TIMER}).isRunTimer());
        assertFalse(Protocol.decode(java.util.Arrays.copyOf(frame, 11)).isRunTimer());
        assertFalse(Protocol.decode(ByteBuffer.allocate(10).put(Protocol.OP_RUN_TIMER)
            .putLong(-1).put((byte) 0).array()).isRunTimer());
    }

    @Test
    void encodesPlayerDeathsInTheSharedWireFormat() {
        UUID player = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        byte[] expected = ByteBuffer.allocate(17)
            .put(Protocol.OP_PLAYER_DIED)
            .putLong(player.getMostSignificantBits())
            .putLong(player.getLeastSignificantBits())
            .array();

        assertArrayEquals(expected, Protocol.encodePlayerDied(player));
        byte[] generation = "world-a".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(ByteBuffer.allocate(18 + generation.length).put(Protocol.OP_WORLD_PLAYER_DIED)
            .putLong(player.getMostSignificantBits()).putLong(player.getLeastSignificantBits())
            .put((byte) generation.length).put(generation).array(), Protocol.encodePlayerDied(player, "world-a"));
    }

    @Test
    void decodesProxyAckFrames() {
        UUID player = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        byte[] frame = ByteBuffer.allocate(17)
            .put(Protocol.OP_ACK)
            .putLong(player.getMostSignificantBits())
            .putLong(player.getLeastSignificantBits())
            .array();

        Protocol.Inbound inbound = Protocol.decode(frame);

        assertTrue(inbound.isAck());
        assertEquals(player, inbound.playerUuid());
    }

    @Test
    void rejectsMalformedFramesWithoutThrowing() {
        assertFalse(Protocol.decode(new byte[0]).isAck());
        assertFalse(Protocol.decode(new byte[] {Protocol.OP_ACK}).isAck());
    }

    @Test
    void decodesProxyDeathCounterSnapshots() {
        UUID player = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        byte[] name = "player-one".getBytes(StandardCharsets.UTF_8);
        byte[] frame = ByteBuffer.allocate(1 + 1 + 16 + 1 + name.length + 1)
            .put(Protocol.OP_DEATH_COUNTERS)
            .put((byte) 1)
            .putLong(player.getMostSignificantBits())
            .putLong(player.getLeastSignificantBits())
            .put((byte) name.length)
            .put(name)
            .put((byte) 3)
            .array();

        Protocol.Inbound inbound = Protocol.decode(frame);

        assertTrue(inbound.isDeathCounters());
        assertEquals(List.of(new Protocol.DeathCounter(player, "player-one", 3)), inbound.deathCounters());
    }

    @Test void sharedV4Corpus() throws Exception {
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of("../docs/v4-frames.txt"))) {
            String[] fields = line.split(" ");
            if (!fields[0].equals("backend")) continue;
            byte[] frame = java.util.HexFormat.of().parseHex(fields[2]);
            assertEquals(Boolean.parseBoolean(fields[1]), Protocol.decode(frame).opcode() != 0, line);
        }
    }

}
