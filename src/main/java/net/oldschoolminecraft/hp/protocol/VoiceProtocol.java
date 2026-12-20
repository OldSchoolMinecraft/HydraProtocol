package net.oldschoolminecraft.hp.protocol;

import net.oldschoolminecraft.hp.net.Channels;

import java.io.IOException;

/**
 * Voice chat's messages. A client that was sent a VOICE_CONFIG saying the server has voice chat, and
 * that has it on (its VOICE_STATE), sends its player's voice as VOICE messages and is sent the
 * voices it is to hear the same way:
 *
 * <pre>
 *   VOICE        0x32  C→S  u16 seq, u8 flags, opus     one 20 ms frame of the player's voice
 *                0x32  S→C  i32 entity, u16 seq, u8 flags, opus
 *                                                       another player's frame, as their client sent it
 *   VOICE_REPORT 0x33  S→C  u16 expected, u16 received  the client's own frames, lately
 * </pre>
 *
 * VOICE is a realtime channel ({@link Channels.Delivery#REALTIME}): its messages are UDP datagrams
 * wherever those pass between the client and the server, so a lost one never holds the next up,
 * and frames on the client's TCP connection where they do not. Either way the game's own
 * connection carries none of it.
 *
 * {@code seq} counts the speaker's frames, wrapping at 65536, so a listener can tell a frame that
 * was lost from one that is late. Flag {@link #FRAME_END} marks the last frame before the speaker
 * stopped talking. {@code opus} is one Opus packet (RFC 6716), mono, 48 kHz, of
 * {@link #FRAME_MILLIS} ms; the server does not decode it.
 *
 * The server passes a frame on only to the players near enough to hear it (the plugin names them:
 * the same world, within the range, and able to see the speaker, so nobody hears a player who is
 * hidden from them) who have voice chat on. It never queues voices for long: a listener whose
 * connection falls behind loses the oldest frames rather than hearing them late.
 *
 * VOICE_REPORT tells a speaker how its own frames fared on their way here, from the gaps in their
 * {@code seq}: of {@code expected} it sent in the last {@link #REPORT_MILLIS} ms of speaking,
 * {@code received} arrived. It is sent only when some were lost, so that the client can code its
 * voice with fewer bits while its connection drops them; datagrams give it no other sign.
 */
public class VoiceProtocol
{
    /** The last frame before the speaker stopped. */
    public static final int FRAME_END = 1;
    /** How long a frame is. */
    public static final int FRAME_MILLIS = 20;
    /** The largest Opus packet passed on: far more than 20 ms of speech needs at 64 kbit/s. */
    public static final int MAX_OPUS = 512;
    /** The largest VOICE payload either side accepts. */
    public static final int MAX_PAYLOAD = MAX_OPUS + 16;
    /** How much speaking a VOICE_REPORT covers. */
    public static final int REPORT_MILLIS = 2000;

    private VoiceProtocol()
    {
    }

    /** A speaker's frame as listeners are sent it. */
    public static byte[] frameOf(int entityId, int seq, int flags, byte[] opus, int offset, int length)
    {
        // Written by hand, not with a Wire.Writer: this runs for every voice frame.
        byte[] frame = new byte[5 + 4 + 2 + 1 + length];
        Wire.putLength(frame);
        frame[4] = (byte) ChannelProtocol.VOICE;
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
        /** The message's payload, of which the Opus packet is from {@link #OPUS_OFFSET} on. */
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

    /** Reads a client's VOICE; throws for one with no packet or too big a one. */
    public static Voice readFrame(Wire.Frame frame) throws IOException
    {
        byte[] payload = frame.payload;
        if (payload.length <= OPUS_OFFSET) throw new IOException("voice frame without a packet");
        if (payload.length - OPUS_OFFSET > MAX_OPUS)
            throw new IOException("voice packet of " + (payload.length - OPUS_OFFSET) + " bytes");
        return new Voice((payload[0] & 0xFF) << 8 | (payload[1] & 0xFF), payload[2] & 0xFF, payload);
    }
}
