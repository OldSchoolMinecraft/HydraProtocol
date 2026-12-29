package net.oldschoolminecraft.hp.managers;

import net.oldschoolminecraft.hp.HydraProtocol;
import net.oldschoolminecraft.hp.util.PluginConfig;
import net.oldschoolminecraft.hp.util.ServerListClient;
import org.bukkit.Server;

import java.util.concurrent.TimeUnit;

/**
 * Keeps this server in the public list Oxide shows, if {@code server-list.enabled} is on, by
 * pinging the list for as long as the server runs. Nothing takes the server off the list: it is
 * dropped a few minutes after its pings stop.
 */
public class ServerListManager
{
    private static final int DEFAULT_PING_SECONDS = 60;
    /** What Poseidon calls a server whose server.properties has no server-name. */
    private static final String UNNAMED = "Unknown Server";

    private HydraProtocol plugin;

    // the ping under way is on a thread of the scheduler's
    private volatile boolean pinging;
    private volatile long nextPingNanos = System.nanoTime();
    private volatile ServerListClient.Reply lastReply;

    public ServerListManager(HydraProtocol plugin)
    {
        this.plugin = plugin;
    }

    /** Pings the list if it is time to. Called on the server thread, where Bukkit is read. */
    public void tick()
    {
        if (!isEnabled() || pinging || System.nanoTime() - nextPingNanos < 0) return;
        pinging = true;

        PluginConfig config = plugin.getConfig();
        Server server = plugin.getServer();
        String url = config.getString("server-list.url", PluginConfig.SERVER_LIST_URL).trim();
        String json = ServerListClient.describe(
                addressOf(config.getString("server-list.address", ""), config.getString("settings.host", "")),
                server.getPort(),
                nameOf(config.getString("server-list.name", ""), server.getServerName()),
                config.getString("server-list.description", ""),
                server.getGameVersion(),
                server.getOnlinePlayers().length,
                server.getMaxPlayers());

        int task = server.getScheduler().scheduleAsyncDelayedTask(plugin, () -> ping(url, json));
        if (task == -1) pinging = false;
    }

    private void ping(String url, String json)
    {
        try
        {
            ServerListClient.Reply reply = ServerListClient.ping(url, json);
            ServerListClient.Reply before = lastReply;
            lastReply = reply;

            // once for each change, not for each ping
            if (before == null || before.listed != reply.listed || !before.detail.equals(reply.detail))
            {
                if (reply.listed) System.out.println("[HydraProtocol] Listed in Oxide's server list as " + reply.detail);
                else System.err.println("[HydraProtocol] Not listed in Oxide's server list: " + reply.detail);
            }

            int seconds = reply.pingSeconds > 0 ? Math.max(30, Math.min(600, reply.pingSeconds)) : DEFAULT_PING_SECONDS;
            nextPingNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        } finally {
            pinging = false;
        }
    }

    /** After the config was read again: the next tick pings with what it says now. */
    public void reload()
    {
        lastReply = null;
        nextPingNanos = System.nanoTime();
    }

    public boolean isEnabled()
    {
        return plugin.getConfig().getBooleanOption("server-list.enabled", false);
    }

    /** The list's last answer, or null if there is none yet. */
    public ServerListClient.Reply getLastReply()
    {
        return lastReply;
    }

    /** The address to be listed by: the one set for the list, or else the channel's host. If neither is set, the list uses the IP the ping came from. */
    static String addressOf(String listAddress, String channelHost)
    {
        if (listAddress != null && !listAddress.trim().isEmpty()) return listAddress.trim();
        if (channelHost == null || channelHost.trim().equals(PluginConfig.UNSET_HOST)) return "";
        return channelHost.trim();
    }

    /** The name to be listed by: the one set for the list, or else server.properties'. If neither is set, the list uses the address. */
    static String nameOf(String listName, String serverName)
    {
        if (listName != null && !listName.trim().isEmpty()) return listName.trim();
        return serverName == null || serverName.equals(UNNAMED) ? "" : serverName.trim();
    }
}
