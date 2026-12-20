package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.HydraSession;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Who can see whom. What a player's client says (their status, their emotes, where their pet is)
 * goes only to the players who can see that player, so that nothing of a hidden player, a vanished
 * one, reaches anyone they are hidden from. The plugin names who can see each player
 * ({@link #setSeenBy}); this tells the others what changes for them when that does.
 */
public class Visibility
{
    /** One player's viewers. Guarded by the tracker's lock. */
    public static class State
    {
        /** The channels whose players can see this one; null until they are named. */
        private HydraSession[] seenBy;
    }

    private final ConnectionTracker tracker;
    /** Whether a player nobody has named the viewers of yet is seen by everyone, or by nobody. */
    private volatile boolean seenByDefault = true;

    Visibility(ConnectionTracker tracker)
    {
        this.tracker = tracker;
    }

    /**
     * Whether a player nobody has named the viewers of ({@link #setSeenBy}) is seen by everyone.
     * It is so to begin with. The plugin turns it off, so that a player who is hidden as they join
     * is told of to nobody in the moment before it has named who sees them.
     */
    public void setSeenByDefault(boolean seen)
    {
        seenByDefault = seen;
    }

    /** Whether `viewer`'s player can see `owner`'s, and so is told of them. Holds the lock. */
    boolean sees(HydraSession viewer, HydraSession owner)
    {
        HydraSession[] seenBy = owner.visibility.seenBy;
        if (seenBy == null) return seenByDefault;
        for (HydraSession named : seenBy)
            if (named == viewer) return true;
        return false;
    }

    /** The open channels whose players can see `session`'s. Holds the lock. */
    List<HydraSession> viewersOf(HydraSession session)
    {
        Collection<HydraSession> all = tracker.liveSessions();
        List<HydraSession> viewers = new ArrayList<>(all.size());
        for (HydraSession other : all)
            if (other != session && sees(other, session)) viewers.add(other);
        return viewers;
    }

    /** Sends `frame` to everyone who can see `session`'s player. Holds the lock. */
    void tellViewers(HydraSession session, byte[] frame)
    {
        for (HydraSession viewer : viewersOf(session)) viewer.send(frame);
    }

    /**
     * Who can see `session`'s player, from now on: the plugin names them (Bukkit's
     * {@code Player.canSee}) and names them again whenever that may have changed. Only they are
     * told of the player's status (the classic walk, the pet and its name), emotes and pet's place.
     *
     * One who can newly see the player is told what the others already know: the status, the emote
     * being played, and where the pet is if they are among those told that. One who no longer can
     * is told the player has no status and plays no emote, which is what a client knows of a player
     * it never heard of; it learns nothing from that it did not learn from the player vanishing.
     */
    public void setSeenBy(HydraSession session, Collection<HydraSession> viewers)
    {
        HydraSession[] named = viewers.toArray(HydraSession.NOBODY);
        synchronized (tracker.lock)
        {
            // The same as before, which is what it nearly always is.
            if (session.visibility.seenBy != null && Arrays.equals(session.visibility.seenBy, named)) return;
            List<HydraSession> before = viewersOf(session);
            session.visibility.seenBy = named;
            List<HydraSession> after = viewersOf(session);
            for (HydraSession viewer : after)
            {
                if (before.contains(viewer)) continue;
                tracker.statuses().tellAbout(session, viewer);
                tracker.emotes().tellAbout(session, viewer, System.nanoTime());
                tracker.pets().tellAbout(session, viewer);
            }
            for (HydraSession viewer : before)
            {
                if (after.contains(viewer)) continue;
                tracker.statuses().forgetFor(session, viewer);
                tracker.emotes().forgetFor(session, viewer);
            }
        }
    }
}
