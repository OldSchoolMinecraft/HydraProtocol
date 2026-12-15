package net.oldschoolminecraft.hp;

import java.io.DataInputStream;
import java.io.IOException;

/**
 * Voice chat's own stream. A client that was sent a VOICE_CONFIG saying the server has voice chat
 * opens a second TCPModem stream on its channel's connection and says VOICE_HELLO on it; from then
 * on its voice goes up that stream and the voices it is to hear come down it. Nothing else does, so
 * a big message on the channel's own stream (an emote's clip) never holds a voice up behind it, and
 * the game's own connection carries none of it. The framing is the channel's
 * ({@link ChannelProtocol#readFrame}):
 *
 * <pre>
 *   VOICE_HELLO 0x01  C→S  u8 version          this stream is the client's voice
 *   VOICE_FRAME 0x02  C→S  u16 seq, u8 flags, opus
 *                                              one 20 ms frame of the player's voice
 *               0x02  S→C  i32 entity, u16 seq, u8 flags, opus
 *                                              another player's frame, as their client sent it
 * </pre>
 *
 * {@code seq} counts the speaker's frames, wrapping at 65536, so a listener can tell a frame the
 * server dropped from one that is late. Flag {@link #FRAME_END} marks the last frame before the
 * speaker stopped talking. {@code opus} is one Opus packet (RFC 6716), mono, 48 kHz, of
 * {@link #FRAME_MILLIS} ms; the server does not decode it.
 *
 * The server passes a frame on only to the players near enough to hear it (the plugin names them:
 * the same world, within the range, and able to see the speaker, so nobody hears a player who is
 * hidden from them) who have voice chat on. It never queues voices for long: a listener whose
 * connection falls behind loses the oldest frames rather than hearing them late.
 */
public final class VoiceProtocol
{
    public static final int HELLO = 0x01;
    public static final int FRAME = 0x02;

    /** The last frame before the speaker stopped. */
    public static final int FRAME_END = 1;
    /** How long a frame is. */
    public static final int FRAME_MILLIS = 20;
    /** The largest Opus packet passed on: far more than 20 ms of speech needs at 64 kbit/s. */
    public static final int MAX_OPUS = 512;
    /** The largest frame either side accepts on the voice stream. */
    public static final int MAX_FRAME = MAX_OPUS + 16;

    private VoiceProtocol()
    {
    }

    public static byte[] hello()
    {
        return new ChannelProtocol.Writer(HELLO).writeBytes(new byte[] { (byte) ChannelProtocol.VOICE_VERSION }).toFrame();
    }

    /** A client's frame. */
    public static byte[] frame(int seq, int flags, byte[] opus)
    {
        return new ChannelProtocol.Writer(FRAME).writeShort(seq).writeBytes(new byte[] { (byte) flags })
                .writeBytes(opus).toFrame();
    }

    /** A speaker's frame as listeners are sent it. */
    public static byte[] frameOf(int entityId, int seq, int flags, byte[] opus, int offset, int length)
    {
        byte[] frame = new byte[5 + 4 + 2 + 1 + length];
        int bodyLength = frame.length - 4;
        frame[0] = (byte) (bodyLength >>> 24);
        frame[1] = (byte) (bodyLength >>> 16);
        frame[2] = (byte) (bodyLength >>> 8);
        frame[3] = (byte) bodyLength;
        frame[4] = (byte) FRAME;
        frame[5] = (byte) (entityId >>> 24);
        frame[6] = (byte) (entityId >>> 16);
        frame[7] = (byte) (entityId >>> 8);
        frame[8] = (byte) entityId;
        frame[9] = (byte) (seq >>> 8);
        frame[10] = (byte) seq;
        frame[11] = (byte) flags;
        System.arraycopy(opus, offset, frame, 12, length);
        return frame;
    }

    /** A client's frame, read. */
    public static final class Voice
    {
        public final int seq;
        public final int flags;
        /** The frame's payload, of which the Opus packet is from {@link #OPUS_OFFSET} on. */
        public final byte[] payload;

        Voice(int seq, int flags, byte[] payload)
        {
            this.seq = seq;
            this.flags = flags;
            this.payload = payload;
        }

        public int opusLength()
        {
            return payload.length - OPUS_OFFSET;
        }
    }

    /** Where a client frame's Opus packet starts in its payload: after the seq and the flags. */
    public static final int OPUS_OFFSET = 3;

    /** Reads a client's VOICE_FRAME; throws for one with no packet or too big a one. */
    public static Voice readFrame(ChannelProtocol.Frame frame) throws IOException
    {
        if (frame.payload.length <= OPUS_OFFSET) throw new IOException("voice frame without a packet");
        if (frame.payload.length - OPUS_OFFSET > MAX_OPUS)
            throw new IOException("voice packet of " + (frame.payload.length - OPUS_OFFSET) + " bytes");
        DataInputStream body = frame.body();
        int seq = body.readUnsignedShort();
        int flags = body.readUnsignedByte();
        return new Voice(seq, flags, frame.payload);
    }
}
