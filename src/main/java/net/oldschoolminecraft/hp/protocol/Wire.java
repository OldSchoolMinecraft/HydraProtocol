package net.oldschoolminecraft.hp.protocol;

import net.oldschoolminecraft.hp.net.NetServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * How a message ({@link ChannelProtocol}) is framed on a channel's TCP connection, in both
 * directions:
 *
 * <pre>
 *   u32 length   bytes that follow (the type and the payload), 1..the largest frame
 *   u8  type
 *   ... payload
 * </pre>
 *
 * A message sent as a UDP datagram is the same type and payload after the session's key, with no
 * length ({@link NetServer}).
 *
 * Integers are big-endian. A {@code string} is a u16 byte length and UTF-8 bytes; a {@code text}
 * is a u32 byte length and UTF-8 bytes.
 */
public class Wire
{
    private Wire()
    {
    }

    /** One decoded frame. */
    public static final class Frame
    {
        public final int type;
        public final byte[] payload;

        public Frame(int type, byte[] payload)
        {
            this.type = type;
            this.payload = payload;
        }

        public DataInputStream body()
        {
            return new DataInputStream(new ByteArrayInputStream(payload));
        }
    }

    /** Reads one frame, or returns null at a clean end of stream between frames. */
    public static Frame readFrame(InputStream stream, int maxFrame) throws IOException
    {
        DataInputStream in = stream instanceof DataInputStream ? (DataInputStream) stream : new DataInputStream(stream);
        int first = in.read();
        if (first < 0) return null;
        int length = (first << 24) | (in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte();
        if (length < 1 || length > maxFrame)
            throw new IOException("frame length " + (length & 0xFFFFFFFFL) + " outside 1.." + maxFrame);
        int type = in.readUnsignedByte();
        byte[] payload = new byte[length - 1];
        in.readFully(payload);
        return new Frame(type, payload);
    }

    public static String readString(DataInputStream in, int maxBytes) throws IOException
    {
        int length = in.readUnsignedShort();
        if (length > maxBytes) throw new IOException("string of " + length + " bytes exceeds " + maxBytes);
        byte[] utf8 = new byte[length];
        in.readFully(utf8);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    public static String readText(DataInputStream in, int maxBytes) throws IOException
    {
        int length = in.readInt();
        if (length < 0 || length > maxBytes)
            throw new IOException("text of " + (length & 0xFFFFFFFFL) + " bytes exceeds " + maxBytes);
        if (length > in.available()) throw new EOFException("text runs past the frame");
        byte[] utf8 = new byte[length];
        in.readFully(utf8);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    /** A builder for one frame. */
    public static final class Writer
    {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        public Writer(int type)
        {
            // Room for the length, which is known only once the frame is whole.
            bytes.write(new byte[4], 0, 4);
            bytes.write(type);
        }

        public Writer writeInt(int value)
        {
            bytes.write(value >>> 24);
            bytes.write(value >>> 16);
            return writeShort(value);
        }

        public Writer writeShort(int value)
        {
            bytes.write(value >>> 8);
            bytes.write(value);
            return this;
        }

        public Writer writeByte(int value)
        {
            bytes.write(value);
            return this;
        }

        public Writer writeBytes(byte[] value)
        {
            bytes.write(value, 0, value.length);
            return this;
        }

        public Writer writeString(String value, int maxBytes)
        {
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > maxBytes || utf8.length > 0xFFFF)
                throw new IllegalArgumentException("string of " + utf8.length + " bytes exceeds " + maxBytes);
            return writeShort(utf8.length).writeBytes(utf8);
        }

        public Writer writeText(String value, int maxBytes)
        {
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > maxBytes)
                throw new IllegalArgumentException("text of " + utf8.length + " bytes exceeds " + maxBytes);
            return writeInt(utf8.length).writeBytes(utf8);
        }

        /** The whole frame, length prefix included. */
        public byte[] toFrame()
        {
            byte[] frame = bytes.toByteArray();
            putLength(frame);
            return frame;
        }
    }

    /** Fills in the length at the start of `frame`: the bytes after it. */
    static void putLength(byte[] frame)
    {
        int length = frame.length - 4;
        frame[0] = (byte) (length >>> 24);
        frame[1] = (byte) (length >>> 16);
        frame[2] = (byte) (length >>> 8);
        frame[3] = (byte) length;
    }

    /** `value` cut short at a character, so that its UTF-8 is at most `maxBytes`. */
    public static String fit(String value, int maxBytes)
    {
        if (value.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return value;
        int bytes = 0;
        int end = 0;
        while (end < value.length())
        {
            int c = value.codePointAt(end);
            int size = c < 0x80 ? 1 : c < 0x800 ? 2 : c < 0x10000 ? 3 : 4;
            if (bytes + size > maxBytes) break;
            bytes += size;
            end += Character.charCount(c);
        }
        return value.substring(0, end);
    }
}
