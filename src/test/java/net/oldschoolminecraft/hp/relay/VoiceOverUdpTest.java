package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.Channels;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;
import net.oldschoolminecraft.hp.testing.ClientMessages;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link VoiceTest} again with a UDP port on the server and every client's voices as datagrams,
 * and what only datagrams bring: who may send them, and a client they stop reaching.
 */
class VoiceOverUdpTest extends VoiceTest
{
    @Override
    boolean datagrams()
    {
        return true;
    }

    /** Waits until the server sends `name` its voices as datagrams, or over its connection. */
    private void awaitPath(String name, boolean datagrams) throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + 5000;
        while (session(name).usesDatagrams() != datagrams)
        {
            assertTrue(System.currentTimeMillis() < deadline, name + "'s path never changed");
            Thread.sleep(10);
        }
    }

    @Test
    void datagramsAreTakenOnlyFromTheirSession() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        tracker.voice().setListeners(session("Alice"), Collections.singletonList(session("Bob")));

        // A key nobody has: no answer to a probe, and no voice passed on.
        alice.sendDatagram(ClientMessages.datagram(alice.key + 1, ClientMessages.datagramProbe(5)));
        alice.sendDatagram(ClientMessages.datagram(alice.key + 1, ClientMessages.voiceFrame(1, 0, new byte[] { 9 })));
        assertThrows(SocketTimeoutException.class, alice::receiveDatagram);
        assertNull(bob.heard());

        // Alice's key from another address than her connection's: the same.
        try (DatagramSocket elsewhere = new DatagramSocket(0, InetAddress.getByName("127.0.0.2")))
        {
            elsewhere.setSoTimeout(QUIET_MILLIS);
            byte[] probe = ClientMessages.datagram(alice.key, ClientMessages.datagramProbe(6));
            elsewhere.send(new DatagramPacket(probe, probe.length, alice.server));
            byte[] voice = ClientMessages.datagram(alice.key, ClientMessages.voiceFrame(2, 0, new byte[] { 9 }));
            elsewhere.send(new DatagramPacket(voice, voice.length, alice.server));
            assertThrows(SocketTimeoutException.class, () -> elsewhere.receive(new DatagramPacket(new byte[64], 64)));
        }
        assertNull(bob.heard());

        // Too short to be anything, and a probe that is not a probe's size: nothing comes back.
        alice.sendDatagram(new byte[] { 1, 2, 3 });
        alice.sendDatagram(ClientMessages.datagram(alice.key, new Wire.Writer(ChannelProtocol.DATAGRAM_PROBE).writeInt(1).writeInt(2).toFrame()));
        assertThrows(SocketTimeoutException.class, alice::receiveDatagram);

        // And she is still heard.
        alice.speak(3, (byte) 4);
        assertHeard(bob.heard(), 1, 3, (byte) 4);
    }

    /** What must arrive is not taken from a datagram, whose sender is only as sure as its key. */
    @Test
    void reliableChannelsAreNotOpenToDatagrams() throws Exception
    {
        Talker alice = join("Alice", 1);
        alice.sendDatagram(ClientMessages.datagram(alice.key, ClientMessages.voiceState(false)));
        // A bad voice frame as a datagram is only lost; on the connection it would end the channel.
        alice.sendDatagram(ClientMessages.datagram(alice.key, new Wire.Writer(ChannelProtocol.VOICE).writeShort(1).toFrame()));
        Thread.sleep(QUIET_MILLIS);
        assertTrue(tracker.voice().isListening(session("Alice")), "a VOICE_STATE in a datagram changes nothing");
        assertTrue(tracker.isConnected("Alice"));
    }

    @Test
    void aClientDatagramsDoNotReachHearsOverItsConnection() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        tracker.voice().setListeners(session("Alice"), Collections.singletonList(session("Bob")));
        tracker.voice().setListeners(session("Bob"), Collections.singletonList(session("Alice")));

        // Bob's datagrams stop: he says so, and speaks and hears over his connection from then on.
        bob.send(ClientMessages.datagramPath(false));
        awaitPath("Bob", false);
        DatagramSocket bobs = bob.udp;
        bob.udp = null;
        alice.speak(1, (byte) 1);
        assertHeard(bob.heard(), 1, 1, (byte) 1);
        bob.speak(1, (byte) 2);
        assertHeard(alice.heard(), 2, 1, (byte) 2);

        // They pass again: back to datagrams, at the address the latest came from.
        bob.udp = bobs;
        bob.send(ClientMessages.datagramPath(true));
        awaitPath("Bob", true);
        alice.speak(2, (byte) 3);
        assertHeard(bob.heard(), 1, 2, (byte) 3);
    }

    /** A NAT may move a client's datagrams to another port: the server follows the latest. */
    @Test
    void theServerFollowsAClientsPort() throws Exception
    {
        Talker alice = join("Alice", 1);
        Talker bob = join("Bob", 2);
        tracker.voice().setListeners(session("Alice"), Collections.singletonList(session("Bob")));

        DatagramSocket old = bob.udp;
        bob.udp = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        bob.udp.setSoTimeout(QUIET_MILLIS);
        byte[] probe = ClientMessages.datagram(bob.key, ClientMessages.datagramProbe(9));
        bob.sendDatagram(probe);
        assertArrayEquals(probe, bob.receiveDatagram());
        alice.speak(1, (byte) 1);
        assertHeard(bob.heard(), 1, 1, (byte) 1);
        old.setSoTimeout(QUIET_MILLIS);
        assertThrows(SocketTimeoutException.class, () -> old.receive(new DatagramPacket(new byte[64], 64)));
        old.close();
    }

    /** A feature registers a channel of its own and is handed its messages by either transport. */
    @Test
    void aRegisteredRealtimeChannelTakesBothTransports() throws Exception
    {
        java.util.List<String> got = Collections.synchronizedList(new java.util.ArrayList<>());
        tracker.channels().register(0x71, Channels.Delivery.REALTIME, 8,
                (session, message) -> got.add(session.getPlayer().getName() + " " + Arrays.toString(message.payload)));
        Talker alice = join("Alice", 1);
        byte[] frame = new Wire.Writer(0x71).writeByte(5).toFrame();
        alice.sendDatagram(ClientMessages.datagram(alice.key, frame));
        alice.send(frame);
        // Longer than the channel takes: lost as a datagram.
        alice.sendDatagram(ClientMessages.datagram(alice.key, new Wire.Writer(0x71).writeBytes(new byte[9]).toFrame()));
        long deadline = System.currentTimeMillis() + 5000;
        while (got.size() < 2)
        {
            assertTrue(System.currentTimeMillis() < deadline, "the channel's messages never came");
            Thread.sleep(10);
        }
        Thread.sleep(QUIET_MILLIS);
        assertEquals(Arrays.asList("Alice [5]", "Alice [5]"), got);

        // The server's own, sent the way the client is reached: here as a datagram.
        session("Alice").sendRealtime(new Wire.Writer(0x71).writeByte(6).toFrame());
        Wire.Frame sent = alice.heard();
        assertNotNull(sent);
        assertEquals(0x71, sent.type);
        assertArrayEquals(new byte[] { 6 }, sent.payload);
    }
}
