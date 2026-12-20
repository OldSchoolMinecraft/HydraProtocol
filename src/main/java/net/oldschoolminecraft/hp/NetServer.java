package net.oldschoolminecraft.hp;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.Channel;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * The network under every session, on one thread for the whole server: no player has a thread of
 * their own. It carries the messages of the registered {@link Channels} over two transports, and
 * the code above it never says which.
 *
 * <ul>
 * <li><b>TCP</b>, for {@link Channels.Delivery#RELIABLE} channels. A client connects after
 * Packet252EstablishConnection and says HELLO with its token; from then on its connection carries
 * the frames {@link Wire} describes, both ways.</li>
 * <li><b>UDP</b>, for {@link Channels.Delivery#REALTIME} channels, on one socket all sessions
 * share. A welcomed client is sent a DATAGRAM_OFFER with a key of its own; a datagram is that key
 * and then a message as a frame holds it, without the length:
 *
 * <pre>
 *   u64 key   the session's, from its DATAGRAM_OFFER
 *   u8  type
 *   ... payload
 * </pre>
 *
 * The client sends DATAGRAM_PROBEs, which are sent straight back, and once one returns it says so
 * with DATAGRAM_PATH: from then on the session's realtime messages go to it as datagrams. A client
 * that datagrams do not reach (a firewall, a server whose UDP port is closed) never says so, and
 * is sent them over its TCP connection instead, as it sends its own; see
 * {@link HydraSession#sendRealtime}.</li>
 * </ul>
 *
 * A datagram is taken only if its key is a session's and it comes from the address that session's
 * TCP connection does; any other is dropped without an answer, and a probe's answer is no longer
 * than the probe, so the port cannot be used to flood anyone else. The port a session's datagrams
 * come from may change (a NAT may move it): the latest good one is where the session is sent to.
 *
 * <b>Threads.</b> Everything here runs on this thread except {@link #wake}, {@link #sendDatagram},
 * {@link #forget} and {@link #shutdown}, which any thread may call. Sockets never block: what a
 * client is sent waits in its session's queues, and a client that does not read holds up nobody.
 */
public final class NetServer extends Thread
{
    /** For the datagram port: no UDP at all, and realtime channels travel over TCP. */
    public static final int NO_DATAGRAMS = -1;

    /** How long a client has to say HELLO. */
    private static final long HELLO_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);
    /** Connections that have not said HELLO yet at once; more are turned away. */
    private static final int MAX_HANDSHAKING = 32;
    /** The bytes read or written at once. */
    private static final int BUFFER = 64 * 1024;
    /** A datagram's key and type. */
    private static final int DATAGRAM_HEADER = 9;
    private static final int MAX_DATAGRAM = DATAGRAM_HEADER + Channels.MAX_REALTIME_PAYLOAD;
    /** Datagrams taken before the connections get a turn again. */
    private static final int DATAGRAMS_PER_TURN = 256;
    /** The most probes one session is answered in a second; a client sends four at most. */
    static final int MAX_PROBES_PER_SECOND = 20;
    /** The DATAGRAM_PATH payload read; a later client's may be longer. */
    private static final int MAX_PATH_PAYLOAD = 16;

    private static final SecureRandom RANDOM = new SecureRandom();
    /** Each sending thread's datagram, so that none is allocated for a voice frame. */
    private static final ThreadLocal<ByteBuffer> DATAGRAM_OUT = ThreadLocal.withInitial(() -> ByteBuffer.allocate(MAX_DATAGRAM));

    /** One TCP connection: a client's, from before its HELLO until it ends. */
    final class Link implements FrameDecoder.Sink
    {
        final SocketChannel socket;
        final SocketAddress remote;
        final long openedNanos = System.nanoTime();
        private final FrameDecoder decoder = new FrameDecoder(ChannelProtocol.MAX_FRAME);
        private SelectionKey key;
        /** The session, once the HELLO's token was accepted. */
        private HydraSession session;
        /** What the socket did not take of an earlier write. */
        private ByteBuffer unsent;
        /** The frame that did not fit the last write. */
        private byte[] held;
        /** The tracker was told this connection's session ended. */
        private boolean detached;

        Link(SocketChannel socket) throws IOException
        {
            this.socket = socket;
            this.remote = socket.getRemoteAddress();
        }

        /** The address the client connects from; its datagrams must come from it too. */
        InetAddress address()
        {
            return remote instanceof InetSocketAddress ? ((InetSocketAddress) remote).getAddress() : null;
        }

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
            Channels.Channel channel = tracker.channels().get(type);
            // A later client's message this server does not know: skipped.
            return channel == null ? -1 : channel.maxPayload;
        }

        @Override
        public void message(int type, byte[] payload) throws IOException
        {
            if (session == null)
            {
                welcome(this, payload);
            } else if (type == ChannelProtocol.DATAGRAM_PATH) {
                session.setDatagramPath(payload.length > 0 && payload[0] == ChannelProtocol.PATH_DATAGRAMS);
            } else {
                Channels.Channel channel = tracker.channels().get(type);
                if (channel != null) channel.handler.handle(session, new Wire.Frame(type, payload));
            }
        }

        /**
         * Writes what the session has waiting, as many frames at once as fit `scratch`. False when
         * the socket took no more, and the rest waits for it.
         */
        private boolean write(ByteBuffer scratch) throws IOException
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
                    // Larger than the buffer (an emote's clip): written from where it is.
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

    private final ConnectionTracker tracker;
    private final Selector selector;
    private final ServerSocketChannel acceptor;
    /** The one UDP socket, or null without UDP. */
    private final DatagramChannel datagrams;
    private final int datagramPort;
    /** Sessions with something to write, or that ended; see {@link #wake}. */
    private final Queue<HydraSession> wanting = new ConcurrentLinkedQueue<>();
    /** The sessions datagrams may come for, by their key. */
    private final Map<Long, HydraSession> byKey = new ConcurrentHashMap<>();
    /** Connections that have not said HELLO yet, oldest first. */
    private final ArrayDeque<Link> handshaking = new ArrayDeque<>();
    private final ByteBuffer readBuffer = ByteBuffer.allocateDirect(BUFFER);
    private final ByteBuffer writeBuffer = ByteBuffer.allocateDirect(BUFFER);
    private final ByteBuffer datagramIn = ByteBuffer.allocateDirect(MAX_DATAGRAM + 1);
    private volatile boolean stopped;

    /** Listens for TCP connections alone: realtime channels travel over them too. */
    public NetServer(String host, int port, ConnectionTracker tracker) throws IOException
    {
        this(host, port, NO_DATAGRAMS, tracker);
    }

    /**
     * Listens on `host`:`port` for TCP connections, and on `datagramPort` for datagrams unless that
     * is {@link #NO_DATAGRAMS}; 0 for either takes any free port. Fails if the TCP port cannot be
     * had. If only the UDP port cannot, it says so and goes on without.
     */
    public NetServer(String host, int port, int datagramPort, ConnectionTracker tracker) throws IOException
    {
        super("hydra-net");
        setDaemon(true);
        this.tracker = tracker;
        selector = Selector.open();
        ServerSocketChannel acceptor = null;
        try
        {
            acceptor = ServerSocketChannel.open();
            acceptor.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            acceptor.bind(address(host, port));
            acceptor.configureBlocking(false);
            acceptor.register(selector, SelectionKey.OP_ACCEPT);
        } catch (IOException e) {
            close(acceptor);
            selector.close();
            throw e;
        }
        this.acceptor = acceptor;
        this.datagrams = datagramPort == NO_DATAGRAMS ? null : openDatagrams(host, datagramPort);
        this.datagramPort = datagrams == null ? 0 : ((InetSocketAddress) datagrams.getLocalAddress()).getPort();
    }

    private static InetSocketAddress address(String host, int port)
    {
        return host == null || host.isEmpty() || host.equals("*") || host.equals("0.0.0.0")
                ? new InetSocketAddress(port) : new InetSocketAddress(host, port);
    }

    private DatagramChannel openDatagrams(String host, int port)
    {
        DatagramChannel channel = null;
        try
        {
            channel = DatagramChannel.open();
            channel.bind(address(host, port));
            channel.configureBlocking(false);
            // Many voices leave by this one socket.
            channel.setOption(StandardSocketOptions.SO_SNDBUF, 1 << 20);
            channel.setOption(StandardSocketOptions.SO_RCVBUF, 1 << 20);
            channel.register(selector, SelectionKey.OP_READ);
            return channel;
        } catch (IOException e) {
            close(channel);
            System.err.println("[HydraProtocol] Cannot open UDP port " + port + " (" + e + "); voices will travel over TCP");
            return null;
        }
    }

    public SocketAddress getLocalAddress()
    {
        try
        {
            return acceptor.getLocalAddress();
        } catch (IOException e) {
            return null;
        }
    }

    public int getLocalPort()
    {
        SocketAddress address = getLocalAddress();
        return address instanceof InetSocketAddress ? ((InetSocketAddress) address).getPort() : 0;
    }

    /** The UDP port clients are offered, or 0 without UDP. */
    public int getDatagramPort()
    {
        return datagramPort;
    }

    @Override
    public void run()
    {
        try
        {
            while (!stopped)
            {
                try
                {
                    turn();
                } catch (RuntimeException e) {
                    // A fault in one turn must not end every player's channel.
                    e.printStackTrace(System.err);
                }
            }
        } catch (IOException e) {
            if (!stopped) e.printStackTrace(System.err);
        } finally {
            closeAll();
        }
    }

    /** Waits for something to do, and does it. */
    private void turn() throws IOException
    {
        // Only a connection that has yet to say HELLO needs the clock.
        if (handshaking.isEmpty()) selector.select();
        else selector.select(1000);
        for (Iterator<SelectionKey> keys = selector.selectedKeys().iterator(); keys.hasNext(); )
        {
            SelectionKey key = keys.next();
            keys.remove();
            if (!key.isValid()) continue;
            Object link = key.attachment();
            if (link != null) serve((Link) link, key);
            else if (key.channel() == acceptor) accept();
            else receiveDatagrams();
        }
        for (HydraSession session; (session = wanting.poll()) != null; )
        {
            session.scheduled.set(false);
            if (session.isClosed()) detach(session.link);
            else flush(session.link);
        }
        long now = System.nanoTime();
        for (Link oldest; (oldest = handshaking.peek()) != null && now - oldest.openedNanos > HELLO_TIMEOUT_NANOS; )
            drop(oldest, new IOException("no HELLO"));
    }

    private void accept()
    {
        while (true)
        {
            SocketChannel socket;
            try
            {
                socket = acceptor.accept();
            } catch (IOException e) {
                if (!stopped) e.printStackTrace(System.err);
                return;
            }
            if (socket == null) return;
            if (handshaking.size() >= MAX_HANDSHAKING)
            {
                close(socket);
                continue;
            }
            try
            {
                socket.configureBlocking(false);
                // Messages are small and go when they are written.
                socket.setOption(StandardSocketOptions.TCP_NODELAY, true);
                socket.setOption(StandardSocketOptions.SO_KEEPALIVE, true);
                Link link = new Link(socket);
                link.key = socket.register(selector, SelectionKey.OP_READ, link);
                handshaking.add(link);
            } catch (IOException e) {
                close(socket);
            }
        }
    }

    private void serve(Link link, SelectionKey key)
    {
        try
        {
            if (key.isReadable())
            {
                readBuffer.clear();
                if (link.socket.read(readBuffer) < 0)
                {
                    drop(link, null);
                    return;
                }
                readBuffer.flip();
                link.decoder.feed(readBuffer, link);
            }
            if (key.isValid() && key.isWritable()) flush(link);
        } catch (IOException e) {
            drop(link, e);
        } catch (CancelledKeyException e) {
            drop(link, null);
        } catch (RuntimeException e) {
            e.printStackTrace(System.err);
            drop(link, new IOException(e.toString()));
        }
    }

    /** The first message of a connection, its HELLO: the session of the player whose token it brings. */
    private void welcome(Link link, byte[] hello) throws IOException
    {
        String token = Wire.readString(new DataInputStream(new ByteArrayInputStream(hello)), ChannelProtocol.MAX_TOKEN);
        ChannelPlayer player = tracker.tokens().claim(token);
        if (player == null) throw new IOException("unknown or expired token");
        long key = 0;
        HydraSession session;
        if (datagrams == null)
        {
            session = new HydraSession(player, this, link, 0);
        } else {
            do
            {
                key = RANDOM.nextLong();
                session = new HydraSession(player, this, link, key);
            } while (key == 0 || byKey.putIfAbsent(key, session) != null);
        }
        link.session = session;
        handshaking.remove(link);
        System.out.println("[HydraProtocol] Channel open for " + player.getName());
        tracker.attach(session);
        if (datagrams != null) session.send(ChannelProtocol.datagramOffer(key, datagramPort));
    }

    /** Writes what `link`'s session has waiting, and asks to be told when the socket takes more. */
    private void flush(Link link)
    {
        if (link.session == null || link.session.isClosed()) return;
        try
        {
            int ops = link.write(writeBuffer) ? SelectionKey.OP_READ : SelectionKey.OP_READ | SelectionKey.OP_WRITE;
            if (link.key.interestOps() != ops) link.key.interestOps(ops);
        } catch (IOException e) {
            drop(link, e);
        } catch (CancelledKeyException e) {
            drop(link, null);
        }
    }

    /** Ends a connection, saying why if it did not simply close. */
    private void drop(Link link, IOException cause)
    {
        HydraSession session = link.session;
        if (session == null)
        {
            handshaking.remove(link);
            if (cause != null)
                System.out.println("[HydraProtocol] Channel for " + link.remote + " ended: " + cause.getMessage());
            close(link.socket);
            return;
        }
        if (cause != null && !session.isClosed())
            System.out.println("[HydraProtocol] Channel for " + session.getPlayer().getName() + " ended: " + cause.getMessage());
        detach(link);
        session.close();
    }

    /** Tells the tracker, once, that `link`'s session is over. */
    private void detach(Link link)
    {
        if (link.detached) return;
        link.detached = true;
        tracker.detach(link.session);
    }

    private void receiveDatagrams()
    {
        for (int taken = 0; taken < DATAGRAMS_PER_TURN; taken++)
        {
            datagramIn.clear();
            SocketAddress from;
            try
            {
                from = datagrams.receive(datagramIn);
            } catch (IOException e) {
                return;
            }
            if (from == null) return;
            datagramIn.flip();
            try
            {
                datagram(from, datagramIn);
            } catch (IOException | RuntimeException e) {
                // Whoever sent it, a bad datagram is only lost.
            }
        }
    }

    /** One datagram: dropped without a word unless it is a session's, from where that session is. */
    private void datagram(SocketAddress from, ByteBuffer in) throws IOException
    {
        if (in.remaining() < DATAGRAM_HEADER || !(from instanceof InetSocketAddress)) return;
        HydraSession session = byKey.get(in.getLong());
        if (session == null || session.isClosed()) return;
        if (!((InetSocketAddress) from).getAddress().equals(session.link.address())) return;
        int type = in.get() & 0xFF;
        if (type == ChannelProtocol.DATAGRAM_PROBE)
        {
            if (in.remaining() != ChannelProtocol.PROBE_BYTES || !session.probes.allow(System.nanoTime())) return;
            session.setDatagramAddress(from);
            // Sent back as it came: the client knows datagrams pass both ways.
            in.position(0);
            datagrams.send(in, from);
            return;
        }
        Channels.Channel channel = tracker.channels().get(type);
        if (channel == null || channel.delivery != Channels.Delivery.REALTIME || in.remaining() > channel.maxPayload) return;
        session.setDatagramAddress(from);
        byte[] payload = new byte[in.remaining()];
        in.get(payload);
        channel.handler.handle(session, new Wire.Frame(type, payload));
    }

    /**
     * Sends the message in `frame` (a whole frame, as {@link Wire} writes it) as a datagram for the
     * session whose key is `key`, to `to`. Never blocks; false if it could not be sent.
     */
    boolean sendDatagram(long key, byte[] frame, SocketAddress to)
    {
        ByteBuffer out = DATAGRAM_OUT.get();
        int message = frame.length - 4;
        if (datagrams == null || message < 1 || message > MAX_DATAGRAM - 8) return false;
        out.clear();
        out.putLong(key);
        out.put(frame, 4, message);
        out.flip();
        try
        {
            return datagrams.send(out, to) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** `session` has something to write, or ended: this thread sees to it. Any thread may call. */
    void wake(HydraSession session)
    {
        if (!session.scheduled.compareAndSet(false, true)) return;
        wanting.add(session);
        if (Thread.currentThread() != this) selector.wakeup();
    }

    /** `session` was closed: its connection goes at once, and this thread tells the tracker. Any thread may call. */
    void forget(HydraSession session)
    {
        if (session.datagramKey != 0) byKey.remove(session.datagramKey, session);
        close(session.link.socket);
        wake(session);
    }

    /** Stops listening and closes every connection. Returns once the ports are free again. */
    public void shutdown()
    {
        stopped = true;
        if (getState() == State.NEW)
        {
            closeAll();
            return;
        }
        selector.wakeup();
        if (Thread.currentThread() == this) return;
        try
        {
            join(TimeUnit.SECONDS.toMillis(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeAll()
    {
        try
        {
            for (SelectionKey key : selector.keys()) close(key.channel());
            selector.close();
        } catch (IOException | RuntimeException ignored) {
        }
        close(acceptor);
        close(datagrams);
    }

    private static void close(Channel channel)
    {
        if (channel == null) return;
        try
        {
            channel.close();
        } catch (IOException ignored) {
        }
    }
}
