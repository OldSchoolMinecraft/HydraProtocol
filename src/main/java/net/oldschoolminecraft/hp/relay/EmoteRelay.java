package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.data.EmotePolicy;
import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;
import net.oldschoolminecraft.hp.util.EmoteHash;
import net.oldschoolminecraft.hp.util.OxidePermissions;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Emotes (EMOTE_PLAY, EMOTE_STOP): one player's client says it started or stopped one, and everyone
 * who can see that player is told, with the clip, so their clients play it too. One who can newly
 * see the player is told of the emote already playing, and how long it has been.
 *
 * <p>The server's {@link EmotePolicy} decides which emotes are passed on, by the fingerprint of
 * their clip ({@link EmoteHash}). One it does not allow reaches nobody: its player's client is sent
 * EMOTE_DENIED, and the others are told the emote that player was playing before has stopped, as
 * their client has moved on from it. The last plays are kept ({@link #recent}) so that an operator
 * can allow one by its player's name.
 */
public class EmoteRelay
{
    /** The shortest gap between two emotes from one player; faster ones are dropped. */
    static final long MIN_PLAY_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    /** How many of the last plays {@link #recent} keeps. */
    static final int RECENT = 20;

    /** One player's emote. Guarded by the tracker's lock. */
    public static class State
    {
        /** The emote this player is playing; null for none. */
        private Playing playing;
        /** When this player last started an emote, for the rate limit. */
        private long lastPlayNanos;
        /** The player may play any emote, whatever the policy ({@link OxidePermissions#EMOTES_ANY}). */
        private boolean unrestricted;
    }

    private static final class Playing
    {
        final String id;
        final String clip;
        final long startedNanos;

        Playing(String id, String clip, long startedNanos)
        {
            this.id = id;
            this.clip = clip;
            this.startedNanos = startedNanos;
        }

        byte[] frameFor(int entityId, long now)
        {
            int elapsedMillis = (int) Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(now - startedNanos));
            return ChannelProtocol.emotePlayed(entityId, elapsedMillis, id, clip);
        }
    }

    /** An emote a player played: who, its id, its clip's fingerprint, and whether it was passed on. */
    public static final class Played
    {
        public final String player;
        public final String id;
        public final String hash;
        public final boolean allowed;

        Played(String player, String id, String hash, boolean allowed)
        {
            this.player = player;
            this.id = id;
            this.hash = hash;
            this.allowed = allowed;
        }
    }

    private final ConnectionTracker tracker;
    private volatile EmotePolicy policy = EmotePolicy.ALLOW_ALL;
    /** The last plays, newest first. Guarded by the tracker's lock. */
    private final Deque<Played> recent = new ArrayDeque<>();

    EmoteRelay(ConnectionTracker tracker)
    {
        this.tracker = tracker;
    }

    public EmotePolicy policy()
    {
        return policy;
    }

    /** The policy from now on. Emotes already playing play on. */
    public void setPolicy(EmotePolicy policy)
    {
        this.policy = policy;
    }

    /** Whether `session`'s player may play any emote, whatever the policy. */
    public void setUnrestricted(HydraSession session, boolean unrestricted)
    {
        synchronized (tracker.lock)
        {
            session.emote.unrestricted = unrestricted;
        }
    }

    /** The last {@link #RECENT} plays, newest first. */
    public List<Played> recent()
    {
        synchronized (tracker.lock)
        {
            return new ArrayList<>(recent);
        }
    }

    /** A client's EMOTE_PLAY: its emote's id and its clip's JSON, neither of them empty. */
    void onPlay(HydraSession session, DataInputStream body) throws IOException
    {
        String id = Wire.readString(body, ChannelProtocol.MAX_EMOTE_ID);
        String clip = Wire.readText(body, ChannelProtocol.MAX_CLIP);
        if (id.isEmpty() || clip.isEmpty()) throw new IOException("empty emote");
        long now = System.nanoTime();
        boolean unrestricted;
        synchronized (tracker.lock)
        {
            State emote = session.emote;
            if (emote.lastPlayNanos != 0 && now - emote.lastPlayNanos < MIN_PLAY_INTERVAL_NANOS) return;
            emote.lastPlayNanos = now;
            unrestricted = emote.unrestricted;
        }
        // Outside the lock: a long clip takes a moment. Only the network thread plays emotes.
        // Every play is hashed, allowed or not, so /hydranet emotes recent can name any of them.
        String hash = EmoteHash.of(clip);
        boolean allowed = unrestricted || policy.allows(hash);
        String name = session.getPlayer().getName();
        synchronized (tracker.lock)
        {
            remember(new Played(name, id, hash, allowed));
            int entityId = session.getPlayer().getEntityId();
            if (!allowed)
            {
                session.send(ChannelProtocol.emoteDenied(id, "This server does not allow that emote."));
                if (session.emote.playing != null)
                {
                    session.emote.playing = null;
                    tracker.visibility().tellViewers(session, ChannelProtocol.emoteStopped(entityId));
                }
                return;
            }
            session.emote.playing = new Playing(id, clip, now);
            // Under the lock, as a status is: who sees the player may be changing meanwhile.
            tracker.visibility().tellViewers(session, session.emote.playing.frameFor(entityId, now));
        }
        if (!allowed) System.out.println("[HydraProtocol] " + name + "'s emote \"" + id + "\" is not allowed: " + hash);
    }

    /** Holds the lock. */
    private void remember(Played played)
    {
        recent.addFirst(played);
        while (recent.size() > RECENT) recent.removeLast();
    }

    /** `session`'s player's emote ended (its EMOTE_STOP, or the channel's end): the others are told. */
    void stop(HydraSession session)
    {
        synchronized (tracker.lock)
        {
            if (session.emote.playing == null) return;
            session.emote.playing = null;
            tracker.visibility().tellViewers(session, ChannelProtocol.emoteStopped(session.getPlayer().getEntityId()));
        }
    }

    /** Tells `viewer`, who can newly see `owner`'s player, of the emote it is playing. Holds the lock. */
    void tellAbout(HydraSession owner, HydraSession viewer, long now)
    {
        Playing playing = owner.emote.playing;
        if (playing != null) viewer.send(playing.frameFor(owner.getPlayer().getEntityId(), now));
    }

    /** Tells `viewer`, who can no longer see `owner`'s player, that it plays no emote. Holds the lock. */
    void forgetFor(HydraSession owner, HydraSession viewer)
    {
        if (owner.emote.playing != null) viewer.send(ChannelProtocol.emoteStopped(owner.getPlayer().getEntityId()));
    }
}
