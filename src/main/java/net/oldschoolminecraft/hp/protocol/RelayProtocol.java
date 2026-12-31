package net.oldschoolminecraft.hp.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Version 1 of the Evolutions voice relay's protocol, which Beta Evolutions speaks: UDP, everything
 * big-endian, one Opus packet (mono, 20 ms) to a datagram.
 *
 * <pre>
 *   C→S  u8 type (0 heartbeat, 1 voice), UUID of the player, u16 length and the code in UTF-8,
 *        f64 x, y, z of the player's eyes, the Opus packet (voice only)
 *   S→C  u8 1, UUID of the speaker, f64 x, y, z of the speaker, the Opus packet
 * </pre>
 *
 * The code is the one in the client's VOIP_OFFER. Nothing is acknowledged, numbered or marked as the
 * last of a burst. Version 3, the one meant for every client, is to have a class of its own.
 */
public class RelayProtocol
{
    /** A VOIP_OFFER's `compatabilityVersion`. */
    public static final int VERSION = 1;
    /** How far a voice carries on every client of this version, fading evenly, in blocks. */
    public static final double RANGE = 128.0;
    /** A client says something at least every 3 seconds, and is forgotten after this long without. */
    public static final int TIMEOUT_SECONDS = 30;
    public static final int HEARTBEAT = 0;
    public static final int VOICE = 1;
    /** The longest code read. */
    private static final int MAX_CODE = 64;

    private RelayProtocol()
    {
    }

    /** A client's datagram, read. Where it says the player is goes unread: the server knows. */
    public static final class Packet
    {
        public final UUID player;
        public final String code;
        /** The Opus packet, or null for a heartbeat. */
        public final byte[] opus;

        private Packet(UUID player, String code, byte[] opus)
        {
            this.player = player;
            this.code = code;
            this.opus = opus;
        }
    }

    /** Reads what remains of `in`; null for anything that is no packet of this protocol. */
    public static Packet read(ByteBuffer in)
    {
        if (in.remaining() < 1 + 16 + 2) return null;
        int type = in.get();
        if (type != HEARTBEAT && type != VOICE) return null;
        UUID player = new UUID(in.getLong(), in.getLong());
        int length = in.getShort() & 0xFFFF;
        if (length > MAX_CODE || in.remaining() < length + 3 * 8) return null;
        byte[] code = new byte[length];
        in.get(code);
        in.position(in.position() + 3 * 8);
        byte[] opus = null;
        if (type == VOICE)
        {
            if (in.remaining() == 0 || in.remaining() > VoiceProtocol.MAX_OPUS) return null;
            opus = new byte[in.remaining()];
            in.get(opus);
        }
        return new Packet(player, new String(code, StandardCharsets.UTF_8), opus);
    }

    /** A speaker's voice as a listener is sent it, from x, y, z. */
    public static ByteBuffer voiceOf(UUID speaker, double x, double y, double z, byte[] opus, int offset, int length)
    {
        ByteBuffer out = ByteBuffer.allocate(1 + 16 + 3 * 8 + length);
        out.put((byte) VOICE);
        out.putLong(speaker.getMostSignificantBits());
        out.putLong(speaker.getLeastSignificantBits());
        out.putDouble(x);
        out.putDouble(y);
        out.putDouble(z);
        out.put(opus, offset, length);
        out.flip();
        return out;
    }
}
