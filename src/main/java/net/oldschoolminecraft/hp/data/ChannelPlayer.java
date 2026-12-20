package net.oldschoolminecraft.hp.data;

/**
 * The player a channel belongs to. The channel code only needs these three facts, so it stays free
 * of Bukkit types and can be tested without a server.
 */
public interface ChannelPlayer
{
    String getName();

    /** The id other clients know this player's entity by. Stays the same across respawns. */
    int getEntityId();

    boolean isOnline();
}
