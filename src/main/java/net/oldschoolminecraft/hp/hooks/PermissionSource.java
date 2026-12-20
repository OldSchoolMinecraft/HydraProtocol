package net.oldschoolminecraft.hp.hooks;

import net.oldschoolminecraft.hp.util.OxidePermissions;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Reads a player's permission nodes from PermissionsEx. On a server without PermissionsEx it falls
 * back to the permissions Bukkit itself knows for the player. Call it on the server thread.
 */
public class PermissionSource
{
    private final Server server;
    private boolean warned;

    public PermissionSource(Server server)
    {
        this.server = server;
    }

    public boolean usesPermissionsEx()
    {
        Plugin pex = server.getPluginManager().getPlugin("PermissionsEx");
        return pex != null && pex.isEnabled();
    }

    /** Whether the player holds `permission`; not knowing is not a grant. */
    public boolean has(Player player, String permission)
    {
        if (!usesPermissionsEx()) return player.hasPermission(permission);
        try
        {
            return PexPermissions.has(player, permission);
        } catch (RuntimeException | LinkageError e) {
            warn(e);
            return false;
        }
    }

    private void warn(Throwable e)
    {
        if (warned) return;
        warned = true;
        System.err.println("[HydraProtocol] Could not read permissions from PermissionsEx: " + e);
    }

    /** The player's rank's prefix and suffix from PermissionsEx; empty without it. */
    public String[] prefixAndSuffix(Player player)
    {
        if (!usesPermissionsEx()) return new String[] { "", "" };
        try
        {
            return new String[] { PexPermissions.prefix(player), PexPermissions.suffix(player) };
        } catch (RuntimeException | LinkageError e) {
            warn(e);
            return new String[] { "", "" };
        }
    }

    /** The nodes the player's client is to be told, already filtered and in order. */
    public List<String> oxideNodes(Player player)
    {
        if (usesPermissionsEx())
        {
            try
            {
                return OxidePermissions.filter(PexPermissions.nodes(player));
            } catch (RuntimeException | LinkageError e) {
                warn(e);
                // Not knowing is not a grant: the client is told the player has none.
                return Collections.emptyList();
            }
        }
        List<String> nodes = new ArrayList<>();
        for (PermissionAttachmentInfo info : player.getEffectivePermissions())
            nodes.add(info.getValue() ? info.getPermission() : "-" + info.getPermission());
        // The set has no order of its own; a steady one keeps an unchanged list from being re-sent.
        Collections.sort(nodes);
        return OxidePermissions.filter(nodes.toArray(new String[0]));
    }
}
