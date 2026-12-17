package net.oldschoolminecraft.hp;

import net.oldschoolminecraft.tcpmodem.MultiplexerConfig;
import net.oldschoolminecraft.tcpmodem.SocketMultiplexer;
import net.oldschoolminecraft.tcpmodem.VirtualStream;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Accepts the channel connections Hydra clients open after Packet252EstablishConnection: runs the
 * TCPModem handshake, checks the client's token, and then reads its frames for as long as it stays
 * connected. Each connection has its own thread; nothing here touches the server thread.
 */
public class ConnectionListener extends Thread
{
    /** How long a client has to open its stream and say HELLO. */
    private static final long HELLO_TIMEOUT_MILLIS = 10_000;
    /** Connections still in their handshake at once; more are turned away. */
    private static final int MAX_HANDSHAKING = 32;

    static final MultiplexerConfig MULTIPLEXER_CONFIG = MultiplexerConfig.builder()
            .handshakeTimeoutMillis(5_000)
            .maxConcurrentStreams(4)
            .build();

    private final ServerSocket serverSocket;
    private final ConnectionTracker tracker;
    private final Semaphore handshaking = new Semaphore(MAX_HANDSHAKING);

    public ConnectionListener(String host, int port, ConnectionTracker tracker) throws IOException
    {
        super("hydra-listener");
        setDaemon(true);
        this.tracker = tracker;
        serverSocket = new ServerSocket();
        try
        {
            serverSocket.setReuseAddress(true);
            serverSocket.bind(host == null || host.isEmpty() || host.equals("*") || host.equals("0.0.0.0")
                    ? new InetSocketAddress(port) : new InetSocketAddress(host, port));
        } catch (IOException ex) {
            serverSocket.close();
            throw ex;
        }
    }

    public SocketAddress getLocalAddress()
    {
        return serverSocket.getLocalSocketAddress();
    }

    public int getLocalPort()
    {
        return serverSocket.getLocalPort();
    }

    public void run()
    {
        while (!serverSocket.isClosed())
        {
            Socket socket;
            try
            {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (!serverSocket.isClosed()) e.printStackTrace(System.err);
                continue;
            }
            if (!handshaking.tryAcquire())
            {
                closeQuietly(socket);
                continue;
            }
            Thread worker = new Thread(() -> serve(socket), "hydra-connection-" + socket.getRemoteSocketAddress());
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void serve(Socket socket)
    {
        HydraSession session = null;
        SocketMultiplexer multiplexer = null;
        try
        {
            DataInputStream in;
            try
            {
                // The multiplexer owns the socket from here and closes it on any failure.
                multiplexer = new SocketMultiplexer(socket, MULTIPLEXER_CONFIG);
                VirtualStream stream = multiplexer.acceptStream(HELLO_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                if (stream == null) throw new IOException("no stream opened");
                stream.setReadTimeout((int) HELLO_TIMEOUT_MILLIS);
                in = new DataInputStream(new BufferedInputStream(stream.getInputStream()));
                ChannelPlayer player = readHello(in);
                stream.setReadTimeout(0);
                session = new HydraSession(player, multiplexer, stream);
                System.out.println("[HydraProtocol] Channel open for " + player.getName());
            } finally {
                handshaking.release();
            }
            tracker.attach(session);
            startVoiceAcceptor(multiplexer, session);
            Wire.Frame frame;
            while ((frame = Wire.readFrame(in, ChannelProtocol.MAX_FRAME)) != null && !session.isClosed())
                tracker.handle(session, frame);
        } catch (IOException e) {
            String who = session != null ? session.getPlayer().getName() : String.valueOf(socket.getRemoteSocketAddress());
            if (session == null || !session.isClosed())
                System.out.println("[HydraProtocol] Channel for " + who + " ended: " + e.getMessage());
        } finally {
            close(socket, multiplexer, session);
        }
    }

    /** The channel's first frame, its HELLO: the player whose token it brings. */
    private ChannelPlayer readHello(DataInputStream in) throws IOException
    {
        Wire.Frame hello = Wire.readFrame(in, ChannelProtocol.MAX_HELLO_FRAME);
        if (hello == null || hello.type != ChannelProtocol.HELLO) throw new IOException("expected HELLO");
        ChannelPlayer player = tracker.tokens().claim(Wire.readString(hello.body(), ChannelProtocol.MAX_TOKEN));
        if (player == null) throw new IOException("unknown or expired token");
        return player;
    }

    /** Ends a connection as far as it got: its channel, else its multiplexer, else its socket. */
    private void close(Socket socket, SocketMultiplexer multiplexer, HydraSession session)
    {
        if (session != null)
        {
            tracker.detach(session);
            session.close();
        } else if (multiplexer != null) {
            multiplexer.close();
        } else {
            closeQuietly(socket);
        }
    }

    /** How much of the connection the voice stream gets beside the others when both have data waiting. */
    static final int VOICE_WEIGHT = 16;

    /**
     * Takes the voice streams the client opens after its channel's ({@link VoiceProtocol}), each on
     * a thread of its own, for as long as the channel is open.
     */
    private void startVoiceAcceptor(SocketMultiplexer multiplexer, HydraSession session)
    {
        Thread acceptor = new Thread(() -> {
            while (!session.isClosed())
            {
                VirtualStream stream;
                try
                {
                    stream = multiplexer.acceptStream(1, TimeUnit.SECONDS);
                } catch (IOException e) {
                    return;
                }
                if (stream == null) continue;
                Thread reader = new Thread(() -> serveVoice(session, stream),
                        "hydra-voice-" + session.getPlayer().getName());
                reader.setDaemon(true);
                reader.start();
            }
        }, "hydra-voice-accept-" + session.getPlayer().getName());
        acceptor.setDaemon(true);
        acceptor.start();
    }

    /** One voice stream: its VOICE_HELLO, then the player's voice until it ends. */
    private void serveVoice(HydraSession session, VirtualStream stream)
    {
        try
        {
            stream.setReadTimeout((int) HELLO_TIMEOUT_MILLIS);
            DataInputStream in = new DataInputStream(new BufferedInputStream(stream.getInputStream()));
            Wire.Frame hello = Wire.readFrame(in, VoiceProtocol.MAX_FRAME);
            if (hello == null || hello.type != VoiceProtocol.HELLO) throw new IOException("expected VOICE_HELLO");
            if (!tracker.voice().settings().enabled) throw new IOException("voice chat is off");
            stream.setReadTimeout(0);
            stream.setWeight(VOICE_WEIGHT);
            session.attachVoice(stream);
            Wire.Frame frame;
            while ((frame = Wire.readFrame(in, VoiceProtocol.MAX_FRAME)) != null && !session.isClosed())
            {
                // A later client's message this server does not know: skipped.
                if (frame.type != VoiceProtocol.FRAME) continue;
                tracker.relayVoice(session, VoiceProtocol.readFrame(frame));
            }
        } catch (IOException e) {
            if (!session.isClosed())
                System.out.println("[HydraProtocol] Voice for " + session.getPlayer().getName() + " ended: " + e.getMessage());
        } finally {
            stream.close();
        }
    }

    public void shutdown()
    {
        try
        {
            serverSocket.close();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket socket)
    {
        try
        {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
