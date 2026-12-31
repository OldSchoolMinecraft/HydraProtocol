package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Each client's player list (PLAYER_LIST), and the pings it shows (PING): every few seconds every
 * client is sent a PING, and the time its answer takes, smoothed, is its player's ping.
 */
public class PlayerListRelay
{
    /** One player's list and ping. Guarded by the tracker's lock. */
    public static class State
    {
        /** The player list this client was last sent; null before the first. */
        private List<ChannelProtocol.Listed> listed;
        /** The PING this client was last sent and when, 0 once answered. */
        private int pingId;
        private long pingSentNanos;
        /** How long this client takes to answer a PING, smoothed, in milliseconds; unknown before its first answer. */
        private int ping = ChannelProtocol.UNKNOWN_PING;
    }

    private final ConnectionTracker tracker;
    /** The id of the last PING sent ({@link #pingAll}). Guarded by the tracker's lock. */
    private int lastPingId;

    PlayerListRelay(ConnectionTracker tracker)
    {
        this.tracker = tracker;
    }

    /**
     * The players `viewer`'s client lists, from now on: the plugin names everyone online the viewer's
     * player can see, themself among them, and names them again whenever that may have changed. Each
     * is listed with those of the flags the others are told of them that say what they play with
     * ({@link ChannelProtocol#LISTED_FLAGS}), so a player whose channel ends is listed without them,
     * and with the ping their channel measured, or else the one `players` has. The client is sent the list only when it is not the
     * one it was last sent.
     */
    public void set(HydraSession viewer, List<ChannelProtocol.Listed> players)
    {
        synchronized (tracker.lock)
        {
            int count = Math.min(players.size(), ChannelProtocol.MAX_LISTED_PLAYERS);
            List<ChannelProtocol.Listed> listed = new ArrayList<>(count);
            for (ChannelProtocol.Listed player : players.subList(0, count))
            {
                HydraSession session = tracker.session(player.name);
                if (session == null)
                    listed.add(player.with(0, player.ping));
                else
                    listed.add(player.with(tracker.statuses().listedFlags(session), session.list.ping));
            }
            if (listed.equals(viewer.list.listed)) return;
            viewer.list.listed = listed;
            // Under the lock, so two lists reach the client in the order they were made.
            viewer.send(ChannelProtocol.playerList(listed));
        }
    }

    /**
     * Sends every client a PING, all at once, so that the pings in the player lists change
     * together. A client that has not answered the last one yet is sent another all the same: the
     * late answer no longer counts.
     */
    public void pingAll()
    {
        long now = System.nanoTime();
        synchronized (tracker.lock)
        {
            lastPingId++;
            for (HydraSession session : tracker.liveSessions())
            {
                session.list.pingId = lastPingId;
                session.list.pingSentNanos = now;
                session.send(ChannelProtocol.ping(lastPingId));
            }
        }
    }

    /**
     * `session`'s client answered the PING `id`. Its ping takes the time since, as release
     * 1.6.4's NetServerHandler does a keep-alive's: a quarter of the new time and three quarters
     * of the old. A late or unknown answer is ignored.
     */
    void onPong(HydraSession session, int id)
    {
        long now = System.nanoTime();
        synchronized (tracker.lock)
        {
            State list = session.list;
            if (id != list.pingId || list.pingSentNanos == 0) return;
            int took = (int) Math.min(ChannelProtocol.MAX_PING, TimeUnit.NANOSECONDS.toMillis(now - list.pingSentNanos));
            list.pingSentNanos = 0;
            list.ping = list.ping < 0 ? took : (list.ping * 3 + took) / 4;
        }
    }

    /** `name`'s ping as their channel measured it, for tests and /hydranet status. */
    public int pingOf(String name)
    {
        HydraSession session = tracker.session(name);
        if (session == null) return ChannelProtocol.UNKNOWN_PING;
        synchronized (tracker.lock)
        {
            return session.list.ping;
        }
    }
}
