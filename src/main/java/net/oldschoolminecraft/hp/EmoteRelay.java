package net.oldschoolminecraft.hp;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * Emotes (EMOTE_PLAY, EMOTE_STOP): one player's client says it started or stopped one, and everyone
 * who can see that player is told, with the clip, so their clients play it too. One who can newly
 * see the player is told of the emote already playing, and how long it has been.
 */
public final class EmoteRelay
{
    /** The shortest gap between two emotes from one player; faster ones are dropped. */
    static final long MIN_PLAY_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    /** One player's emote. Guarded by the tracker's lock. */
    static final class State
    {
        /** The emote this player is playing; null for none. */
        private Playing playing;
        /** When this player last started an emote, for the rate limit. */
        private long lastPlayNanos;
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

    private final ConnectionTracker tracker;

    EmoteRelay(ConnectionTracker tracker)
    {
        this.tracker = tracker;
    }

    /** A client's EMOTE_PLAY: its emote's id and its clip's JSON, neither of them empty. */
    void onPlay(HydraSession session, DataInputStream body) throws IOException
    {
        String id = ChannelProtocol.readString(body, ChannelProtocol.MAX_EMOTE_ID);
        String clip = ChannelProtocol.readText(body, ChannelProtocol.MAX_CLIP);
        if (id.isEmpty() || clip.isEmpty()) throw new IOException("empty emote");
        long now = System.nanoTime();
        synchronized (tracker.lock)
        {
            State emote = session.emote;
            if (emote.lastPlayNanos != 0 && now - emote.lastPlayNanos < MIN_PLAY_INTERVAL_NANOS) return;
            emote.lastPlayNanos = now;
            emote.playing = new Playing(id, clip, now);
            // Under the lock, as a status is: who sees the player may be changing meanwhile.
            tracker.visibility().tellViewers(session, emote.playing.frameFor(session.getPlayer().getEntityId(), now));
        }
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
