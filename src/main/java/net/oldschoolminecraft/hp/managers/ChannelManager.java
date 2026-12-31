package net.oldschoolminecraft.hp.managers;

import net.oldschoolminecraft.hp.HydraProtocol;
import net.oldschoolminecraft.hp.net.NetServer;
import net.oldschoolminecraft.hp.protocol.ChannelOfferEvent;
import net.oldschoolminecraft.hp.relay.ConnectionTracker;
import net.oldschoolminecraft.hp.util.PluginConfig;
import org.bukkit.scheduler.BukkitScheduler;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.concurrent.TimeUnit;

/**
 * The Hydra channel as the config describes it: opens it, closes it, and opens it again on a
 * reload. Each time it opens there is a new tracker (who is connected, and the relays between
 * them), a new sync (what the tracker is told of the server) and, if the config is complete, a
 * new server for clients to connect to.
 */
public class ChannelManager
{
    private HydraProtocol plugin;

    // made anew each time the channel opens, and read by the scheduler's threads
    private volatile ConnectionTracker tracker;
    private volatile PlayerSync sync;

    private NetServer server;
    private String host;
    private int port;

    public ChannelManager(HydraProtocol plugin)
    {
        this.plugin = plugin;
    }

    /** Opens the channel from the config. It stays off if the config is incomplete. */
    public void open()
    {
        PluginConfig config = plugin.getConfig();
        host = config.getString("settings.host", PluginConfig.UNSET_HOST).trim();
        port = config.getIntOption("settings.port", 25569);

        // there is a tracker even while the channel is off, so commands and tasks have one to ask
        createTracker(Math.max(5, config.getIntOption("settings.token-lifetime-seconds", 60)));

        if (host.isEmpty() || host.equals(PluginConfig.UNSET_HOST) || host.length() > ChannelOfferEvent.MAX_HOST)
        {
            System.err.println("[HydraProtocol] settings.host is not set in config.yml; the channel is disabled");
            return;
        }

        if (!isPort(port))
        {
            System.err.println("[HydraProtocol] settings.port " + port + " is not a port; the channel is disabled");
            return;
        }

        // voices go as UDP datagrams where they can; 0 keeps everything on the TCP port
        int udpPort = config.getIntOption("settings.udp-port", port);
        if (udpPort != 0 && !isPort(udpPort))
        {
            System.err.println("[HydraProtocol] settings.udp-port " + udpPort + " is not a port; voices will travel over TCP");
            udpPort = 0;
        }

        String bindAddress = config.getString("settings.bind-address", "0.0.0.0").trim();
        try
        {
            server = new NetServer(bindAddress, port, udpPort == 0 ? NetServer.NO_DATAGRAMS : udpPort, tracker);
            server.start();
            System.out.println("[HydraProtocol] Channel listening on " + server.getLocalAddress() + " " + describeTransports()
                    + ", advertised as " + host + ":" + port);
        } catch (IOException ex) {
            server = null;
            System.err.println("[HydraProtocol] Cannot listen on " + bindAddress + ":" + port + ": " + ex);
        }
    }

    private void createTracker(int tokenLifetimeSeconds)
    {
        ConnectionTracker tracker = new ConnectionTracker(tokenLifetimeSeconds, TimeUnit.SECONDS);
        PlayerSync sync = new PlayerSync(plugin.getServer(), plugin.getConfig(), tracker, plugin.getPermissionSource(), plugin.getPetNameFilter());
        BukkitScheduler scheduler = plugin.getServer().getScheduler();

        // nobody is told of a player before updateViewers has named who can see them
        tracker.visibility().setSeenByDefault(false);

        // these arrive on the network thread; Bukkit, PermissionsEx and ChatGuard are asked on the server's
        tracker.setAttachListener(session -> scheduler.scheduleSyncDelayedTask(plugin, () -> sync.sendPermissions(session)));
        tracker.pets().setNameChecker(session -> scheduler.scheduleSyncDelayedTask(plugin, () -> sync.checkPetName(session)));

        this.tracker = tracker;
        this.sync = sync;
    }

    public void close()
    {
        // the channels first, so that each is closed by the tracker and not by its connection's end
        if (tracker != null) tracker.closeAll();

        if (server != null)
        {
            server.shutdown();
            server = null;
        }
    }

    /** Connected clients lose their channel; they get a new one when they rejoin. */
    public void reload()
    {
        close();
        plugin.getConfig().reload();
        open();
    }

    private static boolean isPort(int port)
    {
        return port >= 1 && port <= 65535;
    }

    public boolean isOpen()
    {
        return server != null && server.isAlive();
    }

    public ConnectionTracker getTracker()
    {
        return tracker;
    }

    public PlayerSync getSync()
    {
        return sync;
    }

    /** The host and port clients are told to connect to. */
    public String getHost()
    {
        return host;
    }

    public int getPort()
    {
        return port;
    }

    public SocketAddress getLocalAddress()
    {
        return server == null ? null : server.getLocalAddress();
    }

    /** The UDP port, or 0 without one. */
    public int getDatagramPort()
    {
        return server == null ? 0 : server.getDatagramPort();
    }

    /** "(TCP only)", or "(TCP, and UDP port N)" when voices may travel as datagrams. */
    public String describeTransports()
    {
        int udpPort = getDatagramPort();
        return udpPort == 0 ? "(TCP only)" : "(TCP, and UDP port " + udpPort + ")";
    }
}
