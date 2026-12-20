package net.oldschoolminecraft.hp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ChannelTest
{
    static final class FakePlayer implements ChannelPlayer
    {
        final String name;
        final int entityId;
        volatile boolean online = true;

        FakePlayer(String name, int entityId)
        {
            this.name = name;
            this.entityId = entityId;
        }

        public String getName() { return name; }
        public int getEntityId() { return entityId; }
        public boolean isOnline() { return online; }
    }

    /** A Hydra client as Oxide behaves: connect, say HELLO. */
    static final class Client implements AutoCloseable
    {
        final Socket socket;
        final DataInputStream in;

        Client(int port, String token) throws IOException
        {
            socket = new Socket(InetAddress.getLoopbackAddress(), port);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(5000);
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            send(ClientMessages.hello(token));
        }

        void send(byte[] frame) throws IOException
        {
            socket.getOutputStream().write(frame);
            socket.getOutputStream().flush();
        }

        /** The next frame the client is sent; null once the server closed its connection. */
        Wire.Frame next() throws IOException
        {
            return Wire.readFrame(in, ChannelProtocol.MAX_FRAME);
        }

        /** How long {@link #next} waits before it throws a SocketTimeoutException. */
        void setReadTimeout(int millis) throws IOException
        {
            socket.setSoTimeout(millis);
        }

        public void close()
        {
            try
            {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * The client most tests speak as. Not Oxide, so that the flags they check are only the ones its
     * status asked for: the server's own {@link ChannelProtocol#FLAG_OXIDE} is tested on its own.
     */
    static final String CLIENT = "Tester";

    ConnectionTracker tracker;
    NetServer listener;
    final List<Client> clients = new ArrayList<>();

    @BeforeEach
    void start() throws IOException
    {
        tracker = new ConnectionTracker(30, TimeUnit.SECONDS);
        listener = new NetServer("127.0.0.1", 0, tracker);
        listener.start();
    }

    @AfterEach
    void stop()
    {
        for (Client client : clients) client.close();
        listener.shutdown();
        tracker.closeAll();
    }

    Client connect(FakePlayer player) throws Exception
    {
        Client client = new Client(listener.getLocalPort(), tracker.tokens().issue(player));
        clients.add(client);
        Wire.Frame welcome = client.next();
        assertNotNull(welcome);
        assertEquals(ChannelProtocol.WELCOME, welcome.type);
        awaitConnected(player.getName());
        return client;
    }

    void awaitConnected(String name) throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + 5000;
        while (!tracker.isConnected(name))
        {
            assertTrue(System.currentTimeMillis() < deadline, name + " never connected");
            Thread.sleep(10);
        }
    }

    @Test
    void framesRoundTrip() throws IOException
    {
        String clip = "{\"format\":1,\"name\":\"Wävé\",\"length\":10,\"bones\":{}}";
        byte[] frame = ChannelProtocol.emotePlayed(42, 1500, "wave", clip);
        Wire.Frame decoded = Wire.readFrame(new ByteArrayInputStream(frame), ChannelProtocol.MAX_FRAME);
        assertEquals(ChannelProtocol.EMOTE_PLAY, decoded.type);
        DataInputStream body = decoded.body();
        assertEquals(42, body.readInt());
        assertEquals(1500, body.readInt());
        assertEquals("wave", Wire.readString(body, ChannelProtocol.MAX_EMOTE_ID));
        assertEquals(clip, Wire.readText(body, ChannelProtocol.MAX_CLIP));
        assertEquals(0, body.available());

        // Exact bytes, so the Rust side can check against the same vector.
        assertArrayEquals(new byte[] { 0, 0, 0, 5, 0x11, 0, 0, 0, 7 }, ChannelProtocol.emoteStopped(7));
        assertArrayEquals(new byte[] { 0, 0, 0, 5, 0x01, 0, 2, 'a', 'b' }, ClientMessages.hello("ab"));
        assertArrayEquals(new byte[] { 0, 0, 0, 19, 0x03, 0, 5, 'O', 'x', 'i', 'd', 'e', 0, 3, '1', '.', '0', 0, 0, 0, 1, 0, 0 },
                ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.0", ChannelProtocol.FLAG_CLASSIC_WALK));
        // A young pet number 5, called Bo, beside a player who walks classic: 0x0503.
        int kitten = ChannelProtocol.FLAG_CLASSIC_WALK | ChannelProtocol.FLAG_PET_YOUNG | 5 << ChannelProtocol.PET_SHIFT;
        assertArrayEquals(new byte[] { 0, 0, 0, 21, 0x03, 0, 5, 'O', 'x', 'i', 'd', 'e', 0, 3, '1', '.', '0', 0, 0, 5, 3, 0, 2, 'B', 'o' },
                ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.0", kitten, "Bo"));
        assertArrayEquals(new byte[] { 0, 0, 0, 11, 0x04, 0, 0, 0, 7, 0, 0, 0, 1, 0, 0 }, ChannelProtocol.playerStatus(7, 1, ""));
        // A pet a block east of its owner and two north, turned a quarter, looking up a little,
        // sitting still.
        byte[] state = ClientMessages.petState(32, 0, -64, 64, -3, ChannelProtocol.PET_SITTING | ChannelProtocol.PET_STILL);
        assertArrayEquals(new byte[] { 0, 0, 0, 10, 0x05, 0, 32, 0, 0, (byte) 0xFF, (byte) 0xC0, 64, (byte) 0xFD, 17 }, state);
        byte[] read = ChannelProtocol.readPetState(
                Wire.readFrame(new ByteArrayInputStream(state), ChannelProtocol.MAX_FRAME).body());
        assertArrayEquals(new byte[] { 0, 0, 0, 14, 0x05, 0, 0, 0, 7, 0, 32, 0, 0, (byte) 0xFF, (byte) 0xC0, 64, (byte) 0xFD, 17 },
                ChannelProtocol.petStateOf(7, read));
        assertArrayEquals(new byte[] { 0, 0, 0, 13, 0x04, 0, 0, 0, 7, 0, 0, 5, 3, 0, 2, 'B', 'o' },
                ChannelProtocol.playerStatus(7, kitten, "Bo"));
        assertArrayEquals(new byte[] { 0, 0, 0, 22, 0x20, 0, 2,
                        0, 7, 'o', 'x', 'i', 'd', 'e', '.', 'a',
                        0, 8, '-', 'o', 'x', 'i', 'd', 'e', '.', 'b' },
                ChannelProtocol.permissions(Arrays.asList("oxide.a", "-oxide.b")));
        assertNull(Wire.readFrame(new ByteArrayInputStream(new byte[0]), 10));
    }

    @Test
    void oversizedFramesAreRejected()
    {
        byte[] huge = { 0x7F, 0, 0, 0, 0x10 };
        assertThrows(IOException.class, () -> Wire.readFrame(new ByteArrayInputStream(huge), ChannelProtocol.MAX_FRAME));
        byte[] empty = { 0, 0, 0, 0 };
        assertThrows(IOException.class, () -> Wire.readFrame(new ByteArrayInputStream(empty), ChannelProtocol.MAX_FRAME));
    }

    @Test
    void tokensAreSingleUseAndBoundToOnlinePlayers()
    {
        FakePlayer alice = new FakePlayer("Alice", 1);
        String first = tracker.tokens().issue(alice);
        String second = tracker.tokens().issue(alice);
        assertNotEquals(first, second);
        assertNull(tracker.tokens().claim(first), "a newer token replaces the older one");
        assertSame(alice, tracker.tokens().claim(second));
        assertNull(tracker.tokens().claim(second), "tokens are single-use");

        String third = tracker.tokens().issue(alice);
        alice.online = false;
        assertNull(tracker.tokens().claim(third));
        assertNull(tracker.tokens().claim("not a token"));

        ConnectionTracker shortLived = new ConnectionTracker(0, TimeUnit.SECONDS);
        alice.online = true;
        String expired = shortLived.tokens().issue(alice);
        assertNull(shortLived.tokens().claim(expired));
    }

    @Test
    void emotesAreRelayedToOtherPlayers() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 101);
        FakePlayer bob = new FakePlayer("Bob", 202);
        Client a = connect(alice);
        Client b = connect(bob);

        a.send(ClientMessages.emotePlay("wave", "{\"clip\":1}"));
        Wire.Frame played = b.next();
        assertEquals(ChannelProtocol.EMOTE_PLAY, played.type);
        DataInputStream body = played.body();
        assertEquals(101, body.readInt());
        assertEquals(0, body.readInt());
        assertEquals("wave", Wire.readString(body, ChannelProtocol.MAX_EMOTE_ID));
        assertEquals("{\"clip\":1}", Wire.readText(body, ChannelProtocol.MAX_CLIP));

        a.send(ClientMessages.emoteStop());
        Wire.Frame stopped = b.next();
        assertEquals(ChannelProtocol.EMOTE_STOP, stopped.type);
        assertEquals(101, stopped.body().readInt());

        // Nothing is echoed back to the sender: the next thing Alice sees is Bob's emote.
        b.send(ClientMessages.emotePlay("clap", "{}"));
        Wire.Frame toAlice = a.next();
        assertEquals(ChannelProtocol.EMOTE_PLAY, toAlice.type);
        assertEquals(202, toAlice.body().readInt());
    }

    @Test
    void emotesTheServerDoesNotAllowReachNobody() throws Exception
    {
        String allowedClip = "{\"wave\": 1}";
        tracker.emotes().setPolicy(new EmotePolicy(EmotePolicy.Mode.ALLOWLIST,
                java.util.Collections.singletonMap(EmoteHash.of(allowedClip), "wave"), false));
        FakePlayer alice = new FakePlayer("Alice", 41);
        FakePlayer bob = new FakePlayer("Bob", 42);
        Client a = connect(alice);
        Client b = connect(bob);

        // Laid out otherwise, it is still the clip that was allowed.
        a.send(ClientMessages.emotePlay("wave", "{\"wave\":1}"));
        assertEmote(b.next(), ChannelProtocol.EMOTE_PLAY, 41);

        Thread.sleep(TimeUnit.NANOSECONDS.toMillis(EmoteRelay.MIN_PLAY_INTERVAL_NANOS) + 50);
        a.send(ClientMessages.emotePlay("dab", "{\"dab\":1}"));
        // Alice is told; Bob sees her wave end, as her client has moved on from it.
        Wire.Frame denied = a.next();
        assertEquals(ChannelProtocol.EMOTE_DENIED, denied.type);
        DataInputStream body = denied.body();
        assertEquals("dab", Wire.readString(body, ChannelProtocol.MAX_EMOTE_ID));
        assertFalse(Wire.readString(body, ChannelProtocol.MAX_DENIED_MESSAGE).isEmpty());
        assertEmote(b.next(), ChannelProtocol.EMOTE_STOP, 41);

        // The operator sees both, and which got through.
        java.util.List<EmoteRelay.Played> recent = tracker.emotes().recent();
        assertEquals("dab", recent.get(0).id);
        assertFalse(recent.get(0).allowed);
        assertEquals(EmoteHash.of("{\"dab\":1}"), recent.get(0).hash);
        assertTrue(recent.get(1).allowed);

        // A player with oxide.emotes.any plays what they like; a late joiner sees it.
        tracker.emotes().setUnrestricted(tracker.session("Alice"), true);
        Thread.sleep(TimeUnit.NANOSECONDS.toMillis(EmoteRelay.MIN_PLAY_INTERVAL_NANOS) + 50);
        a.send(ClientMessages.emotePlay("dab", "{\"dab\":1}"));
        assertEmote(b.next(), ChannelProtocol.EMOTE_PLAY, 41);
    }

    @Test
    void lateJoinersSeeEmotesAlreadyPlaying() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 7);
        Client a = connect(alice);
        a.send(ClientMessages.emotePlay("sit", "{\"loop\":true}"));
        Thread.sleep(150);

        FakePlayer bob = new FakePlayer("Bob", 8);
        Client b = connect(bob);
        Wire.Frame played = b.next();
        assertEquals(ChannelProtocol.EMOTE_PLAY, played.type);
        DataInputStream body = played.body();
        assertEquals(7, body.readInt());
        int elapsed = body.readInt();
        assertTrue(elapsed >= 100 && elapsed < 5000, "elapsed " + elapsed);
        assertEquals("sit", Wire.readString(body, ChannelProtocol.MAX_EMOTE_ID));
    }

    @Test
    void leavingStopsTheEmoteForEveryoneElse() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 11);
        FakePlayer bob = new FakePlayer("Bob", 12);
        Client a = connect(alice);
        Client b = connect(bob);
        a.send(ClientMessages.emotePlay("dance", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);

        tracker.untrack("alice");
        Wire.Frame stopped = b.next();
        assertEquals(ChannelProtocol.EMOTE_STOP, stopped.type);
        assertEquals(11, stopped.body().readInt());
        assertFalse(tracker.isConnected("Alice"));
    }

    @Test
    void channelDroppingStopsTheEmote() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 21);
        FakePlayer bob = new FakePlayer("Bob", 22);
        Client a = connect(alice);
        Client b = connect(bob);
        a.send(ClientMessages.emotePlay("wave", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);
        a.close();
        Wire.Frame stopped = b.next();
        assertEquals(ChannelProtocol.EMOTE_STOP, stopped.type);
        assertEquals(21, stopped.body().readInt());
    }

    @Test
    void rapidEmotesAreRateLimited() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 31);
        FakePlayer bob = new FakePlayer("Bob", 32);
        Client a = connect(alice);
        Client b = connect(bob);
        a.send(ClientMessages.emotePlay("one", "{}"));
        a.send(ClientMessages.emotePlay("two", "{}"));
        Thread.sleep(TimeUnit.NANOSECONDS.toMillis(EmoteRelay.MIN_PLAY_INTERVAL_NANOS) + 50);
        a.send(ClientMessages.emotePlay("three", "{}"));

        DataInputStream first = b.next().body();
        first.readInt();
        first.readInt();
        assertEquals("one", Wire.readString(first, 64));
        DataInputStream second = b.next().body();
        second.readInt();
        second.readInt();
        assertEquals("three", Wire.readString(second, 64));
    }

    @Test
    void badTokensAreTurnedAway() throws Exception
    {
        Client intruder = new Client(listener.getLocalPort(), "deadbeef");
        clients.add(intruder);
        InputStream in = intruder.in;
        try
        {
            assertEquals(-1, in.read(), "the channel is closed without a WELCOME");
        } catch (IOException closed) {
            // A reset is just as good.
        }
        assertEquals(0, tracker.sessionCount());
    }

    @Test
    void malformedFramesEndTheChannel() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 41);
        FakePlayer bob = new FakePlayer("Bob", 42);
        Client a = connect(alice);
        Client b = connect(bob);
        a.send(ClientMessages.emotePlay("wave", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);
        // An EMOTE_PLAY whose clip length runs past the frame.
        a.send(new byte[] { 0, 0, 0, 9, 0x10, 0, 1, 'x', 0, 0, 0x10, 0, 0 });
        Wire.Frame stopped = b.next();
        assertEquals(ChannelProtocol.EMOTE_STOP, stopped.type);
        long deadline = System.currentTimeMillis() + 5000;
        while (tracker.isConnected("Alice"))
        {
            assertTrue(System.currentTimeMillis() < deadline);
            Thread.sleep(10);
        }
    }

    @Test
    void reconnectingReplacesTheOldChannel() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 51);
        Client first = connect(alice);
        Client second = connect(alice);
        assertEquals(1, tracker.sessionCount());
        try
        {
            assertEquals(-1, first.in.read());
        } catch (IOException closed) {
            // Reset or closed: either way the old one is gone.
        }
        second.send(ClientMessages.emoteStop());
        assertTrue(tracker.isConnected("Alice"));
    }

    static void assertStatus(Wire.Frame frame, int entityId, int flags) throws IOException
    {
        assertStatus(frame, entityId, flags, "");
    }

    static void assertStatus(Wire.Frame frame, int entityId, int flags, String petName) throws IOException
    {
        assertNotNull(frame);
        assertEquals(ChannelProtocol.PLAYER_STATUS, frame.type);
        DataInputStream body = frame.body();
        assertEquals(entityId, body.readInt());
        assertEquals(flags, body.readInt());
        assertEquals(petName, Wire.readString(body, ChannelProtocol.MAX_PET_NAME));
        assertEquals(0, body.available());
    }

    HydraSession session(String name)
    {
        for (HydraSession session : tracker.sessions())
            if (session.getPlayer().getName().equals(name)) return session;
        return fail(name + " has no channel");
    }

    /** What the plugin does for a player who holds oxide.special.classicwalk. */
    void allowClassicWalk(String name)
    {
        tracker.statuses().setAllowedFlags(session(name), ChannelProtocol.FLAG_CLASSIC_WALK);
    }

    @Test
    void classicWalkNeedsItsPermission() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 31);
        FakePlayer bob = new FakePlayer("Bob", 32);
        Client a = connect(alice);
        Client b = connect(bob);

        // Alice turns the classic walk on without the permission: Bob hears nothing of it.
        a.send(ClientMessages.clientStatus(CLIENT, "1", ChannelProtocol.FLAG_CLASSIC_WALK));
        a.send(ClientMessages.emotePlay("wave", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);
        assertEquals(CLIENT + " 1", session("Alice").getClient());

        // She is given the permission while her setting is on: Bob is told then.
        allowClassicWalk("Alice");
        assertStatus(b.next(), 31, ChannelProtocol.FLAG_CLASSIC_WALK);
        // Checking again changes nothing; taking the permission away turns it off for Bob.
        allowClassicWalk("Alice");
        tracker.statuses().setAllowedFlags(session("Alice"), 0);
        assertStatus(b.next(), 31, 0);

        // The permission alone, with the setting off, shows nothing either.
        allowClassicWalk("Bob");
        b.send(ClientMessages.clientStatus(CLIENT, "1", 0));
        b.send(ClientMessages.emotePlay("clap", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, a.next().type);
        b.send(ClientMessages.clientStatus(CLIENT, "1", ChannelProtocol.FLAG_CLASSIC_WALK));
        assertStatus(a.next(), 32, ChannelProtocol.FLAG_CLASSIC_WALK);
    }

    /** The flags of a client whose player chose pet `number`. */
    static int pet(int number)
    {
        return number << ChannelProtocol.PET_SHIFT;
    }

    @Test
    void petsNeedTheirPermission() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 71);
        FakePlayer bob = new FakePlayer("Bob", 72);
        Client a = connect(alice);
        Client b = connect(bob);
        int kitten = pet(3) | ChannelProtocol.FLAG_PET_YOUNG;

        // Alice has a young pet and walks classic, with neither permission: Bob hears nothing.
        a.send(ClientMessages.clientStatus(CLIENT, "1", kitten | ChannelProtocol.FLAG_CLASSIC_WALK));
        a.send(ClientMessages.emotePlay("wave", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);

        // oxide.pets alone shows the pet and not the walk.
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(false, true));
        assertStatus(b.next(), 71, kitten);
        // She picks another, grown: the others are told of the change.
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(64) | ChannelProtocol.FLAG_CLASSIC_WALK));
        assertStatus(b.next(), 71, pet(64));
        // Both permissions show both; the walk's alone hides the pet again.
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(true, true));
        assertStatus(b.next(), 71, pet(64) | ChannelProtocol.FLAG_CLASSIC_WALK);
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(true, false));
        assertStatus(b.next(), 71, ChannelProtocol.FLAG_CLASSIC_WALK);

        // Young with no pet says nothing: Alice hears of Bob only once he has one.
        tracker.statuses().setAllowedFlags(session("Bob"), OxidePermissions.allowedFlags(false, true));
        b.send(ClientMessages.clientStatus(CLIENT, "1", ChannelProtocol.FLAG_PET_YOUNG));
        b.send(ClientMessages.emotePlay("clap", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, a.next().type);
        b.send(ClientMessages.clientStatus(CLIENT, "1", pet(255) | ChannelProtocol.FLAG_PET_YOUNG));
        assertStatus(a.next(), 72, pet(255) | ChannelProtocol.FLAG_PET_YOUNG);
        // He puts it away.
        b.send(ClientMessages.clientStatus(CLIENT, "1", ChannelProtocol.FLAG_PET_YOUNG));
        assertStatus(a.next(), 72, 0);
    }

    @Test
    void lateJoinersAndLeaversSeePets() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 81);
        Client a = connect(alice);
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(false, true));
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(16)));
        a.send(ClientMessages.emotePlay("sit", "{}"));
        Thread.sleep(150);

        // Bob joins later and is told of the pet Alice already has.
        FakePlayer bob = new FakePlayer("Bob", 82);
        Client b = connect(bob);
        assertStatus(b.next(), 81, pet(16));
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);

        // Her channel ends: the pet goes with it.
        a.close();
        assertEquals(ChannelProtocol.EMOTE_STOP, b.next().type);
        assertStatus(b.next(), 81, 0);
    }

    static void assertPetState(Wire.Frame frame, int entityId, int x, int y, int z, int bits) throws IOException
    {
        assertNotNull(frame);
        assertEquals(ChannelProtocol.PET_STATE, frame.type);
        DataInputStream body = frame.body();
        assertEquals(entityId, body.readInt());
        assertEquals(x, body.readShort());
        assertEquals(y, body.readShort());
        assertEquals(z, body.readShort());
        assertEquals(64, body.readByte());
        assertEquals(-3, body.readByte());
        assertEquals(bits, body.readUnsignedByte());
        assertEquals(0, body.available());
    }

    static byte[] petAt(int x, int y, int z, int bits)
    {
        return ClientMessages.petState(x, y, z, 64, -3, bits);
    }

    /** `owner` names its pet `name`, and `watchers` wait to hear of it: by then the server has read all `owner` sent before. */
    void renamePet(Client owner, int entityId, int flags, String name, Client... watchers) throws IOException
    {
        owner.send(ClientMessages.clientStatus(CLIENT, "1", flags, name));
        for (Client watcher : watchers) assertStatus(watcher.next(), entityId, flags, name);
    }

    @Test
    void petStatesGoToThoseWhoSeeTheOwner() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 111);
        FakePlayer bob = new FakePlayer("Bob", 112);
        FakePlayer carol = new FakePlayer("Carol", 113);
        Client a = connect(alice);
        Client b = connect(bob);
        Client c = connect(carol);
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(false, true));
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3)));
        assertStatus(b.next(), 111, pet(3));
        assertStatus(c.next(), 111, pet(3));

        // Where the pet is, before anyone is named to be told: it is kept, and nobody hears.
        a.send(petAt(32, 0, -64, ChannelProtocol.PET_SITTING));
        renamePet(a, 111, pet(3), "one", b, c);
        // Bob is near Alice and sees her; Carol is not. He is told where the pet is now.
        tracker.pets().setViewers(session("Alice"), Collections.singletonList(session("Bob")));
        assertPetState(b.next(), 111, 32, 0, -64, ChannelProtocol.PET_SITTING);
        // It moves: he is told, and she is not.
        a.send(petAt(40, 0, -64, 0));
        assertPetState(b.next(), 111, 40, 0, -64, 0);
        renamePet(a, 111, pet(3), "two", b, c);

        // Alice vanishes from Bob: named again without him, he hears no more of where the pet is.
        tracker.pets().setViewers(session("Alice"), Collections.<HydraSession>emptyList());
        a.send(petAt(48, 0, -64, 0));
        renamePet(a, 111, pet(3), "three", b, c);
        // A pet further from its owner than a pet goes is nobody's to be told of.
        tracker.pets().setViewers(session("Alice"), Collections.singletonList(session("Bob")));
        assertPetState(b.next(), 111, 48, 0, -64, 0);
        a.send(petAt(ChannelProtocol.MAX_PET_OFFSET + 1, 0, 0, 0));
        a.send(petAt(0, -ChannelProtocol.MAX_PET_OFFSET - 1, 0, 0));
        renamePet(a, 111, pet(3), "four", b, c);
        // She shows herself to both: Carol, newly among them, is told where it last was, and Bob
        // is not told again. Alice herself is never told of her own.
        tracker.pets().setViewers(session("Alice"), Arrays.asList(session("Bob"), session("Carol"), session("Alice")));
        assertPetState(c.next(), 111, 48, 0, -64, 0);
        a.send(petAt(ChannelProtocol.MAX_PET_OFFSET, 8, -ChannelProtocol.MAX_PET_OFFSET, ChannelProtocol.PET_STILL));
        assertPetState(b.next(), 111, ChannelProtocol.MAX_PET_OFFSET, 8, -ChannelProtocol.MAX_PET_OFFSET, ChannelProtocol.PET_STILL);
        assertPetState(c.next(), 111, ChannelProtocol.MAX_PET_OFFSET, 8, -ChannelProtocol.MAX_PET_OFFSET, ChannelProtocol.PET_STILL);
        // Nothing of it reached Alice: the next she hears is Bob's.
        tracker.statuses().setAllowedFlags(session("Bob"), OxidePermissions.allowedFlags(false, true));
        b.send(ClientMessages.clientStatus(CLIENT, "1", pet(16)));
        assertStatus(a.next(), 112, pet(16));
    }

    static void assertEmote(Wire.Frame frame, int type, int entityId) throws IOException
    {
        assertNotNull(frame);
        assertEquals(type, frame.type);
        assertEquals(entityId, frame.body().readInt());
    }

    @Test
    void aHiddenPlayerIsToldOfToThoseWhoSeeThem() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 141);
        FakePlayer bob = new FakePlayer("Bob", 142);
        FakePlayer carol = new FakePlayer("Carol", 143);
        Client a = connect(alice);
        Client b = connect(bob);
        Client c = connect(carol);
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(true, true));
        tracker.statuses().setAllowedFlags(session("Carol"), OxidePermissions.allowedFlags(true, true));
        int walking = pet(3) | ChannelProtocol.FLAG_CLASSIC_WALK;

        // Alice is hidden from Bob: her pet, its name, her walk and her emote reach Carol alone.
        tracker.visibility().setSeenBy(session("Alice"), Collections.singletonList(session("Carol")));
        tracker.pets().setViewers(session("Alice"), Arrays.asList(session("Bob"), session("Carol")));
        a.send(ClientMessages.clientStatus(CLIENT, "1", walking, "Tibbles"));
        a.send(petAt(32, 0, 0, ChannelProtocol.PET_SITTING));
        a.send(ClientMessages.emotePlay("wave", "{}"));
        assertStatus(c.next(), 141, walking, "Tibbles");
        assertPetState(c.next(), 141, 32, 0, 0, ChannelProtocol.PET_SITTING);
        assertEmote(c.next(), ChannelProtocol.EMOTE_PLAY, 141);
        // Bob heard none of it, though he is near enough to be told where the pet is: the next
        // he hears is Carol's. Alice sees the others as ever.
        c.send(ClientMessages.clientStatus(CLIENT, "1", pet(16)));
        assertStatus(b.next(), 143, pet(16));
        assertStatus(a.next(), 143, pet(16));

        // She shows herself: Bob is told what Carol knows, and Carol is not told again.
        tracker.visibility().setSeenBy(session("Alice"), Arrays.asList(session("Carol"), session("Bob")));
        assertStatus(b.next(), 141, walking, "Tibbles");
        assertEmote(b.next(), ChannelProtocol.EMOTE_PLAY, 141);
        assertPetState(b.next(), 141, 32, 0, 0, ChannelProtocol.PET_SITTING);

        // She hides from everyone: both forget her pet, her walk and her emote.
        tracker.visibility().setSeenBy(session("Alice"), Collections.<HydraSession>emptyList());
        for (Client client : new Client[] { b, c })
        {
            assertStatus(client.next(), 141, 0);
            assertEmote(client.next(), ChannelProtocol.EMOTE_STOP, 141);
        }
        // What she does hidden stays with her: another pet, where it is, another emote.
        Thread.sleep(300);
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(64), "Mini"));
        a.send(petAt(-32, 0, 0, 0));
        a.send(ClientMessages.emoteStop());
        a.send(ClientMessages.emotePlay("clap", "{}"));
        b.send(ClientMessages.emotePlay("sit", "{}"));
        assertEmote(a.next(), ChannelProtocol.EMOTE_PLAY, 142);
        assertEmote(c.next(), ChannelProtocol.EMOTE_PLAY, 142);
        // Seen by Bob again, he is told of her as she is now. Carol still hears nothing of her.
        tracker.visibility().setSeenBy(session("Alice"), Collections.singletonList(session("Bob")));
        assertStatus(b.next(), 141, pet(64), "Mini");
        assertEmote(b.next(), ChannelProtocol.EMOTE_PLAY, 141);
        assertPetState(b.next(), 141, -32, 0, 0, 0);
        // She leaves: only he has anything to forget.
        a.close();
        assertEmote(b.next(), ChannelProtocol.EMOTE_STOP, 141);
        assertStatus(b.next(), 141, 0);
        b.send(ClientMessages.emoteStop());
        assertEmote(c.next(), ChannelProtocol.EMOTE_STOP, 142);
    }

    @Test
    void nobodyIsToldOfAPlayerBeforeTheirViewersAreNamed() throws Exception
    {
        // As the plugin sets it: who sees a player is the server's to say, and until it has, nobody.
        tracker.visibility().setSeenByDefault(false);
        FakePlayer alice = new FakePlayer("Alice", 151);
        FakePlayer bob = new FakePlayer("Bob", 152);
        Client a = connect(alice);
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(false, true));
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3)));
        a.send(ClientMessages.emotePlay("wave", "{}"));
        Thread.sleep(150);
        // Bob joins and is told nothing yet, nor is Alice of him.
        Client b = connect(bob);
        tracker.statuses().setAllowedFlags(session("Bob"), OxidePermissions.allowedFlags(false, true));
        b.send(ClientMessages.clientStatus(CLIENT, "1", pet(16)));
        b.send(petAt(8, 0, 8, 0));
        Thread.sleep(150);
        // The server names who sees whom: each is told of the other then. Bob, who is near
        // Alice, is told of her pet, of her emote and of no place, as her client gave none;
        // Alice is not near Bob's pet, and is told of it and not where it is.
        tracker.visibility().setSeenBy(session("Alice"), Collections.singletonList(session("Bob")));
        tracker.pets().setViewers(session("Alice"), Collections.singletonList(session("Bob")));
        tracker.visibility().setSeenBy(session("Bob"), Collections.singletonList(session("Alice")));
        assertStatus(b.next(), 151, pet(3));
        assertEmote(b.next(), ChannelProtocol.EMOTE_PLAY, 151);
        assertStatus(a.next(), 152, pet(16));
        // She comes near: now where it is, too.
        tracker.pets().setViewers(session("Bob"), Collections.singletonList(session("Alice")));
        assertPetState(a.next(), 152, 8, 0, 8, 0);
    }

    @Test
    void petStatesNeedThePetToBeShown() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 121);
        FakePlayer bob = new FakePlayer("Bob", 122);
        Client a = connect(alice);
        Client b = connect(bob);
        tracker.pets().setViewers(session("Alice"), Collections.singletonList(session("Bob")));

        // Without oxide.pets Bob hears of neither the pet nor where it is.
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3) | ChannelProtocol.FLAG_CLASSIC_WALK));
        a.send(petAt(16, 0, 16, 0));
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(true, false));
        assertStatus(b.next(), 121, ChannelProtocol.FLAG_CLASSIC_WALK);
        // With it he hears of the pet, and then where it is: what her client said before counts.
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(true, true));
        assertStatus(b.next(), 121, pet(3) | ChannelProtocol.FLAG_CLASSIC_WALK);
        assertPetState(b.next(), 121, 16, 0, 16, 0);
        // She puts it away: where it was is forgotten, and another pet is nowhere until her client says.
        a.send(ClientMessages.clientStatus(CLIENT, "1", ChannelProtocol.FLAG_CLASSIC_WALK));
        assertStatus(b.next(), 121, ChannelProtocol.FLAG_CLASSIC_WALK);
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(16) | ChannelProtocol.FLAG_CLASSIC_WALK));
        assertStatus(b.next(), 121, pet(16) | ChannelProtocol.FLAG_CLASSIC_WALK);
        a.send(petAt(-16, 0, 0, ChannelProtocol.PET_SPRINTING));
        assertPetState(b.next(), 121, -16, 0, 0, ChannelProtocol.PET_SPRINTING);
        // Half a state is no state: the channel ends, and Bob is told the pet is gone.
        a.send(new Wire.Writer(ChannelProtocol.PET_STATE).writeShort(1).writeShort(2).toFrame());
        assertStatus(b.next(), 121, 0);
    }

    @Test
    void aFloodOfPetStatesIsCutShort() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 131);
        FakePlayer bob = new FakePlayer("Bob", 132);
        Client a = connect(alice);
        Client b = connect(bob);
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(false, true));
        tracker.pets().setViewers(session("Alice"), Collections.singletonList(session("Bob")));
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3)));
        assertStatus(b.next(), 131, pet(3));

        // Twice what a second allows, at once. Bob is sent the newest that waits, so he may be
        // sent fewer than were passed on; the last he hears of is the last that was let by.
        int flood = PetRelay.MAX_STATES_PER_SECOND * 2;
        java.io.ByteArrayOutputStream burst = new java.io.ByteArrayOutputStream();
        for (int i = 1; i <= flood; i++) burst.write(petAt(i, 0, 0, 0));
        a.send(burst.toByteArray());
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3), "done"));
        int last = 0;
        int heard = 0;
        while (true)
        {
            Wire.Frame frame = b.next();
            if (frame.type == ChannelProtocol.PLAYER_STATUS) break;
            assertEquals(ChannelProtocol.PET_STATE, frame.type);
            DataInputStream body = frame.body();
            assertEquals(131, body.readInt());
            last = body.readShort();
            heard++;
        }
        assertEquals(PetRelay.MAX_STATES_PER_SECOND, last);
        assertTrue(heard >= 1 && heard <= PetRelay.MAX_STATES_PER_SECOND);
        // A second on, she is heard again.
        Thread.sleep(1100);
        a.send(petAt(-5, 0, 0, 0));
        assertPetState(b.next(), 131, -5, 0, 0, 0);
    }

    @Test
    void petNamesGoWithThePet() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 91);
        FakePlayer bob = new FakePlayer("Bob", 92);
        Client a = connect(alice);
        Client b = connect(bob);

        // A named pet without oxide.pets: Bob hears of neither.
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3), "&6Tibbles"));
        a.send(ClientMessages.emotePlay("wave", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);
        // With it, the name comes with the pet, color codes and all.
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(false, true));
        assertStatus(b.next(), 91, pet(3), "&6Tibbles");
        // Renamed, with the same pet: told again. A name that brings formatting of its own loses it.
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3), "  \u00a7kMr \u0007Chonks  "));
        assertStatus(b.next(), 91, pet(3), "kMr Chonks");
        // A late joiner is told the name too.
        FakePlayer carol = new FakePlayer("Carol", 93);
        Client c = connect(carol);
        assertStatus(c.next(), 91, pet(3), "kMr Chonks");
        // The name is dropped, and then the pet: a name alone is nothing to tell.
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3), ""));
        assertStatus(b.next(), 91, pet(3));
        a.send(ClientMessages.clientStatus(CLIENT, "1", 0, "Ghost"));
        assertStatus(b.next(), 91, 0);
        // An older client's status ends after the flags: a pet with no name.
        byte[] old = new Wire.Writer(ChannelProtocol.CLIENT_STATUS)
                .writeString(CLIENT, 64).writeString("0.9", 64).writeInt(pet(16)).toFrame();
        a.send(old);
        assertStatus(b.next(), 91, pet(16));
    }

    @Test
    void petNamesWaitForTheChatFilter() throws Exception
    {
        List<HydraSession> queued = java.util.Collections.synchronizedList(new ArrayList<>());
        tracker.pets().setNameChecker(queued::add);
        FakePlayer alice = new FakePlayer("Alice", 101);
        FakePlayer bob = new FakePlayer("Bob", 102);
        Client a = connect(alice);
        Client b = connect(bob);
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(false, true));
        java.util.function.Predicate<String> filter = name -> !ChannelProtocol.plainPetName(name).toLowerCase().contains("darn");

        // The pet shows at once; its name not before the filter has seen it.
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3), "Tibbles"));
        assertStatus(b.next(), 101, pet(3));
        awaitQueued(queued, 1);
        tracker.pets().checkName(queued.get(0), filter);
        assertStatus(b.next(), 101, pet(3), "Tibbles");

        // A name the filter blocks is shown to nobody: the old one goes, and the pet stays.
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3), "&4D&ca&4r&cn it"));
        assertStatus(b.next(), 101, pet(3));
        awaitQueued(queued, 2);
        tracker.pets().checkName(session("Alice"), filter);
        // Checking again, as the plugin does now and then, changes nothing while the answer is the same.
        tracker.pets().checkName(session("Alice"), filter);
        a.send(ClientMessages.emotePlay("wave", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);

        // The filter's rules change: the next check lets it by.
        tracker.pets().checkName(session("Alice"), name -> true);
        assertStatus(b.next(), 101, pet(3), "&4D&ca&4r&cn it");
        // And change back: it is taken away again.
        tracker.pets().checkName(session("Alice"), filter);
        assertStatus(b.next(), 101, pet(3));

        // No name needs no check.
        a.send(ClientMessages.clientStatus(CLIENT, "1", pet(3), ""));
        a.send(ClientMessages.emoteStop());
        assertEquals(ChannelProtocol.EMOTE_STOP, b.next().type);
        assertEquals(2, queued.size());
    }

    static void awaitQueued(List<HydraSession> queued, int count) throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + 5000;
        while (queued.size() < count)
        {
            assertTrue(System.currentTimeMillis() < deadline, "the pet name was never queued for its check");
            Thread.sleep(10);
        }
    }

    @Test
    void petNamesAreCleanedAndReadPlain()
    {
        assertEquals("Mr Chonks", ChannelProtocol.cleanPetName("  Mr\n Chonks\u0000 "));
        assertEquals("&6Gold", ChannelProtocol.cleanPetName("\u00a7&6Gold"));
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 40; i++) longName.append("\u00e9");
        assertEquals(32, ChannelProtocol.cleanPetName(longName.toString()).length());
        assertEquals("", ChannelProtocol.cleanPetName("   "));
        // What a filter reads: the name without its color codes; any other & is itself.
        assertEquals("Darn it", ChannelProtocol.plainPetName("&4D&ca&4r&Cn &rit"));
        assertEquals("Tom & Jerry &x", ChannelProtocol.plainPetName("Tom & Jerry &x"));
        assertEquals("R&", ChannelProtocol.plainPetName("&aR&"));
    }

    @Test
    void permissionsDecideTheFlagsOthersSee()
    {
        assertEquals(0, OxidePermissions.allowedFlags(false, false));
        assertEquals(ChannelProtocol.FLAG_CLASSIC_WALK, OxidePermissions.allowedFlags(true, false));
        assertEquals(0xFF02, OxidePermissions.allowedFlags(false, true));
        assertEquals(0xFF03, OxidePermissions.allowedFlags(true, true));
        assertEquals(ChannelProtocol.PUBLIC_FLAGS, OxidePermissions.allowedFlags(true, true));
        assertEquals("oxide.pets", OxidePermissions.PETS);
    }

    @Test
    void clientStatusIsRelayedToOtherPlayers() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 41);
        FakePlayer bob = new FakePlayer("Bob", 42);
        Client a = connect(alice);
        Client b = connect(bob);
        allowClassicWalk("Alice");

        // Only the flags others may see are passed on, and only when they change.
        a.send(ClientMessages.clientStatus(CLIENT, "1.2.3", ChannelProtocol.FLAG_CLASSIC_WALK | 0x40));
        assertStatus(b.next(), 41, ChannelProtocol.FLAG_CLASSIC_WALK);
        a.send(ClientMessages.clientStatus(CLIENT, "1.2.3", ChannelProtocol.FLAG_CLASSIC_WALK));
        a.send(ClientMessages.clientStatus(CLIENT, "1.2.3", 0));
        assertStatus(b.next(), 41, 0);

        // A status with nothing to show others is recorded and not relayed; the sender hears nothing.
        b.send(ClientMessages.clientStatus(CLIENT, "1.2.3", 0));
        b.send(ClientMessages.emotePlay("clap", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, a.next().type);
        for (HydraSession session : tracker.sessions()) assertEquals(CLIENT + " 1.2.3", session.getClient());
    }

    @Test
    void oxideClientsAreMarkedForOthers() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 141);
        FakePlayer bob = new FakePlayer("Bob", 142);
        Client a = connect(alice);
        Client b = connect(bob);

        // Alice's client says it is Oxide: Bob is told so, with no permission needed.
        a.send(ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.2", 0));
        assertStatus(b.next(), 141, ChannelProtocol.FLAG_OXIDE);
        // The mark goes alongside the flags she is allowed, and stays when they go.
        allowClassicWalk("Alice");
        a.send(ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.2", ChannelProtocol.FLAG_CLASSIC_WALK));
        assertStatus(b.next(), 141, ChannelProtocol.FLAG_OXIDE | ChannelProtocol.FLAG_CLASSIC_WALK);
        tracker.statuses().setAllowedFlags(session("Alice"), 0);
        assertStatus(b.next(), 141, ChannelProtocol.FLAG_OXIDE);

        // Another client cannot claim the mark by asking for the bit.
        b.send(ClientMessages.clientStatus(CLIENT, "1", ChannelProtocol.FLAG_OXIDE));
        b.send(ClientMessages.emotePlay("clap", "{}"));
        assertEquals(ChannelProtocol.EMOTE_PLAY, a.next().type);

        // Alice's channel ends: Bob forgets she was on Oxide.
        a.close();
        assertStatus(b.next(), 141, 0);
    }

    @Test
    void lateJoinersAreToldWhoIsOnOxide() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 151);
        Client a = connect(alice);
        a.send(ClientMessages.clientStatus("oxide", "1", 0));
        a.send(ClientMessages.emotePlay("sit", "{}"));
        Thread.sleep(150);

        FakePlayer bob = new FakePlayer("Bob", 152);
        Client b = connect(bob);
        assertStatus(b.next(), 151, ChannelProtocol.FLAG_OXIDE);
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);

        // Hidden from Bob, Alice is no longer marked for him; seen again, she is.
        tracker.visibility().setSeenBy(session("Alice"), Collections.emptyList());
        assertStatus(b.next(), 151, 0);
        assertEquals(ChannelProtocol.EMOTE_STOP, b.next().type);
        tracker.visibility().setSeenBy(session("Alice"), Collections.singletonList(session("Bob")));
        assertStatus(b.next(), 151, ChannelProtocol.FLAG_OXIDE);
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);
    }

    @Test
    void lateJoinersAreToldWhoWalksClassic() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 51);
        Client a = connect(alice);
        allowClassicWalk("Alice");
        a.send(ClientMessages.clientStatus(CLIENT, "1", ChannelProtocol.FLAG_CLASSIC_WALK));
        a.send(ClientMessages.emotePlay("sit", "{}"));
        Thread.sleep(150);

        FakePlayer bob = new FakePlayer("Bob", 52);
        Client b = connect(bob);
        assertStatus(b.next(), 51, ChannelProtocol.FLAG_CLASSIC_WALK);
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);

        // Alice leaves: Bob's client forgets both.
        tracker.untrack("Alice");
        assertEquals(ChannelProtocol.EMOTE_STOP, b.next().type);
        assertStatus(b.next(), 51, 0);
    }

    @Test
    void channelDroppingClearsTheStatus() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 61);
        FakePlayer bob = new FakePlayer("Bob", 62);
        Client a = connect(alice);
        Client b = connect(bob);
        allowClassicWalk("Alice");
        a.send(ClientMessages.clientStatus(CLIENT, "1", ChannelProtocol.FLAG_CLASSIC_WALK));
        assertStatus(b.next(), 61, ChannelProtocol.FLAG_CLASSIC_WALK);
        a.close();
        assertStatus(b.next(), 61, 0);
    }

    @Test
    void permissionsAreSentWhenTheyChange() throws Exception
    {
        List<HydraSession> attached = Collections.synchronizedList(new ArrayList<>());
        tracker.setAttachListener(attached::add);
        FakePlayer alice = new FakePlayer("Alice", 71);
        FakePlayer bob = new FakePlayer("Bob", 72);
        Client a = connect(alice);
        Client b = connect(bob);
        long deadline = System.currentTimeMillis() + 5000;
        while (attached.size() < 2)
        {
            assertTrue(System.currentTimeMillis() < deadline, "the attach listener was not told");
            Thread.sleep(10);
        }
        HydraSession session = attached.get(0);
        assertEquals("Alice", session.getPlayer().getName());

        List<String> staff = Arrays.asList("-oxide.staff.vanish", "oxide.staff.*");
        tracker.statuses().sendPermissions(session, staff);
        // The same list again is not re-sent; an empty list, a revocation, is.
        tracker.statuses().sendPermissions(session, new ArrayList<>(staff));
        tracker.statuses().sendPermissions(session, Collections.<String>emptyList());

        Wire.Frame first = a.next();
        assertEquals(ChannelProtocol.PERMISSIONS, first.type);
        assertEquals(staff, ClientMessages.readPermissions(first.body()));
        Wire.Frame second = a.next();
        assertEquals(ChannelProtocol.PERMISSIONS, second.type);
        assertTrue(ClientMessages.readPermissions(second.body()).isEmpty());

        // A player with none is still told so, once: the client then knows the list has arrived.
        tracker.statuses().sendPermissions(attached.get(1), Collections.<String>emptyList());
        tracker.statuses().sendPermissions(attached.get(1), Collections.<String>emptyList());
        a.send(ClientMessages.emotePlay("wave", "{}"));
        Wire.Frame none = b.next();
        assertEquals(ChannelProtocol.PERMISSIONS, none.type);
        assertTrue(ClientMessages.readPermissions(none.body()).isEmpty());
        // Nobody is sent anyone else's permissions: the next thing Bob sees is the emote.
        assertEquals(ChannelProtocol.EMOTE_PLAY, b.next().type);
    }

    @Test
    void onlyOxideNodesAreSent()
    {
        String longNode = "oxide." + String.join("", Collections.nCopies(ChannelProtocol.MAX_PERMISSION, "x"));
        assertEquals(Arrays.asList("oxide.staff.flight", "-oxide.staff.vanish", "oxide.*", "oxide"),
                OxidePermissions.filter(new String[] {
                        "essentials.fly", "oxide.staff.flight", "*", "-oxide.staff.vanish", "-essentials.god",
                        null, "oxide.*", "oxide.staff.flight", "modifyworld.oxide", "Oxide.caps", longNode, "oxide"
                }));
        assertTrue(OxidePermissions.filter(null).isEmpty());
        assertTrue(OxidePermissions.filter(new String[0]).isEmpty());

        String[] many = new String[ChannelProtocol.MAX_PERMISSIONS + 10];
        for (int i = 0; i < many.length; i++) many[i] = "oxide.node" + i;
        List<String> capped = OxidePermissions.filter(many);
        assertEquals(ChannelProtocol.MAX_PERMISSIONS, capped.size());
        // What the filter keeps always fits one frame.
        assertTrue(ChannelProtocol.permissions(capped).length <= ChannelProtocol.MAX_FRAME);
    }

    @Test
    void hydraBitsMatchOxidesLoginMarker()
    {
        // Oxide sends 0b0000_0101; Poseidon splits it most significant bit first.
        byte marker = 0b0000_0101;
        boolean[] bits = new boolean[8];
        for (int i = 0; i < 8; i++) bits[i] = (marker & (0x80 >> i)) != 0;
        assertTrue(PlayerHandler.isHydraClient(bits));
        assertFalse(PlayerHandler.isHydraClient(new boolean[8]));
        assertFalse(PlayerHandler.isHydraClient(null));
    }

    static ChannelProtocol.Listed listed(String name, String displayName, int flags)
    {
        return new ChannelProtocol.Listed(name, displayName, flags, ChannelProtocol.UNKNOWN_PING);
    }

    static void assertPlayerList(Wire.Frame frame, ChannelProtocol.Listed... players) throws IOException
    {
        assertNotNull(frame);
        assertEquals(ChannelProtocol.PLAYER_LIST, frame.type);
        DataInputStream body = frame.body();
        assertEquals(Arrays.asList(players), ClientMessages.readPlayerList(body));
        assertEquals(0, body.available());
    }

    @Test
    void playerListsMarkOxidePlayersAndGoOutWhenTheyChange() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 161);
        FakePlayer bob = new FakePlayer("Bob", 162);
        Client a = connect(alice);
        Client b = connect(bob);
        a.send(ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.2", 0));
        assertStatus(b.next(), 161, ChannelProtocol.FLAG_OXIDE);

        // Bob's list: Alice, who plays on Oxide; himself, under his nickname; and Carol, who has
        // no channel. Only the server's word says who is on Oxide, whatever the plugin passed.
        List<ChannelProtocol.Listed> online = Arrays.asList(
                listed("Alice", "", 0),
                listed("Bob", "~Bobby", ChannelProtocol.FLAG_OXIDE),
                listed("Carol", "", 0));
        tracker.playerLists().set(session("Bob"), online);
        assertPlayerList(b.next(),
                listed("Alice", "", ChannelProtocol.FLAG_OXIDE), listed("Bob", "~Bobby", 0), listed("Carol", "", 0));
        // The same list again is not sent; Carol leaving is.
        tracker.playerLists().set(session("Bob"), online);
        tracker.playerLists().set(session("Bob"), online.subList(0, 2));
        assertPlayerList(b.next(), listed("Alice", "", ChannelProtocol.FLAG_OXIDE), listed("Bob", "~Bobby", 0));

        // Alice's channel ends: she is listed as any other player from then on.
        a.close();
        assertStatus(b.next(), 161, 0);
        tracker.playerLists().set(session("Bob"), online.subList(0, 2));
        assertPlayerList(b.next(), listed("Alice", "", 0), listed("Bob", "~Bobby", 0));
    }

    @Test
    void aPlayerListAlwaysFitsOneFrame() throws IOException
    {
        // 100 characters of two bytes each, and 200 for the display name.
        String longName = String.join("", Collections.nCopies(100, "\u00e9"));
        List<ChannelProtocol.Listed> many = new ArrayList<>();
        for (int i = 0; i < ChannelProtocol.MAX_LISTED_PLAYERS + 5; i++)
            many.add(listed(longName, longName + longName, ChannelProtocol.FLAG_OXIDE));
        byte[] frame = ChannelProtocol.playerList(many);
        assertTrue(frame.length <= ChannelProtocol.MAX_FRAME);
        List<ChannelProtocol.Listed> read = ClientMessages.readPlayerList(
                Wire.readFrame(new ByteArrayInputStream(frame), ChannelProtocol.MAX_FRAME).body());
        assertEquals(ChannelProtocol.MAX_LISTED_PLAYERS, read.size());
        // Names too long are cut short at a character.
        assertEquals(longName.substring(0, 32), read.get(0).name);
        assertEquals(longName.substring(0, 100) + longName.substring(0, 28), read.get(0).displayName);
        assertEquals("ab", Wire.fit("ab\uD83D\uDE00", 5));
        assertEquals("ab\uD83D\uDE00", Wire.fit("ab\uD83D\uDE00", 6));
        // A ping is told in a short: a longer one as the longest, none below 0 but the unknown.
        assertEquals(ChannelProtocol.MAX_PING, new ChannelProtocol.Listed("A", "", 0, 100_000).ping);
        assertEquals(ChannelProtocol.UNKNOWN_PING, new ChannelProtocol.Listed("A", "", 0, -7).ping);
    }

    /** The ping id in a PING frame. */
    static int pingId(Wire.Frame frame) throws IOException
    {
        assertNotNull(frame);
        assertEquals(ChannelProtocol.PING, frame.type);
        return frame.body().readInt();
    }

    @Test
    void pingsAreTimedAndListed() throws Exception
    {
        FakePlayer alice = new FakePlayer("Alice", 171);
        FakePlayer bob = new FakePlayer("Bob", 172);
        Client a = connect(alice);
        Client b = connect(bob);
        assertEquals(ChannelProtocol.UNKNOWN_PING, tracker.playerLists().pingOf("Alice"));

        // Both are pinged at once; Alice answers with another id first, which does not count.
        tracker.playerLists().pingAll();
        int id = pingId(a.next());
        assertEquals(id, pingId(b.next()));
        a.send(ChannelProtocol.ping(id + 1));
        Thread.sleep(30);
        a.send(ChannelProtocol.ping(id));
        long deadline = System.currentTimeMillis() + 5000;
        while (tracker.playerLists().pingOf("Alice") == ChannelProtocol.UNKNOWN_PING)
        {
            assertTrue(System.currentTimeMillis() < deadline, "Alice's answer was never timed");
            Thread.sleep(10);
        }
        int ping = tracker.playerLists().pingOf("Alice");
        assertTrue(ping >= 30 && ping < 5000, "Alice's ping " + ping);
        // Bob never answers: his ping stays unknown, and so does that of a player with no channel.
        tracker.playerLists().set(session("Bob"), Arrays.asList(
                new ChannelProtocol.Listed("Alice", ""), new ChannelProtocol.Listed("Bob", ""),
                new ChannelProtocol.Listed("Carol", "")));
        assertPlayerList(b.next(), new ChannelProtocol.Listed("Alice", "", 0, ping), listed("Bob", "", 0),
                listed("Carol", "", 0));
        // An answer a second time counts for nothing.
        a.send(ChannelProtocol.ping(id));
        Thread.sleep(50);
        assertEquals(ping, tracker.playerLists().pingOf("Alice"));
    }
}
