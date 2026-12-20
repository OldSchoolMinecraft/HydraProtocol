package net.oldschoolminecraft.hp.net;

import net.oldschoolminecraft.hp.protocol.Wire;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Cuts the bytes of a connection into the frames {@link Wire} describes, however they happen to
 * arrive: {@link NetServer} reads without blocking, so a frame may come in any number of pieces.
 * It keeps only the frame it is in the middle of, and of a message nobody takes it keeps nothing.
 *
 * Not thread-safe: each connection has one, used by the network thread alone.
 */
class FrameDecoder
{
    /** Who a connection's frames are for. */
    interface Sink
    {
        /**
         * The largest payload a message of `type` may have here, or below 0 for a message to skip
         * unread. Throws for one that ends the connection.
         */
        int limit(int type) throws IOException;

        /** A whole message. Throws to end the connection. */
        void message(int type, byte[] payload) throws IOException;
    }

    private static final byte[] EMPTY = new byte[0];
    /** The length and the type. */
    private static final int HEADER = 5;

    private final int maxFrame;
    private final byte[] header = new byte[HEADER];
    private int headerFilled;
    private int type;
    /** The payload being gathered, or null between frames. */
    private byte[] payload;
    private int payloadFilled;
    /** Bytes of a skipped message still to come. */
    private int skipping;

    /** `maxFrame` is the longest frame taken at all, skipped ones too. */
    FrameDecoder(int maxFrame)
    {
        this.maxFrame = maxFrame;
    }

    /** Takes all of `in`, handing `sink` each message it completes. */
    void feed(ByteBuffer in, Sink sink) throws IOException
    {
        while (in.hasRemaining())
        {
            if (skipping > 0)
            {
                int step = Math.min(skipping, in.remaining());
                in.position(in.position() + step);
                skipping -= step;
                continue;
            }
            if (payload == null)
            {
                int step = Math.min(HEADER - headerFilled, in.remaining());
                in.get(header, headerFilled, step);
                headerFilled += step;
                if (headerFilled < HEADER) return;
                headerFilled = 0;
                int length = (header[0] & 0xFF) << 24 | (header[1] & 0xFF) << 16 | (header[2] & 0xFF) << 8 | (header[3] & 0xFF);
                if (length < 1 || length > maxFrame)
                    throw new IOException("frame length " + (length & 0xFFFFFFFFL) + " outside 1.." + maxFrame);
                type = header[4] & 0xFF;
                int size = length - 1;
                int limit = sink.limit(type);
                if (limit < 0)
                {
                    skipping = size;
                    continue;
                }
                if (size > limit) throw new IOException("message " + type + " of " + size + " bytes exceeds " + limit);
                if (size == 0)
                {
                    sink.message(type, EMPTY);
                    continue;
                }
                payload = new byte[size];
                payloadFilled = 0;
            }
            int step = Math.min(payload.length - payloadFilled, in.remaining());
            in.get(payload, payloadFilled, step);
            payloadFilled += step;
            if (payloadFilled == payload.length)
            {
                byte[] whole = payload;
                payload = null;
                sink.message(type, whole);
            }
        }
    }
}
