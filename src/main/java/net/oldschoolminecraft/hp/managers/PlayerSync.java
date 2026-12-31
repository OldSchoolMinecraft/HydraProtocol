package net.oldschoolminecraft.hp.managers;

import net.oldschoolminecraft.hp.data.BukkitChannelPlayer;
import net.oldschoolminecraft.hp.data.EmotePolicy;
import net.oldschoolminecraft.hp.data.VoiceSettings;
import net.oldschoolminecraft.hp.hooks.PermissionSource;
import net.oldschoolminecraft.hp.hooks.PetNameFilter;
import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.relay.ConnectionTracker;
import net.oldschoolminecraft.hp.relay.RelayClient;
import net.oldschoolminecraft.hp.relay.VoicePlace;
import net.oldschoolminecraft.hp.util.ListNames;
import net.oldschoolminecraft.hp.util.OxidePermissions;
import net.oldschoolminecraft.hp.util.PluginConfig;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.ToIntFunction;

/**
 * What the tracker needs to know from the server, worked out on the server thread, where Bukkit and
 * PermissionsEx are read: each player's permissions, whether their pet's name passes the chat
 * filter, who can see whom and who is near whom, who is online, and who may speak in voice chat.
 */
public class PlayerSync
{
    /**
     * How near a pet's owner a player is told where the pet is, in blocks. A client draws the pets
     * of players within 64; the rest is so that it knows where one is before it has to draw it.
     */
    static final double PET_VIEW_RANGE = 96.0;

    /** A player's eyes above their feet. */
    private static final double EYE_HEIGHT = 1.62;

    private final Server server;
    private final PluginConfig config;
    private final ConnectionTracker tracker;
    private final PermissionSource permissions;
    private final PetNameFilter petNames;
    /** Whether voice chat needs oxide.voice.speak, and the players muted in it, by lower-case name. */
    private final boolean voiceNeedsPermission;
    private final Set<String> voiceMuted = Collections.synchronizedSet(new LinkedHashSet<>());
    /** {@code player-list.format}: how a listed player's prefix, name and suffix are laid out. */
    private final String listFormat;
    /** The blocked pet name each channel's player was last told of, so they are told once. */
    private final Map<HydraSession, String> warnedPetNames = new WeakHashMap<>();

    /** Reads voice chat's options from `config` and gives them to `tracker`. */
    public PlayerSync(Server server, PluginConfig config, ConnectionTracker tracker, PermissionSource permissions,
            PetNameFilter petNames)
    {
        this.server = server;
        this.config = config;
        this.tracker = tracker;
        this.permissions = permissions;
        this.petNames = petNames;
        voiceNeedsPermission = config.getBooleanOption("voice.require-permission", false);
        listFormat = config.getString("player-list.format", ListNames.DEFAULT_FORMAT);
        for (String name : config.getStringList("voice.muted", new ArrayList<>()))
            voiceMuted.add(name.toLowerCase(Locale.ROOT));
        tracker.voice().setSettings(new VoiceSettings(config.getBooleanOption("voice.enabled", true),
                config.getIntOption("voice.range", 48), config.getIntOption("voice.max-bitrate", 32000)));
        List<String> problems = new ArrayList<>();
        tracker.emotes().setPolicy(EmotePolicy.from(config.getString("emotes.mode", "all"),
                config.getBooleanOption("emotes.allow-builtin", true),
                config.getStringList("emotes.allowed", new ArrayList<>()), problems));
        for (String problem : problems) System.err.println("[HydraProtocol] " + problem);
    }

    /** Puts a changed emote policy into effect and into the config. */
    public void setEmotePolicy(EmotePolicy policy)
    {
        tracker.emotes().setPolicy(policy);
        config.setProperty("emotes.mode", policy.mode().toString());
        config.setProperty("emotes.allowed", policy.configEntries());
        config.save();
    }

    public boolean voiceNeedsPermission()
    {
        return voiceNeedsPermission;
    }

    /** The Bukkit player of a channel that is open and whose player is on, or null. */
    public static Player playerOf(HydraSession session)
    {
        if (session.isClosed() || !(session.getPlayer() instanceof BukkitChannelPlayer)) return null;
        Player player = ((BukkitChannelPlayer) session.getPlayer()).getPlayer();
        return player.isOnline() ? player : null;
    }

    /** {@link #sendPermissions} for every channel: a permission given or taken reaches the client. */
    public void refreshPermissions()
    {
        for (HydraSession session : tracker.sessions()) sendPermissions(session);
    }

    /**
     * Sends a client its player's `oxide` permission nodes, if they changed since it was last told,
     * and lets the others see its classic walk and its pet only while the player holds the node for
     * each.
     */
    public void sendPermissions(HydraSession session)
    {
        Player player = playerOf(session);
        if (player == null) return;
        tracker.statuses().sendPermissions(session, permissions.oxideNodes(player));
        tracker.statuses().setAllowedFlags(session, OxidePermissions.allowedFlags(
                permissions.has(player, OxidePermissions.CLASSIC_WALK),
                permissions.has(player, OxidePermissions.PETS)));
        tracker.voice().setMaySpeak(session, maySpeak(player));
        tracker.emotes().setUnrestricted(session, permissions.has(player, OxidePermissions.EMOTES_ANY));
        // The filter's rules and the player's standing with it may have changed since the name was given.
        checkPetName(session);
    }

    /**
     * Puts the name a client gave its pet through the chat filter. Others see the name only if it
     * passes; a player whose name does not is told so, once for each name.
     */
    public void checkPetName(HydraSession session)
    {
        Player player = playerOf(session);
        if (player == null) return;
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

    /** Whether a player's voice is passed on: voice chat is on, they hold the node if one is needed, and nobody muted them. */
    public boolean maySpeak(Player player)
    {
        return tracker.voice().settings().enabled
                && (!voiceNeedsPermission || permissions.has(player, OxidePermissions.VOICE_SPEAK))
                && !voiceMuted.contains(player.getName().toLowerCase(Locale.ROOT));
    }

    /**
     * Mutes or unmutes `name` in voice chat, keeps it in the config, and tells their client at once
     * if they are on. Whether that changed anything.
     */
    public boolean setMuted(String name, boolean mute)
    {
        String key = name.toLowerCase(Locale.ROOT);
        boolean changed = mute ? voiceMuted.add(key) : voiceMuted.remove(key);
        List<String> saved;
        synchronized (voiceMuted)
        {
            saved = new ArrayList<>(voiceMuted);
        }
        config.setProperty("voice.muted", saved);
        config.save();
        for (HydraSession session : tracker.sessions())
        {
            Player player = playerOf(session);
            if (player != null && player.getName().equalsIgnoreCase(name))
                tracker.voice().setMaySpeak(session, maySpeak(player));
        }
        return changed;
    }

    /**
     * Names, for each player, the players who can see them ({@link Player#canSee}): only they are
     * told of the player's status, pet and emotes, so a vanished player's reach nobody they are
     * hidden from. Of those, the ones told where the player's pet is, if the others are told of it:
     * the ones in the same world within {@link #PET_VIEW_RANGE} of its owner. And the ones who hear
     * the player in voice chat: the same world, within its range.
     */
    public void updateViewers()
    {
        List<HydraSession> sessions = tracker.sessions();
        Player[] players = new Player[sessions.size()];
        Location[] places = new Location[sessions.size()];
        for (int i = 0; i < players.length; i++)
        {
            players[i] = playerOf(sessions.get(i));
            if (players[i] != null) places[i] = players[i].getLocation();
        }
        VoiceSettings voice = tracker.voice().settings();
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
                if (voice.enabled && sameWorld && (voice.range == 0 || distanceSquared <= (double) voice.range * voice.range))
                    hearing.add(sessions.get(j));
            }
            // Who sees them first: a player is told of a pet before they are told where it is.
            tracker.visibility().setSeenBy(sessions.get(i), seenBy);
            tracker.pets().setViewers(sessions.get(i), near);
            tracker.voice().setListeners(sessions.get(i), hearing);
        }
        updateRelayListeners(sessions, players, places, voice);
    }

    /** Names who hears whom where a player who has voice chat by the relay is either of them. */
    private void updateRelayListeners(List<HydraSession> sessions, Player[] players, Location[] places, VoiceSettings voice)
    {
        List<Player> relayPlayers = new ArrayList<>();
        List<RelayClient> clients = new ArrayList<>();
        for (Player player : server.getOnlinePlayers())
        {
            RelayClient client = tracker.relayVoices().get(player.getUniqueId());
            if (client == null) continue;
            relayPlayers.add(player);
            clients.add(client);
        }
        for (int i = 0; i < players.length; i++)
        {
            List<RelayClient> hearing = new ArrayList<>();
            for (int j = 0; players[i] != null && j < clients.size(); j++)
                if (hears(relayPlayers.get(j), relayPlayers.get(j).getLocation(), players[i], places[i], voice)) hearing.add(clients.get(j));
            tracker.relayVoices().setListeners(sessions.get(i), players[i] == null ? null : placeOf(players[i], places[i]), hearing);
        }
        for (int i = 0; i < clients.size(); i++)
        {
            Player speaker = relayPlayers.get(i);
            Location at = speaker.getLocation();
            List<HydraSession> hearing = new ArrayList<>();
            List<RelayClient> relayHearing = new ArrayList<>();
            for (int j = 0; j < players.length; j++)
                if (players[j] != null && hears(players[j], places[j], speaker, at, voice)) hearing.add(sessions.get(j));
            for (int j = 0; j < clients.size(); j++)
                if (hears(relayPlayers.get(j), relayPlayers.get(j).getLocation(), speaker, at, voice)) relayHearing.add(clients.get(j));
            tracker.relayVoices().setListeners(clients.get(i), placeOf(speaker, at), hearing, relayHearing);
        }
    }

    private static VoicePlace placeOf(Player player, Location at)
    {
        return new VoicePlace(player.getUniqueId(), at.getX(), at.getY() + EYE_HEIGHT, at.getZ());
    }

    /** Whether a voice carries from `speaker` to `listener`: as in {@link #updateViewers}. */
    private static boolean hears(Player listener, Location ear, Player speaker, Location at, VoiceSettings voice)
    {
        return voice.enabled && listener != speaker && ear.getWorld() == at.getWorld() && listener.canSee(speaker)
                && (voice.range == 0 || ear.distanceSquared(at) <= (double) voice.range * voice.range);
    }

    /**
     * Names, for each player with a channel, the players their client lists: everyone online they
     * can see ({@link Player#canSee}), themself too, in the server's order, each with the name chat
     * shows for them. The tracker adds what it knows of each: their flags and their ping. `pings`
     * is the ping of a player without a channel.
     */
    public void updatePlayerLists(ToIntFunction<Player> pings)
    {
        Player[] online = server.getOnlinePlayers();
        // Each player's name is worked out once a round, however many lists they are in.
        Map<Player, String> listNames = new java.util.IdentityHashMap<>();
        for (HydraSession session : tracker.sessions())
        {
            Player viewer = playerOf(session);
            if (viewer == null) continue;
            List<ChannelProtocol.Listed> listed = new ArrayList<>(online.length);
            for (Player player : online)
                if (player == viewer || viewer.canSee(player))
                    listed.add(new ChannelProtocol.Listed(player.getName(), listNames.computeIfAbsent(player, this::listName), 0, pings.applyAsInt(player)));
            tracker.playerLists().set(session, listed);
        }
    }

    /**
     * The name the player list shows for `player`: their rank's prefix, the name chat shows for them
     * and their suffix, as {@code player-list.format} lays them out ({@link ListNames}); empty where
     * that is just their name.
     */
    private String listName(Player player)
    {
        String[] ends = permissions.prefixAndSuffix(player);
        return ListNames.of(listFormat, player.getName(), player.getDisplayName(), ends[0], ends[1]);
    }
}
