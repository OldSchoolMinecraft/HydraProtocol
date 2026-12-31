package net.oldschoolminecraft.hp.handlers;

import net.oldschoolminecraft.hp.HydraProtocol;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

public class PlayerHandler implements Listener
{
    private HydraProtocol plugin;

    public PlayerHandler(HydraProtocol plugin)
    {
        this.plugin = plugin;
    }

    @EventHandler(priority = Event.Priority.Monitor)
    public void onPlayerJoin(PlayerJoinEvent event)
    {
        plugin.getEvolutionsManager().onJoin(event.getPlayer());
    }

    // fires for kicks too: the channel lives no longer than the game connection
    @EventHandler(priority = Event.Priority.Monitor)
    public void onPlayerQuit(PlayerQuitEvent event)
    {
        plugin.getEvolutionsManager().onQuit(event.getPlayer());
        plugin.getChannelManager().getTracker().untrack(event.getPlayer().getName());
    }
}
