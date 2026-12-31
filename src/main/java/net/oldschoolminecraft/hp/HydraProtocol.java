package net.oldschoolminecraft.hp;

import net.oldschoolminecraft.hp.commands.HydraNetCmd;
import net.oldschoolminecraft.hp.handlers.PlayerHandler;
import net.oldschoolminecraft.hp.hooks.PermissionSource;
import net.oldschoolminecraft.hp.hooks.PetNameFilter;
import net.oldschoolminecraft.hp.managers.ChannelManager;
import net.oldschoolminecraft.hp.managers.EvolutionsManager;
import net.oldschoolminecraft.hp.managers.ServerListManager;
import net.oldschoolminecraft.hp.util.PluginConfig;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class HydraProtocol extends JavaPlugin
{
    // how often things are worked out again, in ticks
    public static final long VIEW_TICKS = 2L; // who can see whom, and who is told of whose pet
    public static final long LIST_TICKS = 10L; // each client's player list
    public static final long EVENT_LIST_TICKS = 40L; // the same for clients without a channel, whose list is JSON
    public static final long PING_TICKS = 100L; // a PING to every client, for the pings in the lists
    public static final long SERVER_LIST_TICKS = 20L; // whether it is time to ping the server list
    public static final long TOKEN_SWEEP_TICKS = 1200L; // tokens of players who never opened their channel

    private PluginConfig config;
    private PermissionSource permissionSource;
    private PetNameFilter petNameFilter;
    private ChannelManager channelManager;
    private ServerListManager serverListManager;
    private EvolutionsManager evolutionsManager;

    private final List<Integer> tasks = new ArrayList<>();

    public void onEnable()
    {
        config = new PluginConfig(new File(getDataFolder(), "config.yml"));
        permissionSource = new PermissionSource(getServer());
        petNameFilter = new PetNameFilter(getServer());

        channelManager = new ChannelManager(this);
        channelManager.open();
        serverListManager = new ServerListManager(this);
        evolutionsManager = new EvolutionsManager(this);
        evolutionsManager.enable();

        getServer().getPluginManager().registerEvents(new PlayerHandler(this), this);

        getCommand("hydranet").setExecutor(new HydraNetCmd(this));

        scheduleTasks();

        System.out.println("HydraProtocol enabled (permissions from "
                + (permissionSource.usesPermissionsEx() ? "PermissionsEx" : "Bukkit; PermissionsEx is not enabled")
                + "; pet names " + (petNameFilter.usesChatGuard() ? "filtered by ChatGuard" : "not filtered; ChatGuard is not enabled") + ")");
    }

    public void onDisable()
    {
        for (int task : tasks)
            if (task != -1) getServer().getScheduler().cancelTask(task);
        tasks.clear();

        if (evolutionsManager != null) evolutionsManager.disable();
        if (channelManager != null) channelManager.close();

        System.out.println("HydraProtocol disabled");
    }

    /**
     * The tasks ask the channel manager for its tracker and sync each time they run: a reload makes
     * new ones.
     */
    private void scheduleTasks()
    {
        BukkitScheduler scheduler = getServer().getScheduler();
        long permissionTicks = 20L * Math.max(1, config.getIntOption("settings.permission-refresh-seconds", 5));

        // Bukkit and PermissionsEx are read on the server thread
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> channelManager.getSync().refreshPermissions(), permissionTicks, permissionTicks));
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> channelManager.getSync().updateViewers(), VIEW_TICKS, VIEW_TICKS));
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> channelManager.getSync().updatePlayerLists(player -> evolutionsManager.pingOf(player)), LIST_TICKS, LIST_TICKS));
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> evolutionsManager.refreshPrivileges(), permissionTicks, permissionTicks));
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> evolutionsManager.updateLists(), EVENT_LIST_TICKS, EVENT_LIST_TICKS));
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> evolutionsManager.pingAll(), PING_TICKS, PING_TICKS));
        tasks.add(scheduler.scheduleSyncRepeatingTask(this, () -> serverListManager.tick(), SERVER_LIST_TICKS, SERVER_LIST_TICKS));

        // these touch nothing of the server's, and sending never blocks
        tasks.add(scheduler.scheduleAsyncRepeatingTask(this, () -> channelManager.getTracker().tokens().sweep(), TOKEN_SWEEP_TICKS, TOKEN_SWEEP_TICKS));
        tasks.add(scheduler.scheduleAsyncRepeatingTask(this, () -> channelManager.getTracker().playerLists().pingAll(), 20L, PING_TICKS));
    }

    public PluginConfig getConfig()
    {
        return config;
    }

    public PermissionSource getPermissionSource()
    {
        return permissionSource;
    }

    public PetNameFilter getPetNameFilter()
    {
        return petNameFilter;
    }

    public ChannelManager getChannelManager()
    {
        return channelManager;
    }

    public EvolutionsManager getEvolutionsManager()
    {
        return evolutionsManager;
    }

    public ServerListManager getServerListManager()
    {
        return serverListManager;
    }
}
