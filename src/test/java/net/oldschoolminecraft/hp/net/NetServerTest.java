package net.oldschoolminecraft.hp.net;

import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.VoiceProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;
import net.oldschoolminecraft.hp.relay.ConnectionTracker;
import net.oldschoolminecraft.hp.testing.Client;
import net.oldschoolminecraft.hp.testing.ClientMessages;
import net.oldschoolminecraft.hp.testing.FakePlayer;
import net.oldschoolminecraft.hp.testing.Golden;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** The network thread: frames however they arrive, clients that do not read, and no thread per player. */
class NetServerTest
{
    ConnectionTracker tracker;
    NetServer server;
    final List<Client> clients = new ArrayList<>();

    @BeforeEach
    void start() throws IOException
    {
        tracker = new ConnectionTracker(30, TimeUnit.SECONDS);
        server = new NetServer("127.0.0.1", 0, 0, tracker);
        server.start();
    }

    @AfterEach
    void stop()
    {
        for (Client client : clients) client.close();
        tracker.closeAll();
        server.shutdown();
    }

    Client connect(String name, int entityId) throws Exception
    {
        FakePlayer player = new FakePlayer(name, entityId);
        Client client = new Client(server.getLocalPort(), tracker.tokens().issue(player));
        clients.add(client);
        assertEquals(ChannelProtocol.WELCOME, client.next().type);
        assertEquals(ChannelProtocol.DATAGRAM_OFFER, client.next().type);
        await(() -> tracker.isConnected(name), name + " never connected");
        return client;
    }

    interface Condition
    {
        boolean holds() throws Exception;
    }

    static void await(Condition condition, String otherwise) throws Exception
    {
        long deadline = System.currentTimeMillis() + 5000;
        while (!condition.holds())
        {
            assertTrue(System.currentTimeMillis() < deadline, otherwise);
            Thread.sleep(10);
        }
    }

    static int hydraThreads()
    {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet())
            if (thread.isAlive() && thread.getName().startsWith("hydra-")) count++;
        return count;
    }

    /** Collects what a decoder hands on, as "type:payload" in hex. */
    static final class Collected implements FrameDecoder.Sink
    {
        final List<String> messages = new ArrayList<>();

        public int limit(int type)
        {
            // 0x7E is nobody's and is skipped; the rest may carry eight bytes.
            return type == 0x7E ? -1 : 8;
        }

        public void message(int type, byte[] payload)
        {
            messages.add(Integer.toHexString(type) + ":" + Golden.hex(payload));
        }
    }

    @Test
    void framesAreCutTheSameHoweverTheyArrive() throws IOException
    {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.write(new Wire.Writer(0x11).toFrame());
        stream.write(new Wire.Writer(0x05).writeInt(7).writeByte(1).toFrame());
        stream.write(new Wire.Writer(0x7E).writeBytes(new byte[300]).toFrame());
        stream.write(new Wire.Writer(0x07).writeInt(-2).toFrame());
        stream.write(new Wire.Writer(0x11).toFrame());
        byte[] bytes = stream.toByteArray();
        List<String> expected = Arrays.asList("11:", "5:0000000701", "7:fffffffe", "11:");

        // Whole, a byte at a time, and cut in two at every place.
        for (int cut = 0; cut <= bytes.length; cut++)
        {
            Collected sink = new Collected();
            FrameDecoder decoder = new FrameDecoder(1024);
            decoder.feed(ByteBuffer.wrap(bytes, 0, cut), sink);
            decoder.feed(ByteBuffer.wrap(bytes, cut, bytes.length - cut), sink);
            assertEquals(expected, sink.messages, "cut at " + cut);
        }
        Collected sink = new Collected();
        FrameDecoder decoder = new FrameDecoder(1024);
        for (byte b : bytes) decoder.feed(ByteBuffer.wrap(new byte[] { b }), sink);
        assertEquals(expected, sink.messages);

        // No frame is empty, longer than the connection takes, or longer than its channel does.
        assertThrows(IOException.class, () -> new FrameDecoder(1024).feed(ByteBuffer.wrap(new byte[] { 0, 0, 0, 0, 0 }), new Collected()));
        assertThrows(IOException.class, () -> new FrameDecoder(1024).feed(ByteBuffer.wrap(new byte[] { 0, 0, 4, 1, 0x7E }), new Collected()));
        assertThrows(IOException.class, () -> new FrameDecoder(1024).feed(
                ByteBuffer.wrap(new Wire.Writer(0x05).writeBytes(new byte[9]).toFrame()), new Collected()));
    }

    /** A HELLO that dribbles in, and three messages in one packet with one of a later version between. */
    @Test
    void aConnectionsBytesNeedNotComeFrameByFrame() throws Exception
    {
        Client bob = connect("Bob", 2);
        FakePlayer alice = new FakePlayer("Alice", 1);
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
        socket.setTcpNoDelay(true);
        try
        {
            OutputStream out = socket.getOutputStream();
            for (byte b : ClientMessages.hello(tracker.tokens().issue(alice)))
            {
                out.write(b);
                out.flush();
                Thread.sleep(2);
            }
            await(() -> tracker.isConnected("Alice"), "Alice never connected");
            tracker.visibility().setSeenBy(tracker.session("Alice"), Collections.singletonList(tracker.session("Bob")));

            ByteArrayOutputStream together = new ByteArrayOutputStream();
            together.write(ClientMessages.emotePlay("wave", "{}"));
            together.write(new Wire.Writer(0x7E).writeBytes(new byte[100_000]).toFrame());
            together.write(ClientMessages.emoteStop());
            out.write(together.toByteArray());
            out.flush();
            assertEquals(ChannelProtocol.EMOTE_PLAY, bob.next().type);
            assertEquals(ChannelProtocol.EMOTE_STOP, bob.next().type);
        } finally {
            socket.close();
        }
    }

    @Test
    void aMessageLongerThanItsChannelTakesEndsTheConnection() throws Exception
    {
        Client alice = connect("Alice", 1);
        alice.send(new Wire.Writer(ChannelProtocol.PET_STATE).writeBytes(new byte[4096]).toFrame());
        assertNull(alice.next(), "the channel is closed");
        await(() -> !tracker.isConnected("Alice"), "Alice's channel never ended");
    }

    /**
     * A client that stops reading holds up nobody: what it is sent waits in its session, the others
     * are sent theirs at once, and when it reads again it gets every frame, whole and in order.
     */
    @Test
    void aClientThatDoesNotReadHoldsUpNobody() throws Exception
    {
        Client slow = connect("Slow", 1);
        Client quick = connect("Quick", 2);
        int frames = 40;
        int size = 200 * 1024;
        for (int i = 0; i < frames; i++)
        {
            byte[] big = new byte[size];
            Arrays.fill(big, (byte) i);
            tracker.session("Slow").send(new Wire.Writer(0x7D).writeInt(i).writeBytes(big).toFrame());
        }
        long began = System.nanoTime();
        tracker.session("Quick").send(ChannelProtocol.ping(5));
        assertEquals(ChannelProtocol.PING, quick.next().type);
        assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(1), "the quick client waited behind the slow one");
        // Voices for it go ahead of what waits, and it is never owed more than the newest few of
        // them: the oldest are lost as more come.
        Thread.sleep(300);
        int spoken = HydraSession.REALTIME_LIMIT + 10;
        for (int i = 0; i < spoken; i++)
            tracker.session("Slow").sendRealtime(VoiceProtocol.frameOf(9, i, 0, new byte[] { 1 }, 0, 1));

        int next = 0;
        int voices = 0;
        slow.setReadTimeout(5000);
        while (true)
        {
            Wire.Frame frame;
            try
            {
                frame = slow.next();
            } catch (java.net.SocketTimeoutException e) {
                break;
            }
            assertNotNull(frame, "the slow client's channel ended");
            if (frame.type == ChannelProtocol.VOICE)
            {
                voices++;
                continue;
            }
            assertEquals(0x7D, frame.type);
            assertEquals(next, frame.body().readInt(), "frames arrive in the order sent");
            assertEquals(size + 4, frame.payload.length);
            for (int at = 4; at < frame.payload.length; at += 4099)
                assertEquals((byte) next, frame.payload[at], "frame " + next + " arrived whole");
            // Everything is here once the last has come; a late voice would follow at once.
            if (++next == frames) slow.setReadTimeout(300);
        }
        assertEquals(frames, next);
        assertTrue(voices > 0, "no voice came");
        assertEquals(spoken, voices + tracker.session("Slow").realtimeFramesDropped(), "every voice came or was counted lost");
    }

    /** One thread for every player: twenty channels are served by the thread that served none. */
    @Test
    void noPlayerHasAThread() throws Exception
    {
        int before = hydraThreads();
        assertEquals(1, before, "the network thread, and no other");
        List<Client> twenty = new ArrayList<>();
        for (int i = 0; i < 20; i++) twenty.add(connect("Player" + i, 100 + i));
        for (int i = 0; i < 20; i++)
            tracker.visibility().setSeenBy(tracker.session("Player" + i), tracker.sessions());
        twenty.get(0).send(ClientMessages.emotePlay("wave", "{}"));
        for (int i = 1; i < 20; i++) assertEquals(ChannelProtocol.EMOTE_PLAY, twenty.get(i).next().type);
        assertEquals(before, hydraThreads(), "threads with twenty players connected");

        for (Client client : twenty) client.close();
        await(() -> tracker.sessionCount() == 0, "the channels never ended");
        assertEquals(before, hydraThreads());
    }

    /** Shutting down frees the ports at once, so that a reload can listen on them again. */
    @Test
    void shuttingDownFreesThePort() throws Exception
    {
        Client alice = connect("Alice", 1);
        int port = server.getLocalPort();
        server.shutdown();
        assertNull(alice.next(), "the client's connection is closed");
        assertFalse(server.isAlive());
        assertEquals(0, hydraThreads());
        try (ServerSocket again = new ServerSocket(port, 1, InetAddress.getLoopbackAddress()))
        {
            assertEquals(port, again.getLocalPort());
        }
    }

    /** A reliable channel of a feature's own, and removing it again. */
    @Test
    void channelsAreRegisteredAndRemoved() throws Exception
    {
        List<String> got = Collections.synchronizedList(new ArrayList<>());
        tracker.channels().register(0x70, Channels.Delivery.RELIABLE, 64,
                (session, message) -> got.add(session.getPlayer().getName() + " " + Wire.readString(message.body(), 32)));
        assertThrows(IllegalStateException.class, () -> tracker.channels().register(0x70, Channels.Delivery.RELIABLE, 64, (s, m) -> { }));
        assertThrows(IllegalArgumentException.class, () -> tracker.channels().register(ChannelProtocol.HELLO, Channels.Delivery.RELIABLE, 64, (s, m) -> { }));
        assertThrows(IllegalArgumentException.class,
                () -> tracker.channels().register(0x72, Channels.Delivery.REALTIME, Channels.MAX_REALTIME_PAYLOAD + 1, (s, m) -> { }));

        Client alice = connect("Alice", 1);
        alice.send(new Wire.Writer(0x70).writeString("hi", 32).toFrame());
        await(() -> got.size() == 1, "the channel's message never came");
        assertEquals(Collections.singletonList("Alice hi"), got);

        tracker.channels().unregister(0x70);
        alice.send(new Wire.Writer(0x70).writeString("again", 32).toFrame());
        alice.send(ClientMessages.clientStatus("Tester", "1", 0));
        await(() -> tracker.session("Alice").getClient() != null, "the next message never came");
        assertEquals(1, got.size(), "a removed channel's messages are skipped");
    }
}
