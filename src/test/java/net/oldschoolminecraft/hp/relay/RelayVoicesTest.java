package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.RelayProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Players with and without the Hydra channel in one voice chat: {@link VoiceTest}'s server and
 * talkers, and clients of the relay beside them on the same UDP port.
 */
class RelayVoicesTest extends VoiceTest
{
    private static final UUID CAROL = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID DAVE = new UUID(1, 2);
    private static final UUID ALICE = new UUID(3, 4);

    @Override
    boolean datagrams()
    {
        return true;
    }

    /** A client of the relay, as Beta Evolutions is one. */
    private class Relayed implements AutoCloseable
    {
        final UUID player;
        final RelayClient client;
        final DatagramSocket socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());

        Relayed(UUID player, int entityId) throws Exception
        {
            this.player = player;
            client = tracker.relayVoices().admit(player, entityId);
            tracker.relayVoices().setMaySpeak(client, true);
            socket.setSoTimeout(QUIET_MILLIS);
        }

        Relayed connected() throws Exception
        {
            send(RelayProtocol.HEARTBEAT, RelayVoices.codeOf(client));
            long deadline = System.currentTimeMillis() + 5000;
            while (!client.isConnected())
            {
                assertTrue(System.currentTimeMillis() < deadline, "never connected");
                Thread.sleep(5);
            }
            return this;
        }

        void send(int type, String code, int... opus) throws Exception
        {
            byte[] bytes = code.getBytes(StandardCharsets.UTF_8);
            ByteBuffer out = ByteBuffer.allocate(43 + bytes.length + opus.length);
            out.put((byte) type).putLong(player.getMostSignificantBits()).putLong(player.getLeastSignificantBits());
            out.putShort((short) bytes.length).put(bytes).putDouble(1.5).putDouble(64).putDouble(-2.5);
            for (int b : opus) out.put((byte) b);
            socket.send(new DatagramPacket(out.array(), out.capacity(), InetAddress.getLoopbackAddress(), listener.getDatagramPort()));
        }

        void speak(int... opus) throws Exception
        {
            send(RelayProtocol.VOICE, RelayVoices.codeOf(client), opus);
        }

        /** The next voice, or null if none comes. */
        ByteBuffer heard() throws Exception
        {
            DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
            try
            {
                socket.receive(packet);
            } catch (SocketTimeoutException e) {
                return null;
            }
            return ByteBuffer.wrap(packet.getData(), 0, packet.getLength());
        }

        @Override
        public void close()
        {
            socket.close();
        }
    }

    private static VoicePlace at(UUID player, double x)
    {
        return new VoicePlace(player, x, 64, 0);
    }

    private static void assertVoice(ByteBuffer voice, UUID speaker, double x, int... opus)
    {
        assertNotNull(voice, "a voice");
        assertEquals(41 + opus.length, voice.remaining());
        assertEquals(1, voice.get());
        assertEquals(speaker, new UUID(voice.getLong(), voice.getLong()));
        assertEquals(x, voice.getDouble(), 1e-6);
        assertEquals(64, voice.getDouble(), 1e-6);
        assertEquals(0, voice.getDouble(), 1e-6);
        for (int b : opus) assertEquals((byte) b, voice.get());
    }

    @Test
    void voicesPassBothWaysBetweenTheChannelAndTheRelay() throws Exception
    {
        Talker alice = join("Alice", 1);
        HydraSession session = session("Alice");
        try (Relayed carol = new Relayed(CAROL, 7); Relayed dave = new Relayed(DAVE, 8))
        {
            carol.connected();
            dave.connected();
            RelayVoices relay = tracker.relayVoices();
            // Alice is at the edge of what is heard at full volume; Dave, halfway from there to the range.
            relay.setListeners(session, at(ALICE, 7), Arrays.asList(carol.client));
            relay.setListeners(carol.client, at(CAROL, 0), Collections.singletonList(session), Arrays.asList(carol.client, dave.client));
            relay.setListeners(dave.client, at(DAVE, 27.6), Collections.<HydraSession>emptyList(), Arrays.asList(carol.client));

            alice.speak(5, (byte) 9);
            assertVoice(carol.heard(), ALICE, 0, 9);
            assertNull(dave.heard(), "Dave is not among Alice's listeners");

            carol.speak(1, 2, 3);
            Wire.Frame heard = alice.heard();
            assertNotNull(heard);
            DataInputStream body = heard.body();
            assertEquals(7, body.readInt());
            int first = body.readUnsignedShort();
            assertEquals(0, body.readUnsignedByte());
            assertEquals(3, body.available());
            assertNotNull(dave.heard());
            assertNull(carol.heard(), "nobody hears themself");

            // The next burst's numbers start past what a client may have made up after the first.
            Thread.sleep(250);
            carol.speak(4);
            body = alice.heard().body();
            body.readInt();
            assertTrue(body.readUnsignedShort() >= first + 7);

            // Where Dave is said to be makes him as loud as he is here.
            dave.speak(6);
            double loudness = Math.pow(0.5, 1.5);
            assertVoice(carol.heard(), DAVE, 128 * (1 - loudness), 6);
        }
    }

    @Test
    void onlyAPlayerWithTheirCodeIsHeard() throws Exception
    {
        try (Relayed carol = new Relayed(CAROL, 7); Relayed dave = new Relayed(DAVE, 8))
        {
            RelayVoices relay = tracker.relayVoices();
            relay.setListeners(carol.client, at(CAROL, 0), Collections.<HydraSession>emptyList(), Arrays.asList(dave.client));
            relay.setListeners(dave.client, at(DAVE, 1), Collections.<HydraSession>emptyList(), Arrays.asList(carol.client));
            dave.connected();
            carol.send(RelayProtocol.VOICE, "wrong", 1);
            carol.send(RelayProtocol.VOICE, RelayVoices.codeOf(dave.client), 1);
            carol.send(RelayProtocol.VOICE, RelayVoices.codeOf(carol.client));
            carol.send(9, RelayVoices.codeOf(carol.client), 1);
            assertNull(dave.heard());
            assertFalse(carol.client.isConnected());

            // Muted: there, but not heard.
            relay.setMaySpeak(carol.client, false);
            carol.speak(1);
            assertNull(dave.heard());
            assertTrue(carol.client.isConnected());
            relay.setMaySpeak(carol.client, true);
            carol.speak(1);
            assertNotNull(dave.heard());

            // A new offer's code ends the old one, and a player who left has none.
            String old = RelayVoices.codeOf(carol.client);
            relay.admit(CAROL, 7);
            carol.send(RelayProtocol.VOICE, old, 1);
            assertNull(dave.heard());
            relay.remove(DAVE);
            assertNull(relay.get(DAVE));
        }
    }

    @Test
    void aLostFrameLeavesAGapInTheNumbers()
    {
        RelayClient client = new RelayClient(CAROL, 7, "");
        long now = 1, frame = TimeUnit.MILLISECONDS.toNanos(20);
        int first = client.number(now);
        for (int i = 1; i <= 100; i++) assertEquals(first + i, client.number(now += frame));
        // Five in a row that never came, and one that was late.
        assertEquals(first + 106, client.number(now += 6 * frame));
        assertEquals(first + 107, client.number(now += frame + frame / 2));
        assertEquals(first + 108, client.number(now += frame / 2));
        assertEquals(first + 118, client.number(now += 400 * frame));
    }

    @Test
    void thePlaceSentIsAsLoudAsHere()
    {
        for (int range : new int[] { 16, 48, 200 })
        {
            double[] edge = RelayVoices.placeFor(at(DAVE, range), at(CAROL, 0), range);
            assertEquals(128, edge[0], 1e-6, "silent at the range");
            double[] near = RelayVoices.placeFor(at(DAVE, range * 0.1), at(CAROL, 0), range);
            assertEquals(0, near[0], 1e-6, "full volume nearby");
        }
        assertEquals(5, RelayVoices.placeFor(at(DAVE, 5000), at(CAROL, 5), 0)[0], 1e-6, "the whole world");
        assertEquals(5, RelayVoices.placeFor(at(DAVE, 5), at(CAROL, 5), 48)[0], 1e-6, "the same place");
    }
}
