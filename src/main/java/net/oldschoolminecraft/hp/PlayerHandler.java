package net.oldschoolminecraft.hp;

import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Event;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Arrays;

public class PlayerHandler implements Listener
{
    // 00 00 01 01: the Packet1Login dimension byte a Hydra client sends, as Poseidon's bit flags
    // (most significant bit first).
    private static final boolean[] HYDRA_BITS = new boolean[] { false, false, false, false, false, true, false, true };

    private HydraProtocolPlugin plugin;

    public PlayerHandler(HydraProtocolPlugin plugin)
    {
        this.plugin = plugin;
    }

    static boolean isHydraClient(boolean[] bitFlags)
    {
        return Arrays.equals(bitFlags, HYDRA_BITS);
    }

    @EventHandler(priority = Event.Priority.Monitor)
    public void onPlayerJoin(PlayerJoinEvent event)
    {
        Player player = event.getPlayer();
        if (!plugin.isChannelAvailable() || !isHydraClient(player.getBitFlags())) return;

        String token = plugin.getTracker().tokens().issue(new BukkitChannelPlayer(player));
        ((CraftPlayer) player).getHandle().netServerHandler.sendPacket(new Packet252EstablishConnection(
                plugin.getAdvertisedHost(), plugin.getAdvertisedPort(), ChannelProtocol.VERSION, token));
    }

    /** Fires for kicks too: the channel lives no longer than the game connection. */
    @EventHandler(priority = Event.Priority.Monitor)
    public void onPlayerQuit(PlayerQuitEvent event)
    {
        plugin.getTracker().untrack(event.getPlayer().getName());
    }
}
