package net.oldschoolminecraft.hp;

import net.minecraft.server.Packet;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class HydraProtocolPlugin extends JavaPlugin
{
    /**
     * How near a pet's owner a player is told where the pet is, in blocks. A client draws the pets
     * of players within 64; the rest is so that it knows where one is before it has to draw it.
     */
    static final double PET_VIEW_RANGE = 96.0;
    /** How often who can see whom, and who is told of whose pet, is worked out again, in ticks. */
    static final long VIEW_TICKS = 2L;
    /** How often each client's player list is worked out again, in ticks. */
    static final long LIST_TICKS = 10L;
    /** How often every client is sent a PING, for the pings in the player lists, in ticks. */
    static final long PING_TICKS = 100L;

    private PluginConfig config;
    private ConnectionTracker tracker;
    private ConnectionListener listener;
    private PermissionSource permissions;
    private PetNameFilter petNames;
    private int sweepTask = -1;
    private int permissionTask = -1;
    private int viewTask = -1;
    private int listTask = -1;
    private int pingTask = -1;
    private String advertisedHost;
    private int advertisedPort;
    /** Whether voice chat needs oxide.voice.speak, and the players muted in it, by lower-case name. */
    private volatile boolean voiceNeedsPermission;
    private final Set<String> voiceMuted = java.util.Collections.synchronizedSet(new LinkedHashSet<>());
    /** The blocked pet name each channel's player was last told of, so they are told once. Server thread only. */
    private final Map<HydraSession, String> warnedPetNames = new java.util.WeakHashMap<>();

    @Override
    public void onEnable()
    {
        config = new PluginConfig(new File(getDataFolder(), "config.yml"));
        permissions = new PermissionSource(getServer());
        petNames = new PetNameFilter(getServer());
        registerPacket();
        startChannel();
        getServer().getPluginManager().registerEvents(new PlayerHandler(this), this);
        // Expired tokens of players who never opened their channel, every minute.
        sweepTask = getServer().getScheduler().scheduleAsyncRepeatingTask(this, () -> {
            if (tracker != null) tracker.tokens().sweep();
        }, 1200L, 1200L);
        // A permission given or taken while a player is on reaches their client at the next check.
        // PermissionsEx is read on the server thread, as its own commands do.
        long refreshTicks = 20L * Math.max(1, config.getIntOption("settings.permission-refresh-seconds", 5));
        permissionTask = getServer().getScheduler().scheduleSyncRepeatingTask(this, () -> {
            if (tracker != null)
                for (HydraSession session : tracker.sessions()) sendPermissions(session);
        }, refreshTicks, refreshTicks);
        // Who can see whom, and who is near whom, is the server thread's to read.
        viewTask = getServer().getScheduler().scheduleSyncRepeatingTask(this, this::updateViewers,
                VIEW_TICKS, VIEW_TICKS);
        // Who is online, under which name, and who of them each player can see: the server thread's too.
        listTask = getServer().getScheduler().scheduleSyncRepeatingTask(this, this::updatePlayerLists,
                LIST_TICKS, LIST_TICKS);
        // Sending never blocks, and the answers are timed on the channels' own threads.
        pingTask = getServer().getScheduler().scheduleAsyncRepeatingTask(this, () -> {
            if (tracker != null) tracker.playerLists().pingAll();
        }, 20L, PING_TICKS);

        System.out.println("HydraProtocol enabled (permissions from "
                + (permissions.usesPermissionsEx() ? "PermissionsEx" : "Bukkit; PermissionsEx is not enabled")
                + "; pet names " + (petNames.usesChatGuard() ? "filtered by ChatGuard" : "not filtered; ChatGuard is not enabled") + ")");
    }

    /** Opens the channel listener from the config. Leaves it off if the config is incomplete. */
    private void startChannel()
    {
        advertisedHost = config.getString("settings.host", PluginConfig.UNSET_HOST).trim();
        advertisedPort = config.getIntOption("settings.port", 25569);
        String bindAddress = config.getString("settings.bind-address", "0.0.0.0").trim();
        int lifetime = Math.max(5, config.getIntOption("settings.token-lifetime-seconds", 60));
        tracker = new ConnectionTracker(lifetime, TimeUnit.SECONDS);
        loadVoiceSettings();
        // Nobody is told of a player before `updateViewers` has named who can see them.
        tracker.visibility().setSeenByDefault(false);
        // A channel is welcomed on its own thread; its permissions are read on the server's.
        tracker.setAttachListener(session ->
                getServer().getScheduler().scheduleSyncDelayedTask(this, () -> sendPermissions(session)));
        // A pet's name arrives on its channel's thread; the chat filter is asked on the server's.
        tracker.pets().setNameChecker(session ->
                getServer().getScheduler().scheduleSyncDelayedTask(this, () -> checkPetName(session)));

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
        try
        {
            listener = new ConnectionListener(bindAddress, advertisedPort, tracker);
            listener.start();
            System.out.println("[HydraProtocol] Channel listening on " + listener.getLocalAddress()
                    + ", advertised as " + advertisedHost + ":" + advertisedPort);
        } catch (IOException e) {
            listener = null;
            System.err.println("[HydraProtocol] Cannot listen on " + bindAddress + ":" + advertisedPort + ": " + e);
        }
    }

    /** Voice chat's options from the config, for the tracker and the permission checks. */
    private void loadVoiceSettings()
    {
        boolean enabled = config.getBooleanOption("voice.enabled", true);
        int range = config.getIntOption("voice.range", 48);
        int bitrate = config.getIntOption("voice.max-bitrate", 32000);
        voiceNeedsPermission = config.getBooleanOption("voice.require-permission", false);
        voiceMuted.clear();
        for (String name : config.getStringList("voice.muted", new ArrayList<>()))
            voiceMuted.add(name.toLowerCase(Locale.ROOT));
        tracker.voice().setSettings(new VoiceSettings(enabled, range, bitrate));
    }

    /** Whether a player's voice is passed on: voice chat is on, they hold the node if one is needed, and nobody muted them. */
    private boolean maySpeak(Player player)
    {
        return tracker.voice().settings().enabled
                && (!voiceNeedsPermission || permissions.has(player, OxidePermissions.VOICE_SPEAK))
                && !voiceMuted.contains(player.getName().toLowerCase(Locale.ROOT));
    }

    /**
     * Sends a client its player's `oxide` permission nodes, if they changed since it was last told,
     * and lets the others see its classic walk and its pet only while the player holds the node for
     * each.
     */
    private void sendPermissions(HydraSession session)
    {
        if (session.isClosed() || !(session.getPlayer() instanceof BukkitChannelPlayer)) return;
        org.bukkit.entity.Player player = ((BukkitChannelPlayer) session.getPlayer()).getPlayer();
        if (!player.isOnline()) return;
        tracker.statuses().sendPermissions(session, permissions.oxideNodes(player));
        tracker.statuses().setAllowedFlags(session, OxidePermissions.allowedFlags(
                permissions.has(player, OxidePermissions.CLASSIC_WALK),
                permissions.has(player, OxidePermissions.PETS)));
        tracker.voice().setMaySpeak(session, maySpeak(player));
        // The filter's rules and the player's standing with it may have changed since the name was given.
        checkPetName(session);
    }

    /**
     * Puts the name a client gave its pet through the chat filter. Others see the name only if it
     * passes; a player whose name does not is told so, once for each name.
     */
    private void checkPetName(HydraSession session)
    {
        if (session.isClosed() || !(session.getPlayer() instanceof BukkitChannelPlayer)) return;
        org.bukkit.entity.Player player = ((BukkitChannelPlayer) session.getPlayer()).getPlayer();
        if (!player.isOnline()) return;
        tracker.pets().checkName(session, name -> {
            if (petNames.allows(player, name))
            {
                warnedPetNames.remove(session);
                return true;
            }
            if (!name.equals(warnedPetNames.put(session, name)))
            {
                player.sendMessage(ChatColor.RED + "Your pet's name is not shown to other players: it contains blocked words.");
                System.out.println("[HydraProtocol] " + player.getName() + "'s pet name was blocked by the chat filter: " + name);
            }
            return false;
        });
    }

    /** The Bukkit player of a channel that is open and whose player is on, or null. */
    private static Player playerOf(HydraSession session)
    {
        if (session.isClosed() || !(session.getPlayer() instanceof BukkitChannelPlayer)) return null;
        Player player = ((BukkitChannelPlayer) session.getPlayer()).getPlayer();
        return player.isOnline() ? player : null;
    }

    /**
     * Names, for each player, the players who can see them ({@link Player#canSee}): only they are
     * told of the player's status, pet and emotes, so a vanished player's reach nobody they are
     * hidden from. And for each player with a pet the others are told of, those of them who are
     * told where that pet is: the ones in the same world within {@link #PET_VIEW_RANGE} of its
     * owner.
     */
    private void updateViewers()
    {
        if (tracker == null) return;
        List<HydraSession> sessions = tracker.sessions();
        Player[] players = new Player[sessions.size()];
        Location[] places = new Location[sessions.size()];
        for (int i = 0; i < players.length; i++)
        {
            players[i] = playerOf(sessions.get(i));
            if (players[i] != null) places[i] = players[i].getLocation();
        }
        VoiceSettings voice = tracker.voice().settings();
        double voiceRange = voice.range;
        for (int i = 0; i < players.length; i++)
        {
            List<HydraSession> seenBy = new ArrayList<>();
            List<HydraSession> near = new ArrayList<>();
            List<HydraSession> hearing = new ArrayList<>();
            boolean pet = players[i] != null && tracker.statuses().sharesPet(sessions.get(i));
            for (int j = 0; players[i] != null && j < players.length; j++)
            {
                if (j == i || players[j] == null || !players[j].canSee(players[i])) continue;
                seenBy.add(sessions.get(j));
                boolean sameWorld = places[j].getWorld() == places[i].getWorld();
                double distanceSquared = sameWorld ? places[j].distanceSquared(places[i]) : Double.MAX_VALUE;
                if (pet && sameWorld && distanceSquared <= PET_VIEW_RANGE * PET_VIEW_RANGE)
                    near.add(sessions.get(j));
                // A voice carries through its own world, as far as the range, to those who can see its player.
                if (voice.enabled && sameWorld && (voiceRange == 0 || distanceSquared <= voiceRange * voiceRange))
                    hearing.add(sessions.get(j));
            }
            // Who sees them first: a player is told of a pet before they are told where it is.
            tracker.visibility().setSeenBy(sessions.get(i), seenBy);
            tracker.pets().setViewers(sessions.get(i), near);
            tracker.voice().setListeners(sessions.get(i), hearing);
        }
    }

    /**
     * Names, for each player with a channel, the players their client lists: everyone online they
     * can see ({@link Player#canSee}), themself too, in the server's order, each with the name chat
     * shows for them. The tracker adds what it knows of each: their flags and their ping.
     */
    private void updatePlayerLists()
    {
        if (tracker == null) return;
        Player[] online = getServer().getOnlinePlayers();
        for (HydraSession session : tracker.sessions())
        {
            Player viewer = playerOf(session);
            if (viewer == null) continue;
            List<ChannelProtocol.Listed> listed = new ArrayList<>(online.length);
            for (Player player : online)
                if (player == viewer || viewer.canSee(player))
                    listed.add(new ChannelProtocol.Listed(player.getName(), displayName(player)));
            tracker.playerLists().set(session, listed);
        }
    }

    /** The name chat shows for `player` where it is not their own, such as a nickname; empty otherwise. */
    private static String displayName(Player player)
    {
        String shown = player.getDisplayName();
        return shown == null || shown.equals(player.getName()) ? "" : shown;
    }

    private void stopChannel()
    {
        if (listener != null)
        {
            listener.shutdown();
            listener = null;
        }
        if (tracker != null) tracker.closeAll();
    }

    /**
     * Packet 252 has to be in the server's packet tables before it can be sent. After /reload the old
     * class loader's class is still registered under the id, so that entry is replaced.
     */
    private void registerPacket()
    {
        try
        {
            Packet.registerPacket(Packet252EstablishConnection.ID, true, false, Packet252EstablishConnection.class);
            return;
        } catch (IllegalArgumentException duplicate) {
            // Registered by an earlier load of this plugin.
        }
        try
        {
            Map<?, ?> idToClass = (Map<?, ?>) staticField("packetIdToClassMap").get(null);
            Map<?, ?> classToId = (Map<?, ?>) staticField("packetClassToIdMap").get(null);
            Object stale = idToClass.remove(Packet252EstablishConnection.ID);
            if (stale != null) classToId.remove(stale);
            ((Set<?>) staticField("clientPacketIdList").get(null)).remove(Packet252EstablishConnection.ID);
            ((Set<?>) staticField("serverPacketIdList").get(null)).remove(Packet252EstablishConnection.ID);
            Packet.registerPacket(Packet252EstablishConnection.ID, true, false, Packet252EstablishConnection.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("[HydraProtocol] Could not register Packet252EstablishConnection: " + e);
        }
    }

    private static Field staticField(String name) throws NoSuchFieldException
    {
        Field field = Packet.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args)
    {
        if (!cmd.getName().equalsIgnoreCase("hydranet")) return false;
        if (!sender.isOp() && !sender.hasPermission("hydranet.admin"))
        {
            sender.sendMessage(ChatColor.RED + "No permission");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload"))
        {
            // Connected clients lose their channel; they get a new one when they rejoin.
            stopChannel();
            config.reload();
            startChannel();
            sender.sendMessage(isChannelAvailable()
                    ? ChatColor.GREEN + "Reloaded config; channel listening on port " + advertisedPort
                    : ChatColor.YELLOW + "Reloaded config; the channel is disabled (see the console)");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("status"))
        {
            sender.sendMessage(ChatColor.GRAY + "Channel: " + (isChannelAvailable()
                    ? ChatColor.GREEN + "listening on " + listener.getLocalAddress()
                    : ChatColor.RED + "disabled")
                    + ChatColor.GRAY + ", " + tracker.sessionCount() + " client(s) connected");
            VoiceSettings voice = tracker.voice().settings();
            sender.sendMessage(ChatColor.GRAY + "Voice chat: " + (voice.enabled
                    ? ChatColor.GREEN + "on" + ChatColor.GRAY + ", range " + (voice.range == 0 ? "whole world" : voice.range + " blocks")
                            + ", up to " + voice.maxBitrate / 1000 + " kbit/s" + (voiceNeedsPermission ? ", needs " + OxidePermissions.VOICE_SPEAK : "")
                    : ChatColor.RED + "off"));
            long now = System.nanoTime();
            for (HydraSession session : tracker.sessions())
            {
                VoiceRelay relay = tracker.voice();
                String voiceState = !relay.isListening(session) ? "voice off"
                        : !relay.maySpeak(session) ? "voice on, muted"
                        : now - relay.lastSpokeNanos(session) < TimeUnit.SECONDS.toNanos(1) ? "speaking" : "voice on";
                long dropped = session.voiceFramesDropped();
                int ping = tracker.playerLists().pingOf(session.getPlayer().getName());
                sender.sendMessage(ChatColor.GRAY + " " + session.getPlayer().getName() + ": "
                        + (session.getClient() == null ? "unknown client" : session.getClient())
                        + (ping == ChannelProtocol.UNKNOWN_PING ? "" : ", " + ping + " ms")
                        + (voice.enabled && session.getClient() != null ? " (" + voiceState
                                + (dropped > 0 ? ", " + dropped + " voice frames dropped" : "") + ")" : ""));
            }
            return true;
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("mute") || args[0].equalsIgnoreCase("unmute")))
        {
            boolean mute = args[0].equalsIgnoreCase("mute");
            String name = args[1].toLowerCase(Locale.ROOT);
            boolean changed = mute ? voiceMuted.add(name) : voiceMuted.remove(name);
            List<String> saved;
            synchronized (voiceMuted)
            {
                saved = new ArrayList<>(voiceMuted);
            }
            config.setProperty("voice.muted", saved);
            config.save();
            // Takes effect at once for a player who is on.
            for (HydraSession session : tracker.sessions())
            {
                Player player = playerOf(session);
                if (player != null && player.getName().equalsIgnoreCase(args[1]))
                    tracker.voice().setMaySpeak(session, maySpeak(player));
            }
            sender.sendMessage((changed ? ChatColor.GREEN : ChatColor.YELLOW) + args[1]
                    + (mute ? (changed ? " is now muted in voice chat" : " was already muted in voice chat")
                            : (changed ? " may speak in voice chat again" : " was not muted in voice chat")));
            return true;
        }
        return false;
    }

    @Override
    public void onDisable()
    {
        if (sweepTask != -1) getServer().getScheduler().cancelTask(sweepTask);
        if (permissionTask != -1) getServer().getScheduler().cancelTask(permissionTask);
        if (viewTask != -1) getServer().getScheduler().cancelTask(viewTask);
        if (listTask != -1) getServer().getScheduler().cancelTask(listTask);
        if (pingTask != -1) getServer().getScheduler().cancelTask(pingTask);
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

    public boolean isChannelAvailable()
    {
        return listener != null && listener.isAlive();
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
