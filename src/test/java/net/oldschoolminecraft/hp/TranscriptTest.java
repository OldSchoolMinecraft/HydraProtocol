package net.oldschoolminecraft.hp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * One scripted session of three players, run through the real listener, the tracker and each
 * player's channel, with every frame each client is sent written down in the order it came, step by
 * step, and compared with {@code golden/transcript.txt}. It goes down every path the tracker has
 * (joining, statuses, permissions, who sees whom, pets and their names, emotes, the player list,
 * pings, voice settings, a second channel, leaving, a bad frame and shutting down), so a change to
 * what any client is told, or in what order, shows here.
 *
 * The plugin's own settings are used: nobody is seen until named, and voice chat is on.
 */
class TranscriptTest
{
    /** How long a step's frames are given to arrive; a channel's close takes longer. */
    private static final long SETTLE_MILLIS = 200;
    private static final long CLOSE_SETTLE_MILLIS = 2500;

    private ConnectionTracker tracker;
    private ConnectionListener listener;
    private final Map<String, ChannelTest.Client> clients = new LinkedHashMap<>();
    private final List<String> callbacks = Collections.synchronizedList(new ArrayList<>());
    private final StringBuilder transcript = new StringBuilder();

    @BeforeEach
    void start() throws IOException
    {
        tracker = new ConnectionTracker(30, TimeUnit.SECONDS);
        tracker.voice().setSettings(new VoiceSettings(true, 48, 24000));
        tracker.visibility().setSeenByDefault(false);
        tracker.setAttachListener(session -> callbacks.add("attached " + session.getPlayer().getName()));
        tracker.pets().setNameChecker(session -> callbacks.add("pet name to check for " + session.getPlayer().getName()));
        listener = new ConnectionListener("127.0.0.1", 0, tracker);
        listener.start();
    }

    @AfterEach
    void stop()
    {
        for (ChannelTest.Client client : clients.values()) client.close();
        listener.shutdown();
        tracker.closeAll();
    }

    private HydraSession session(String name)
    {
        for (HydraSession session : tracker.sessions())
            if (session.getPlayer().getName().equals(name)) return session;
        return fail(name + " has no channel");
    }

    private List<HydraSession> sessions(String... names)
    {
        List<HydraSession> found = new ArrayList<>();
        for (String name : names) found.add(session(name));
        return found;
    }

    /** Opens a channel for `player` under the label `as` (a second channel needs another label). */
    private void connect(String as, ChannelTest.FakePlayer player) throws Exception
    {
        ChannelTest.Client client = new ChannelTest.Client(listener.getLocalPort(), tracker.tokens().issue(player));
        client.stream.setReadTimeout(40);
        clients.put(as, client);
        long deadline = System.currentTimeMillis() + 5000;
        while (!tracker.isConnected(player.getName()) || !session(player.getName()).getPlayer().equals(player))
        {
            if (System.currentTimeMillis() > deadline) fail(as + " never connected");
            Thread.sleep(10);
        }
    }

    private void send(String as, byte[] frame) throws IOException
    {
        clients.get(as).send(frame);
    }

    /** Writes down, under `step`, what each client was sent since the last step. */
    private void step(String step) throws Exception
    {
        step(step, SETTLE_MILLIS);
    }

    private void step(String step, long settleMillis) throws Exception
    {
        Thread.sleep(settleMillis);
        transcript.append("== ").append(step).append('\n');
        List<String> heard;
        synchronized (callbacks)
        {
            heard = new ArrayList<>(callbacks);
            callbacks.clear();
        }
        Collections.sort(heard);
        for (String callback : heard) transcript.append("  * ").append(callback).append('\n');
        for (Map.Entry<String, ChannelTest.Client> entry : new ArrayList<>(clients.entrySet()))
        {
            while (true)
            {
                ChannelProtocol.Frame frame;
                try
                {
                    frame = entry.getValue().next();
                } catch (SocketTimeoutException e) {
                    break;
                } catch (IOException e) {
                    frame = null;
                }
                if (frame == null)
                {
                    transcript.append("  ").append(entry.getKey()).append(" <- (channel ended)\n");
                    clients.remove(entry.getKey()).close();
                    break;
                }
                transcript.append("  ").append(entry.getKey()).append(" <- ").append(describe(frame)).append('\n');
            }
        }
    }

    /** A frame's type and bytes; an emote's time since it began, which the clock decides, is left out. */
    private static String describe(ChannelProtocol.Frame frame)
    {
        String payload = Golden.hex(frame.payload);
        if (frame.type == ChannelProtocol.EMOTE_PLAY && frame.payload.length >= 8)
            payload = payload.substring(0, 8) + "(elapsed)" + payload.substring(16);
        return String.format("%02x %s", frame.type, payload);
    }

    private static int pet(int number, boolean young)
    {
        return number << ChannelProtocol.PET_SHIFT | (young ? ChannelProtocol.FLAG_PET_YOUNG : 0);
    }

    @Test
    void everyClientIsToldWhatItWasToldBefore() throws Exception
    {
        ChannelTest.FakePlayer alice = new ChannelTest.FakePlayer("Alice", 101);
        ChannelTest.FakePlayer bob = new ChannelTest.FakePlayer("Bob", 202);
        ChannelTest.FakePlayer carol = new ChannelTest.FakePlayer("Carol", 303);
        int kitten = ChannelProtocol.FLAG_CLASSIC_WALK | pet(5, true);

        connect("alice", alice);
        step("alice joins");
        connect("bob", bob);
        step("bob joins");
        tracker.visibility().setSeenBy(session("Alice"), sessions("Bob"));
        tracker.visibility().setSeenBy(session("Bob"), sessions("Alice"));
        step("alice and bob see each other");

        send("alice", ChannelProtocol.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.0", kitten, "Bo"));
        step("alice says she is Oxide, walks classic and has a young pet called Bo");
        tracker.statuses().setAllowedFlags(session("Alice"), OxidePermissions.allowedFlags(true, true));
        step("alice's permissions allow the walk and the pet");
        tracker.pets().checkName(session("Alice"), name -> true);
        step("the filter lets Bo by");
        tracker.statuses().sendPermissions(session("Alice"), Arrays.asList("oxide.pets", "-oxide.fly"));
        tracker.statuses().sendPermissions(session("Alice"), Arrays.asList("oxide.pets", "-oxide.fly"));
        step("alice is sent her permissions, twice the same");

        tracker.pets().setViewers(session("Alice"), sessions("Bob", "Alice"));
        send("alice", ChannelProtocol.petState(32, 0, -64, 64, -3, ChannelProtocol.PET_SITTING));
        step("bob is near alice's pet, and it sits");
        send("alice", ChannelProtocol.petState(0, ChannelProtocol.MAX_PET_OFFSET + 1, 0, 0, 0, 0));
        step("alice's pet is said to be too far away");
        send("bob", ChannelProtocol.emotePlay("wave", "{\"clip\":1}"));
        step("bob waves");

        connect("carol", carol);
        step("carol joins, seen by nobody yet");
        tracker.visibility().setSeenBy(session("Alice"), sessions("Bob", "Carol"));
        step("carol can see alice");
        tracker.visibility().setSeenBy(session("Bob"), sessions("Alice", "Carol"));
        step("carol can see bob");
        tracker.pets().setViewers(session("Alice"), sessions("Bob", "Carol"));
        step("carol is near alice's pet");
        tracker.visibility().setSeenBy(session("Carol"), sessions("Alice", "Bob"));
        send("carol", ChannelProtocol.clientStatus("Tester", "2", ChannelProtocol.FLAG_CLASSIC_WALK, ""));
        tracker.statuses().setAllowedFlags(session("Carol"), OxidePermissions.allowedFlags(true, false));
        step("carol walks classic on another client");

        List<ChannelProtocol.Listed> online = Arrays.asList(new ChannelProtocol.Listed("Alice", ""),
                new ChannelProtocol.Listed("Bob", "§cBobby"), new ChannelProtocol.Listed("Carol", ""),
                new ChannelProtocol.Listed("Dave", ""));
        tracker.playerLists().set(session("Carol"), online);
        tracker.playerLists().set(session("Carol"), online);
        step("carol is sent the player list, twice the same");
        tracker.playerLists().pingAll();
        step("everyone is pinged");

        tracker.voice().setMaySpeak(session("Alice"), true);
        step("alice may speak");
        send("bob", ChannelProtocol.voiceState(true));
        step("bob, not on Oxide, turns voice chat on");
        send("alice", ChannelProtocol.voiceState(true));
        step("alice turns voice chat on");
        tracker.voice().setSettings(VoiceSettings.OFF);
        step("the server turns voice chat off");

        send("alice", ChannelProtocol.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.0", ChannelProtocol.FLAG_CLASSIC_WALK, "Bo"));
        step("alice puts her pet away");
        send("alice", ChannelProtocol.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.0", kitten, "Bo"));
        step("alice takes it out again");
        tracker.statuses().setAllowedFlags(session("Alice"), 0);
        step("alice loses her permissions");
        tracker.visibility().setSeenBy(session("Alice"), sessions("Bob"));
        step("carol can no longer see alice");
        tracker.visibility().setSeenBy(session("Bob"), sessions("Alice"));
        step("carol can no longer see bob");
        send("bob", ChannelProtocol.emoteStop());
        step("bob stops waving");

        connect("alice again", alice);
        step("alice opens a second channel", CLOSE_SETTLE_MILLIS);
        tracker.untrack("bob");
        step("bob leaves the game", CLOSE_SETTLE_MILLIS);
        send("carol", ChannelProtocol.hello("again"));
        step("carol says HELLO twice", CLOSE_SETTLE_MILLIS);
        tracker.closeAll();
        step("the server shuts down", CLOSE_SETTLE_MILLIS);

        Golden.check("transcript.txt", transcript.toString());
    }
}
