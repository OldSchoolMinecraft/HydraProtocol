package net.oldschoolminecraft.hp.data;

import org.bukkit.entity.Player;

/** A Bukkit player as the channel code sees it. Read from channel threads, so only plain reads. */
public class BukkitChannelPlayer implements ChannelPlayer
{
    private final Player player;
    private final String name;

    public BukkitChannelPlayer(Player player)
    {
        this.player = player;
        this.name = player.getName();
    }

    public Player getPlayer()
    {
        return player;
    }

    @Override
    public String getName()
    {
        return name;
    }

    @Override
    public int getEntityId()
    {
        return player.getEntityId();
    }

    @Override
    public boolean isOnline()
    {
        return player.isOnline();
    }
}
