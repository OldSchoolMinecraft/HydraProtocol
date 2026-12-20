package net.oldschoolminecraft.hp.net;

import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;

/**
 * One TCP connection: a client's, from before its HELLO until it ends. It cuts what the client
 * says into messages and hands each to its channel, and writes what its session has waiting.
 * Only the network thread ({@link NetServer}) touches it.
 */
class Link implements FrameDecoder.Sink
{
    /** The DATAGRAM_PATH payload read; a later client's may be longer. */
    private static final int MAX_PATH_PAYLOAD = 16;

    private final NetServer server;
    final SocketChannel socket;
    final SocketAddress remote;
    final long openedNanos = System.nanoTime();
    final FrameDecoder decoder = new FrameDecoder(ChannelProtocol.MAX_FRAME);

    SelectionKey key;
    /** The session, once the HELLO's token was accepted. */
    HydraSession session;
    /** The tracker was told this connection's session ended. */
    boolean detached;

    /** What the socket did not take of an earlier write. */
    private ByteBuffer unsent;
    /** The frame that did not fit the last write. */
    private byte[] held;

    Link(NetServer server, SocketChannel socket) throws IOException
    {
        this.server = server;
        this.socket = socket;
        this.remote = socket.getRemoteAddress();
    }

    /** The address the client connects from; its datagrams must come from it too. */
    InetAddress address()
    {
        return remote instanceof InetSocketAddress ? ((InetSocketAddress) remote).getAddress() : null;
    }

    /** The most bytes a message of `type` may have here; below 0 to skip it unread. */
    @Override
    public int limit(int type) throws IOException
    {
        if (session == null)
        {
            if (type != ChannelProtocol.HELLO) throw new IOException("expected HELLO");
            return ChannelProtocol.MAX_HELLO_FRAME - 1;
        }

        if (session.isClosed()) throw new ClosedChannelException();
        if (type == ChannelProtocol.HELLO) throw new IOException("second HELLO");
        if (type == ChannelProtocol.DATAGRAM_PATH) return MAX_PATH_PAYLOAD;

        // a later client's message this server does not know is skipped
        Channels.Channel channel = server.channels().get(type);
        return channel == null ? -1 : channel.maxPayload;
    }

    @Override
    public void message(int type, byte[] payload) throws IOException
    {
        if (session == null)
        {
            server.welcome(this, payload);
            return;
        }

        if (type == ChannelProtocol.DATAGRAM_PATH)
        {
            session.setDatagramPath(payload.length > 0 && payload[0] == ChannelProtocol.PATH_DATAGRAMS);
            return;
        }

        Channels.Channel channel = server.channels().get(type);
        if (channel != null) channel.handler.handle(session, new Wire.Frame(type, payload));
    }

    /**
     * Writes what the session has waiting, as many frames at once as fit `scratch`. False when
     * the socket took no more, and the rest waits for it.
     */
    boolean write(ByteBuffer scratch) throws IOException
    {
        while (true)
        {
            if (unsent != null)
            {
                socket.write(unsent);
                if (unsent.hasRemaining()) return false;
                unsent = null;
            }

            scratch.clear();
            byte[] frame = held != null ? held : session.nextFrame();
            held = null;
            while (frame != null && frame.length <= scratch.remaining())
            {
                scratch.put(frame);
                frame = session.nextFrame();
            }

            if (scratch.position() == 0)
            {
                if (frame == null) return true;
                // larger than the buffer (an emote's clip): written from where it is
                unsent = ByteBuffer.wrap(frame);
                continue;
            }

            held = frame;
            scratch.flip();
            socket.write(scratch);
            if (scratch.hasRemaining())
            {
                unsent = ByteBuffer.allocate(scratch.remaining());
                unsent.put(scratch);
                unsent.flip();
                return false;
            }
        }
    }
}
