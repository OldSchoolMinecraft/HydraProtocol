package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.data.VoiceSettings;
import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.net.NetServer;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.VoiceProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;
import net.oldschoolminecraft.hp.testing.Client;
import net.oldschoolminecraft.hp.testing.ClientMessages;
import net.oldschoolminecraft.hp.testing.FakePlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Voice chat: its config, and who is passed whose voice. Here every voice travels over the clients'
 * TCP connections, as it does for a client that datagrams do not reach; {@link VoiceOverUdpTest}
 * runs the same tests with the voices as datagrams.
 */
class VoiceTest
{
    /** How long a client waits for a voice before it takes it that none comes. */
    static final int QUIET_MILLIS = 300;

    /** An Oxide client with voice chat on, as the Rust client speaks. */
    static final class Talker implements AutoCloseable
    {
        final FakePlayer player;
        final Client channel;
        /** What came over the connection and was not yet asked for: voices, and everything else. */
        private final ArrayDeque<Wire.Frame> voices = new ArrayDeque<>();
        private final ArrayDeque<Wire.Frame> others = new ArrayDeque<>();
        /** The client's datagram socket, the server's UDP port and its key there; null while voices go over TCP. */
        DatagramSocket udp;
        InetSocketAddress server;
        long key;

        Talker(FakePlayer player, Client channel)
        {
            this.player = player;
            this.channel = channel;
        }

        /** Reads one frame from the connection and keeps it; false if none came in `millis`. */
        private boolean pump(int millis) throws IOException
        {
            channel.setReadTimeout(millis);
            Wire.Frame frame;
            try
            {
                frame = channel.next();
            } catch (SocketTimeoutException e) {
                return false;
            }
            if (frame == null) throw new IOException("the channel ended");
            (frame.type == ChannelProtocol.VOICE ? voices : others).add(frame);
            return true;
        }

        /** The next frame that is not a voice; a SocketTimeoutException if none comes in `millis`. */
        Wire.Frame next(int millis) throws IOException
        {
            while (others.isEmpty())
                if (!pump(millis)) throw new SocketTimeoutException("no frame in " + millis + " ms");
            return others.poll();
        }

        Wire.Frame next() throws IOException
        {
            return next(5000);
        }

        void send(byte[] frame) throws IOException
        {
            channel.send(frame);
        }

        /** Takes the server's DATAGRAM_OFFER, proves the path with a probe and says so. */
        void openDatagrams(Wire.Frame offer) throws IOException
        {
            assertEquals(ChannelProtocol.DATAGRAM_OFFER, offer.type);
            DataInputStream body = offer.body();
            key = body.readLong();
            server = new InetSocketAddress(InetAddress.getLoopbackAddress(), body.readUnsignedShort());
            udp = new DatagramSocket(0, InetAddress.getLoopbackAddress());
            udp.setSoTimeout(5000);
            byte[] probe = ClientMessages.datagram(key, ClientMessages.datagramProbe(77));
            sendDatagram(probe);
            assertArrayEquals(probe, receiveDatagram(), "a probe comes back as it was sent");
            udp.setSoTimeout(QUIET_MILLIS);
            send(ClientMessages.datagramPath(true));
        }

        void sendDatagram(byte[] datagram) throws IOException
        {
            udp.send(new DatagramPacket(datagram, datagram.length, server));
        }

        byte[] receiveDatagram() throws IOException
        {
            DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
            udp.receive(packet);
            return Arrays.copyOf(packet.getData(), packet.getLength());
        }

        /** Says a frame of voice the way this client's voices travel. */
        void speak(int seq, byte... opus) throws IOException
        {
            byte[] frame = ClientMessages.voiceFrame(seq, 0, opus);
            if (udp != null) sendDatagram(ClientMessages.datagram(key, frame));
            else send(frame);
        }

        /** The next voice frame this client is sent, or null if none comes in a moment. */
        Wire.Frame heard() throws IOException
        {
            if (udp == null)
            {
                while (voices.isEmpty())
                    if (!pump(QUIET_MILLIS)) return null;
                return voices.poll();
            }
            byte[] datagram;
            try
            {
                datagram = receiveDatagram();
            } catch (SocketTimeoutException e) {
                return null;
            }
            DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(datagram));
            assertEquals(key, in.readLong(), "a datagram for this client starts with its key");
            int type = in.readUnsignedByte();
            byte[] payload = new byte[in.available()];
            in.readFully(payload);
            return new Wire.Frame(type, payload);
        }

        public void close()
        {
            if (udp != null) udp.close();
            channel.close();
        }
    }

    ConnectionTracker tracker;
    NetServer listener;
    final List<Talker> talkers = new ArrayList<>();

    /** Whether the server has a UDP port and the clients' voices go by it. */
    boolean datagrams()
    {
        return false;
    }

    @BeforeEach
    void start() throws IOException
    {
        tracker = new ConnectionTracker(30, TimeUnit.SECONDS);
        tracker.voice().setSettings(new VoiceSettings(true, 48, 24000));
        listener = new NetServer("127.0.0.1", 0, datagrams() ? 0 : NetServer.NO_DATAGRAMS, tracker);
        listener.start();
    }

    @AfterEach
    void stop()
    {
        for (Talker talker : talkers) talker.close();
        listener.shutdown();
        tracker.closeAll();
    }

    HydraSession session(String name)
    {
        for (HydraSession session : tracker.sessions())
            if (session.getPlayer().getName().equals(name)) return session;
        return fail(name + " has no channel");
    }

    static void assertVoiceConfig(Wire.Frame frame, boolean maySpeak, int range, int bitrate) throws IOException
    {
        assertEquals(ChannelProtocol.VOICE_CONFIG, frame.type);
        DataInputStream body = frame.body();
        assertEquals(ChannelProtocol.VOICE_VERSION, body.readUnsignedByte());
        int flags = body.readUnsignedByte();
        assertEquals(ChannelProtocol.VOICE_AVAILABLE, flags & ChannelProtocol.VOICE_AVAILABLE);
        assertEquals(maySpeak, (flags & ChannelProtocol.VOICE_MAY_SPEAK) != 0);
        assertEquals(range, body.readUnsignedShort());
        assertEquals(bitrate, body.readInt());
        assertEquals(VoiceProtocol.FRAME_MILLIS, body.readUnsignedByte());
    }

    /** Joins as an Oxide client with voice chat on and its voice stream open, allowed to speak. */
    Talker join(String name, int entityId) throws Exception
    {
        FakePlayer player = new FakePlayer(name, entityId);
        Client client = new Client(listener.getLocalPort(), tracker.tokens().issue(player));
        Talker talker = new Talker(player, client);
        talkers.add(talker);
        assertEquals(ChannelProtocol.WELCOME, talker.next().type);
        // Nobody may speak before the plugin says so.
        assertVoiceConfig(talker.next(), false, 48, 24000);
        if (datagrams()) talker.openDatagrams(talker.next());
        long deadline = System.currentTimeMillis() + 5000;
        while (!tracker.isConnected(name))
        {
            assertTrue(System.currentTimeMillis() < deadline, name + " never connected");
            Thread.sleep(10);
        }
        tracker.voice().setMaySpeak(session(name), true);
        assertVoiceConfig(talker.next(), true, 48, 24000);
        talker.send(ClientMessages.voiceState(true));
        deadline = System.currentTimeMillis() + 5000;
        while (!tracker.voice().isListening(session(name)) || session(name).usesDatagrams() != datagrams())
        {
            assertTrue(System.currentTimeMillis() < deadline, name + " never turned voice chat on");
            Thread.sleep(10);
        }
        return talker;
    }

    static void assertHeard(Wire.Frame frame, int entityId, int seq, byte... opus) throws IOException
    {
        assertNotNull(frame, "a voice frame");
        assertEquals(ChannelProtocol.VOICE, frame.type);
        DataInputStream body = frame.body();
        assertEquals(entityId, body.readInt());
        assertEquals(seq, body.readUnsignedShort());
        assertEquals(0, body.readUnsignedByte());
        byte[] packet = new byte[body.available()];
        body.readFully(packet);
        assertArrayEquals(opus, packet);
    }

    @Test
    void framesRoundTrip() throws IOException
    {
        byte[] client = ClientMessages.voiceFrame(65535, VoiceProtocol.FRAME_END, new byte[] { 1, 2, 3 });
        Wire.Frame frame = Wire.readFrame(new java.io.ByteArrayInputStream(client), ChannelProtocol.MAX_FRAME);
        VoiceProtocol.Voice voice = VoiceProtocol.readFrame(frame);
        assertEquals(65535, voice.seq);
        assertEquals(VoiceProtocol.FRAME_END, voice.flags);
        assertEquals(3, voice.opusLength());

        byte[] relayed = VoiceProtocol.frameOf(-7, voice.seq, voice.flags, voice.payload, VoiceProtocol.OPUS_OFFSET, voice.opusLength());
        DataInputStream body = Wire.readFrame(new java.io.ByteArrayInputStream(relayed), ChannelProtocol.MAX_FRAME).body();
        assertEquals(-7, body.readInt());
        assertEquals(65535, body.readUnsignedShort());
        assertEquals(VoiceProtocol.FRAME_END, body.readUnsignedByte());
        assertEquals(3, body.available());

        // A frame with no packet, or too big a packet, is the client's mistake.
        assertThrows(IOException.class, () -> VoiceProtocol.readFrame(Wire.readFrame(
                new java.io.ByteArrayInputStream(new Wire.Writer(ChannelProtocol.VOICE).writeShort(1)
                        .writeBytes(new byte[] { 0 }).toFrame()), ChannelProtocol.MAX_FRAME)));
        assertThrows(IOException.class, () -> VoiceProtocol.readFrame(Wire.readFrame(
                new java.io.ByteArrayInputStream(ClientMessages.voiceFrame(1, 0, new byte[VoiceProtocol.MAX_OPUS + 1])),
                ChannelProtocol.MAX_FRAME)));
    }

    @Test
    void voicesReachTheListenersNamedAndNoOneElse() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        Talker carol = join("Carol", 3);
        tracker.voice().setListeners(session("Alice"), Arrays.asList(session("Bob"), session("Alice")));

        alice.speak(1, (byte) 10, (byte) 11);
        assertHeard(bob.heard(), 1, 1, (byte) 10, (byte) 11);
        assertNull(carol.heard(), "Carol is out of range");
        assertNull(alice.heard(), "nobody hears themselves");

        // Bob is not near Alice's listeners: his voice goes nowhere.
        bob.speak(5, (byte) 1);
        assertNull(alice.heard());
        assertNull(carol.heard());
    }

    @Test
    void voiceChatOffHearsNothing() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        tracker.voice().setListeners(session("Alice"), Collections.singletonList(session("Bob")));
        tracker.voice().setListeners(session("Bob"), Collections.singletonList(session("Alice")));

        bob.send(ClientMessages.voiceState(false));
        awaitListening("Bob", false);
        alice.speak(1, (byte) 1);
        assertNull(bob.heard(), "Bob turned voice chat off");
        // And with it off, his own voice is not passed on either.
        bob.speak(1, (byte) 2);
        assertNull(alice.heard());

        bob.send(ClientMessages.voiceState(true));
        awaitListening("Bob", true);
        alice.speak(2, (byte) 3);
        assertHeard(bob.heard(), 1, 2, (byte) 3);
    }

    void awaitListening(String name, boolean listening) throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + 5000;
        while (tracker.voice().isListening(session(name)) != listening)
        {
            assertTrue(System.currentTimeMillis() < deadline);
            Thread.sleep(10);
        }
    }

    @Test
    void aMutedPlayerIsNotHeardAndIsTold() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        tracker.voice().setListeners(session("Alice"), Collections.singletonList(session("Bob")));

        tracker.voice().setMaySpeak(session("Alice"), false);
        // Alice's channel: Bob's status first (he has voice on), then her new config.
        Wire.Frame told;
        do
        {
            told = alice.next();
        } while (told.type != ChannelProtocol.VOICE_CONFIG);
        assertVoiceConfig(told, false, 48, 24000);
        alice.speak(1, (byte) 1);
        assertNull(bob.heard());

        tracker.voice().setMaySpeak(session("Alice"), true);
        alice.speak(2, (byte) 2);
        assertHeard(bob.heard(), 1, 2, (byte) 2);
    }

    @Test
    void aFloodOfVoiceIsCutShort() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        tracker.voice().setListeners(session("Alice"), Collections.singletonList(session("Bob")));
        for (int seq = 0; seq < VoiceRelay.MAX_FRAMES_PER_SECOND + 40; seq++) alice.speak(seq, (byte) seq);
        int heard = 0;
        while (bob.heard() != null) heard++;
        assertTrue(heard <= VoiceRelay.MAX_FRAMES_PER_SECOND, heard + " frames passed on in a second");
        assertTrue(heard > 0);
    }

    @Test
    void oxidePlayersWithVoiceOnAreMarked() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        alice.send(ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1", 0));
        // Bob is told Alice plays on Oxide with voice chat on.
        Wire.Frame status;
        do
        {
            status = bob.next();
        } while (status.type != ChannelProtocol.PLAYER_STATUS);
        DataInputStream body = status.body();
        assertEquals(1, body.readInt());
        assertEquals(ChannelProtocol.FLAG_OXIDE | ChannelProtocol.FLAG_VOICE, body.readInt());

        alice.send(ClientMessages.voiceState(false));
        do
        {
            status = bob.next();
        } while (status.type != ChannelProtocol.PLAYER_STATUS);
        body = status.body();
        assertEquals(1, body.readInt());
        assertEquals(ChannelProtocol.FLAG_OXIDE, body.readInt());
    }

    @Test
    void turningVoiceChatOffIsToldToEveryClient() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        tracker.voice().setListeners(session("Alice"), Collections.singletonList(session("Bob")));

        tracker.voice().setSettings(VoiceSettings.OFF);
        for (Talker talker : Arrays.asList(alice, bob))
        {
            Wire.Frame off = talker.next();
            assertEquals(ChannelProtocol.VOICE_CONFIG, off.type);
            DataInputStream body = off.body();
            assertEquals(ChannelProtocol.VOICE_VERSION, body.readUnsignedByte());
            assertEquals(0, body.readUnsignedByte(), "voice chat is no longer available, so nobody may speak");
        }
        alice.speak(1, (byte) 1);
        assertNull(bob.heard());

        // While it stays off, nothing more is said of it.
        tracker.voice().setMaySpeak(session("Alice"), false);
        tracker.voice().setMaySpeak(session("Alice"), true);
        assertThrows(SocketTimeoutException.class, () -> alice.next(QUIET_MILLIS));

        tracker.voice().setSettings(new VoiceSettings(true, 48, 24000));
        assertVoiceConfig(alice.next(), true, 48, 24000);
    }

    @Test
    void noVoiceConfigWhileVoiceChatHasAlwaysBeenOff() throws Exception
    {
        tracker.voice().setSettings(VoiceSettings.OFF);
        FakePlayer player = new FakePlayer("Dave", 4);
        Client client = new Client(listener.getLocalPort(), tracker.tokens().issue(player));
        Talker dave = new Talker(player, client);
        talkers.add(dave);
        assertEquals(ChannelProtocol.WELCOME, dave.next().type);
        // The offer of datagrams is the transport's, and says nothing of voice chat.
        if (datagrams()) assertEquals(ChannelProtocol.DATAGRAM_OFFER, dave.next().type);
        assertThrows(SocketTimeoutException.class, () -> dave.next(QUIET_MILLIS));
    }

    /**
     * The server tells a speaker when its frames go missing on the way: of the five it sent in two
     * seconds of speaking, four came.
     */
    @Test
    void lostFramesAreReportedToTheirSpeaker() throws Exception
    {
        Talker alice = join("Alice", 1);
        alice.speak(65534, (byte) 1);
        alice.speak(65535, (byte) 2);
        // 0 is lost; the count goes on past where seq wraps.
        alice.speak(1, (byte) 3);
        Thread.sleep(VoiceProtocol.REPORT_MILLIS + 100);
        alice.speak(2, (byte) 4);
        Wire.Frame report = alice.next();
        assertEquals(ChannelProtocol.VOICE_REPORT, report.type);
        assertEquals(5, report.body().readUnsignedShort(), "frames sent");
        DataInputStream body = report.body();
        body.readUnsignedShort();
        assertEquals(4, body.readUnsignedShort(), "frames that came");

        // With nothing lost, nothing is said.
        alice.speak(3, (byte) 5);
        alice.speak(4, (byte) 6);
        Thread.sleep(VoiceProtocol.REPORT_MILLIS + 100);
        alice.speak(5, (byte) 7);
        assertThrows(SocketTimeoutException.class, () -> alice.next(QUIET_MILLIS));
    }
}
