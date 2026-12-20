package net.oldschoolminecraft.hp;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;

import java.io.File;
import java.io.IOException;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Opens the Hydra channel ({@link NetServer}) from the config, and keeps the tracker told of
 * the server ({@link PlayerSync}) on the scheduler.
 */
public class HydraProtocolPlugin extends JavaPlugin
{
    /** How often who can see whom, and who is told of whose pet, is worked out again, in ticks. */
    static final long VIEW_TICKS = 2L;
    /** How often each client's player list is worked out again, in ticks. */
    static final long LIST_TICKS = 10L;
    /** How often every client is sent a PING, for the pings in the player lists, in ticks. */
    static final long PING_TICKS = 100L;

    private PluginConfig config;
    private PermissionSource permissions;
    private PetNameFilter petNames;
    /** The channel's: made anew by each {@link #startChannel}, and read by the scheduler's threads. */
    private volatile ConnectionTracker tracker;
    private volatile PlayerSync sync;
    private NetServer listener;
    private String advertisedHost;
    private int advertisedPort;
    private final List<Integer> tasks = new ArrayList<>();

    @Override
    public void onEnable()
    {
        config = new PluginConfig(new File(getDataFolder(), "config.yml"));
        permissions = new PermissionSource(getServer());
        petNames = new PetNameFilter(getServer());
        Packet252EstablishConnection.register();
        startChannel();
        getServer().getPluginManager().registerEvents(new PlayerHandler(this), this);
        scheduleTasks();
        System.out.println("HydraProtocol enabled (permissions from "
                + (permissions.usesPermissionsEx() ? "PermissionsEx" : "Bukkit; PermissionsEx is not enabled")
                + "; pet names " + (petNames.usesChatGuard() ? "filtered by ChatGuard" : "not filtered; ChatGuard is not enabled") + ")");
    }

    private void scheduleTasks()
    {
        BukkitScheduler scheduler = getServer().getScheduler();
        // Expired tokens of players who never opened their channel, every minute.
        tasks.add(scheduler.scheduleAsyncRepeatingTask(this, () -> tracker.tokens().sweep(), 1200L, 1200L));
        // A permission given or taken while a player is on reaches their client at the next check.
        // PermissionsEx is read on the server thread, as its own commands do.
        long refreshTicks = 20L * Math.max(1, config.getIntOption("settings.permission-refresh-seconds", 5));
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> sync.refreshPermissions(), refreshTicks, refreshTicks));
        // Who can see whom, and who is near whom, is the server thread's to read.
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> sync.updateViewers(), VIEW_TICKS, VIEW_TICKS));
        // Who is online, under which name, and who of them each player can see: the server thread's too.
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> sync.updatePlayerLists(), LIST_TICKS, LIST_TICKS));
        // Sending never blocks, and the answers are timed on the network thread.
        tasks.add(scheduler.scheduleAsyncRepeatingTask(this, () -> tracker.playerLists().pingAll(), 20L, PING_TICKS));
    }

    /** Opens the channel listener from the config. Leaves it off if the config is incomplete. */
    private void startChannel()
    {
        advertisedHost = config.getString("settings.host", PluginConfig.UNSET_HOST).trim();
        advertisedPort = config.getIntOption("settings.port", 25569);
        String bindAddress = config.getString("settings.bind-address", "0.0.0.0").trim();
        newTracker(Math.max(5, config.getIntOption("settings.token-lifetime-seconds", 60)));
        if (advertisedHost.isEmpty() || advertisedHost.equals(PluginConfig.UNSET_HOST)
                || advertisedHost.length() > Packet252EstablishConnection.MAX_HOST)
        {
            System.err.println("[HydraProtocol] settings.host is not set in config.yml; the channel is disabled");
            return;
        }
        if (advertisedPort < 1 || advertisedPort > 65535)
        {
            System.err.println("[HydraProtocol] settings.port " + advertisedPort + " is not a port; the channel is disabled");
            return;
        }
        // Voices go as UDP datagrams where they can; 0 keeps everything on the TCP port.
        int udpPort = config.getIntOption("settings.udp-port", advertisedPort);
        if (udpPort < 0 || udpPort > 65535)
        {
            System.err.println("[HydraProtocol] settings.udp-port " + udpPort + " is not a port; voices will travel over TCP");
            udpPort = 0;
        }
        try
        {
            listener = new NetServer(bindAddress, advertisedPort, udpPort == 0 ? NetServer.NO_DATAGRAMS : udpPort, tracker);
            listener.start();
            System.out.println("[HydraProtocol] Channel listening on " + listener.getLocalAddress()
                    + (listener.getDatagramPort() == 0 ? " (TCP only)" : " (TCP, and UDP port " + listener.getDatagramPort() + ")")
                    + ", advertised as " + advertisedHost + ":" + advertisedPort);
        } catch (IOException e) {
            listener = null;
            System.err.println("[HydraProtocol] Cannot listen on " + bindAddress + ":" + advertisedPort + ": " + e);
        }
    }

    /** A tracker for a new channel, and the PlayerSync that keeps it told of the server. */
    private void newTracker(int tokenLifetimeSeconds)
    {
        ConnectionTracker tracker = new ConnectionTracker(tokenLifetimeSeconds, TimeUnit.SECONDS);
        PlayerSync sync = new PlayerSync(getServer(), config, tracker, permissions, petNames);
        // Nobody is told of a player before `updateViewers` has named who can see them.
        tracker.visibility().setSeenByDefault(false);
        // A channel is welcomed on the network thread; its permissions are read on the server's.
        tracker.setAttachListener(session ->
                getServer().getScheduler().scheduleSyncDelayedTask(this, () -> sync.sendPermissions(session)));
        // A pet's name arrives on the network thread; the chat filter is asked on the server's.
        tracker.pets().setNameChecker(session ->
                getServer().getScheduler().scheduleSyncDelayedTask(this, () -> sync.checkPetName(session)));
        this.tracker = tracker;
        this.sync = sync;
    }

    private void stopChannel()
    {
        // The channels first, so that each is closed by the tracker and not by its connection's end.
        if (tracker != null) tracker.closeAll();
        if (listener != null)
        {
            listener.shutdown();
            listener = null;
        }
    }

    /** Closes the channel, reads the config again and opens it as that says. */
    void reloadChannel()
    {
        stopChannel();
        config.reload();
        startChannel();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args)
    {
        return cmd.getName().equalsIgnoreCase("hydranet") && new HydraCommand(this).run(sender, args);
    }

    @Override
    public void onDisable()
    {
        for (int task : tasks)
            if (task != -1) getServer().getScheduler().cancelTask(task);
        tasks.clear();
        stopChannel();
        System.out.println("HydraProtocol disabled");
    }

    public PluginConfig getConfig()
    {
        return config;
    }

    public ConnectionTracker getTracker()
    {
        return tracker;
    }

    PlayerSync getSync()
    {
        return sync;
    }

    public boolean isChannelAvailable()
    {
        return listener != null && listener.isAlive();
    }

    SocketAddress getListenerAddress()
    {
        return listener == null ? null : listener.getLocalAddress();
    }

    /** The UDP port voices may travel by, or 0 when they all go over TCP. */
    int getDatagramPort()
    {
        return listener == null ? 0 : listener.getDatagramPort();
    }

    public String getAdvertisedHost()
    {
        return advertisedHost;
    }

    public int getAdvertisedPort()
    {
        return advertisedPort;
    }
}
