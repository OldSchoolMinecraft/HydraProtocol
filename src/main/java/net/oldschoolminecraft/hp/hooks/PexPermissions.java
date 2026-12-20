package net.oldschoolminecraft.hp.hooks;

import org.bukkit.entity.Player;
import ru.tehkode.permissions.PermissionUser;
import ru.tehkode.permissions.bukkit.PermissionsEx;

/**
 * The only class that names PermissionsEx types, so the plugin still loads on a server without it:
 * {@link PermissionSource} touches this class only once it has seen PermissionsEx enabled.
 */
public class PexPermissions
{
    private PexPermissions()
    {
    }

    /** Whether PermissionsEx grants the player `permission` in their world. */
    public static boolean has(Player player, String permission)
    {
        return PermissionsEx.getPermissionManager().has(player, permission);
    }

    /** The prefix PermissionsEx gives the player in their world, their group's if not their own; null for none. */
    public static String prefix(Player player)
    {
        PermissionUser user = PermissionsEx.getPermissionManager().getUser(player);
        return user == null ? null : user.getPrefix(player.getWorld().getName());
    }

    /** The suffix, as {@link #prefix}. */
    public static String suffix(Player player)
    {
        PermissionUser user = PermissionsEx.getPermissionManager().getUser(player);
        return user == null ? null : user.getSuffix(player.getWorld().getName());
    }

    /** The player's nodes in their world, own and inherited, in the order PermissionsEx checks them. */
    public static String[] nodes(Player player)
    {
        PermissionUser user = PermissionsEx.getPermissionManager().getUser(player);
        return user == null ? new String[0] : user.getPermissions(player.getWorld().getName());
    }
}
