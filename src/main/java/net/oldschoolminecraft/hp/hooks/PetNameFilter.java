package net.oldschoolminecraft.hp.hooks;

import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Decides whether a pet's name may be shown to other players: it is put through ChatGuard's filter
 * when ChatGuard is on the server, and let by when it is not. Call it on the server thread.
 */
public class PetNameFilter
{
    private final Server server;
    private boolean warned;

    public PetNameFilter(Server server)
    {
        this.server = server;
    }

    public boolean usesChatGuard()
    {
        Plugin chatGuard = server.getPluginManager().getPlugin("ChatGuard");
        return chatGuard != null && chatGuard.isEnabled();
    }

    /** Whether others may see `name` over `player`'s pet. The name is read without its color codes. */
    public boolean allows(Player player, String name)
    {
        if (!usesChatGuard()) return true;
        try
        {
            return ChatGuardFilter.allows(player, ChannelProtocol.plainPetName(name));
        } catch (RuntimeException | LinkageError e) {
            if (!warned)
            {
                warned = true;
                System.err.println("[HydraProtocol] Could not check a pet name with ChatGuard; pet names are not shown: " + e);
            }
            // A filter that cannot answer has not let the name by.
            return false;
        }
    }
}
