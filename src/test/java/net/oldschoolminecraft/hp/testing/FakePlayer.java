package net.oldschoolminecraft.hp.testing;

import net.oldschoolminecraft.hp.data.ChannelPlayer;

/** A player without a server behind them. */
public class FakePlayer implements ChannelPlayer
{
    public final String name;
    public final int entityId;
    public volatile boolean online = true;

    public FakePlayer(String name, int entityId)
    {
        this.name = name;
        this.entityId = entityId;
    }

    public String getName()
    {
        return name;
    }

    public int getEntityId()
    {
        return entityId;
    }

    public boolean isOnline()
    {
        return online;
    }
}
