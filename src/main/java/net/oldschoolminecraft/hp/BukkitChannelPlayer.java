package net.oldschoolminecraft.hp;

import org.bukkit.entity.Player;

/** A Bukkit player as the channel code sees it. Read from channel threads, so only plain reads. */
final class BukkitChannelPlayer implements ChannelPlayer
{
    private final Player player;
    private final String name;

    BukkitChannelPlayer(Player player)
    {
        this.player = player;
        this.name = player.getName();
    }

    Player getPlayer()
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
