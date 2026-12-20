package net.oldschoolminecraft.hp.handlers;

import net.oldschoolminecraft.hp.HydraProtocol;
import net.oldschoolminecraft.hp.data.BukkitChannelPlayer;
import net.oldschoolminecraft.hp.managers.ChannelManager;
import net.oldschoolminecraft.hp.net.Packet252EstablishConnection;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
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

    private HydraProtocol plugin;

    public PlayerHandler(HydraProtocol plugin)
    {
        this.plugin = plugin;
    }

    public static boolean isHydraClient(boolean[] bitFlags)
    {
        return Arrays.equals(bitFlags, HYDRA_BITS);
    }

    @EventHandler(priority = Event.Priority.Monitor)
    public void onPlayerJoin(PlayerJoinEvent event)
    {
        Player player = event.getPlayer();
        ChannelManager channel = plugin.getChannelManager();
        if (!channel.isOpen()) return;
        if (!isHydraClient(player.getBitFlags())) return;

        // the client opens its channel with this token, which says whose it is
        String token = channel.getTracker().tokens().issue(new BukkitChannelPlayer(player));
        Packet252EstablishConnection offer = new Packet252EstablishConnection(channel.getHost(), channel.getPort(), ChannelProtocol.VERSION, token);
        ((CraftPlayer) player).getHandle().netServerHandler.sendPacket(offer);
    }

    // fires for kicks too: the channel lives no longer than the game connection
    @EventHandler(priority = Event.Priority.Monitor)
    public void onPlayerQuit(PlayerQuitEvent event)
    {
        plugin.getChannelManager().getTracker().untrack(event.getPlayer().getName());
    }
}
