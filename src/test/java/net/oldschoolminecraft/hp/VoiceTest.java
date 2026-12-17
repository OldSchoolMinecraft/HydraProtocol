package net.oldschoolminecraft.hp;

import net.oldschoolminecraft.tcpmodem.VirtualStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Voice chat: its config, the voice stream, and who is passed whose voice. */
class VoiceTest
{
    /** An Oxide client with its voice stream open, as the Rust client opens it. */
    static final class Talker implements AutoCloseable
    {
        final ChannelTest.FakePlayer player;
        final ChannelTest.Client channel;
        VirtualStream voice;
        DataInputStream voiceIn;

        Talker(ChannelTest.FakePlayer player, ChannelTest.Client channel)
        {
            this.player = player;
            this.channel = channel;
        }

        void openVoice() throws IOException
        {
            voice = channel.mux.createStream();
            voice.setReadTimeout(300);
            voiceIn = new DataInputStream(new BufferedInputStream(voice.getInputStream()));
            sendVoiceFrame(ClientMessages.voiceHello());
        }

        void sendVoiceFrame(byte[] frame) throws IOException
        {
            voice.getOutputStream().write(frame);
            voice.getOutputStream().flush();
        }

        void speak(int seq, byte... opus) throws IOException
        {
            sendVoiceFrame(ClientMessages.voiceFrame(seq, 0, opus));
        }

        /** The next voice frame this client is sent, or null if none comes in a moment. */
        Wire.Frame heard() throws IOException
        {
            try
            {
                return Wire.readFrame(voiceIn, VoiceProtocol.MAX_FRAME);
            } catch (SocketTimeoutException e) {
                return null;
            }
        }

        public void close()
        {
            channel.close();
        }
    }

    ConnectionTracker tracker;
    ConnectionListener listener;
    final List<Talker> talkers = new ArrayList<>();

    @BeforeEach
    void start() throws IOException
    {
        tracker = new ConnectionTracker(30, TimeUnit.SECONDS);
        tracker.voice().setSettings(new VoiceSettings(true, 48, 24000));
        listener = new ConnectionListener("127.0.0.1", 0, tracker);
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
        ChannelTest.FakePlayer player = new ChannelTest.FakePlayer(name, entityId);
        ChannelTest.Client client = new ChannelTest.Client(listener.getLocalPort(), tracker.tokens().issue(player));
        Talker talker = new Talker(player, client);
        talkers.add(talker);
        assertEquals(ChannelProtocol.WELCOME, client.next().type);
        // Nobody may speak before the plugin says so.
        assertVoiceConfig(client.next(), false, 48, 24000);
        long deadline = System.currentTimeMillis() + 5000;
        while (!tracker.isConnected(name))
        {
            assertTrue(System.currentTimeMillis() < deadline, name + " never connected");
            Thread.sleep(10);
        }
        tracker.voice().setMaySpeak(session(name), true);
        assertVoiceConfig(client.next(), true, 48, 24000);
        client.send(ClientMessages.voiceState(true));
        talker.openVoice();
        deadline = System.currentTimeMillis() + 5000;
        while (!tracker.voice().isListening(session(name)) || !session(name).hasVoice())
        {
            assertTrue(System.currentTimeMillis() < deadline, name + " never opened voice");
            Thread.sleep(10);
        }
        return talker;
    }

    static void assertHeard(Wire.Frame frame, int entityId, int seq, byte... opus) throws IOException
    {
        assertNotNull(frame, "a voice frame");
        assertEquals(VoiceProtocol.FRAME, frame.type);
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
        Wire.Frame frame = Wire.readFrame(new java.io.ByteArrayInputStream(client), VoiceProtocol.MAX_FRAME);
        VoiceProtocol.Voice voice = VoiceProtocol.readFrame(frame);
        assertEquals(65535, voice.seq);
        assertEquals(VoiceProtocol.FRAME_END, voice.flags);
        assertEquals(3, voice.opusLength());

        byte[] relayed = VoiceProtocol.frameOf(-7, voice.seq, voice.flags, voice.payload, VoiceProtocol.OPUS_OFFSET, voice.opusLength());
        DataInputStream body = Wire.readFrame(new java.io.ByteArrayInputStream(relayed), VoiceProtocol.MAX_FRAME).body();
        assertEquals(-7, body.readInt());
        assertEquals(65535, body.readUnsignedShort());
        assertEquals(VoiceProtocol.FRAME_END, body.readUnsignedByte());
        assertEquals(3, body.available());

        // A frame with no packet, or too big a packet, is the client's mistake.
        assertThrows(IOException.class, () -> VoiceProtocol.readFrame(Wire.readFrame(
                new java.io.ByteArrayInputStream(new Wire.Writer(VoiceProtocol.FRAME).writeShort(1)
                        .writeBytes(new byte[] { 0 }).toFrame()), VoiceProtocol.MAX_FRAME)));
        assertThrows(IOException.class, () -> VoiceProtocol.readFrame(Wire.readFrame(
                new java.io.ByteArrayInputStream(ClientMessages.voiceFrame(1, 0, new byte[VoiceProtocol.MAX_OPUS + 1])),
                VoiceProtocol.MAX_FRAME + 1)));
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

        bob.channel.send(ClientMessages.voiceState(false));
        awaitListening("Bob", false);
        alice.speak(1, (byte) 1);
        assertNull(bob.heard(), "Bob turned voice chat off");
        // And with it off, his own voice is not passed on either.
        bob.speak(1, (byte) 2);
        assertNull(alice.heard());

        bob.channel.send(ClientMessages.voiceState(true));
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
            told = alice.channel.next();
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
        alice.channel.send(ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1", 0));
        // Bob is told Alice plays on Oxide with voice chat on.
        Wire.Frame status;
        do
        {
            status = bob.channel.next();
        } while (status.type != ChannelProtocol.PLAYER_STATUS);
        DataInputStream body = status.body();
        assertEquals(1, body.readInt());
        assertEquals(ChannelProtocol.FLAG_OXIDE | ChannelProtocol.FLAG_VOICE, body.readInt());

        alice.channel.send(ClientMessages.voiceState(false));
        do
        {
            status = bob.channel.next();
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
            Wire.Frame off = talker.channel.next();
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
        alice.channel.stream.setReadTimeout(300);
        assertThrows(SocketTimeoutException.class, alice.channel::next);

        tracker.voice().setSettings(new VoiceSettings(true, 48, 24000));
        assertVoiceConfig(alice.channel.next(), true, 48, 24000);
    }

    @Test
    void noVoiceConfigWhileVoiceChatHasAlwaysBeenOff() throws Exception
    {
        tracker.voice().setSettings(VoiceSettings.OFF);
        ChannelTest.FakePlayer player = new ChannelTest.FakePlayer("Dave", 4);
        ChannelTest.Client client = new ChannelTest.Client(listener.getLocalPort(), tracker.tokens().issue(player));
        talkers.add(new Talker(player, client));
        assertEquals(ChannelProtocol.WELCOME, client.next().type);
        client.stream.setReadTimeout(300);
        assertThrows(SocketTimeoutException.class, client::next);
    }
}
