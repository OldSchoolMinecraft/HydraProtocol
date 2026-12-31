package net.oldschoolminecraft.hp.managers;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.oldschoolminecraft.hp.HydraProtocol;
import net.oldschoolminecraft.hp.data.BukkitChannelPlayer;
import net.oldschoolminecraft.hp.hooks.PermissionSource;
import net.oldschoolminecraft.hp.net.Packet221Event;
import net.oldschoolminecraft.hp.net.Packet222Ping;
import net.oldschoolminecraft.hp.net.PacketTables;
import net.oldschoolminecraft.hp.protocol.ChannelOfferEvent;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.RelayProtocol;
import net.oldschoolminecraft.hp.relay.ConnectionTracker;
import net.oldschoolminecraft.hp.relay.RelayClient;
import net.oldschoolminecraft.hp.relay.RelayVoices;
import net.oldschoolminecraft.hp.util.OxidePermissions;
import net.oldschoolminecraft.hp.util.RateLimit;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.retromc.evolutions.core.events.JsonEvent;
import org.retromc.evolutions.core.events.JsonEventRegistry;
import org.retromc.evolutions.core.events.v1.ClientPrivilegesEvent;
import org.retromc.evolutions.core.events.v1.DisconnectEvent;
import org.retromc.evolutions.core.events.v1.HandshakeInitiationEvent;
import org.retromc.evolutions.core.events.v1.HandshakeResponseEvent;
import org.retromc.evolutions.core.events.v1.PlayerListEvent;
import org.retromc.evolutions.core.events.v1.VoipOfferEvent;
import org.retromc.evolutions.core.privileges.ClientPrivilege;
import org.retromc.evolutions.core.privileges.Privileges;
import org.retromc.evolutions.core.protocol.ConnectionType;
import org.retromc.evolutions.core.protocol.FeatureGate;
import org.retromc.evolutions.core.protocol.Features;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * The Evolutions protocol (Evolutions Core), which clients of several kinds speak in packets 221 and
 * 222 of the game's own connection: the handshake, each client's privileges, player list and ping,
 * and for a client that has the feature the offer of the Hydra channel. Runs on the server thread
 * alone.
 */
public class EvolutionsManager
{
    /** The most events taken from one client in a second; the rest are dropped. */
    private static final int MAX_EVENTS_PER_SECOND = 20;
    /** The longest event read from a client, in characters. */
    private static final int MAX_EVENT_LENGTH = 32768;
    private static final Gson GSON = new Gson();
    private static final String VOICE = ClientPrivilege.VOIP_CONNECT.name();
    private static final String TALK = ClientPrivilege.VOIP_TALK.name();

    /** One player whose client said it speaks the protocol. */
    private static class Client
    {
        private final RateLimit rate = new RateLimit(MAX_EVENTS_PER_SECOND);
        /** What the client answered; null before it has. */
        private HandshakeResponseEvent response;
        /** They were offered the Hydra channel, which has the voices too. */
        private boolean channelOffered;
        /** The privileges and the list it was last sent. */
        private Map<String, Boolean> privileges;
        private String list;
        /** The ping it was last sent, 0 once answered. */
        private long pingSentNanos;
        private int ping = ChannelProtocol.UNKNOWN_PING;
        /** Their place on the voice relay, and which relay that is: a reload makes a new one. */
        private RelayClient voice;
        private RelayVoices relay;

        private boolean takes(String eventType)
        {
            return response != null && FeatureGate.canSend(response.getEffectiveClientType(),
                    response.betaEvolutionsVersion, response.features, eventType, null, false);
        }

        private boolean has(String feature)
        {
            return response != null && FeatureGate.supports(response.getEffectiveClientType(),
                    response.betaEvolutionsVersion, response.features, feature);
        }
    }

    private HydraProtocol plugin;
    private boolean available;

    private final Map<Player, Client> clients = new IdentityHashMap<>();

    public EvolutionsManager(HydraProtocol plugin)
    {
        this.plugin = plugin;
    }

    /** Takes the protocol's packets, unless another plugin (ECC2) already speaks it here. */
    public void enable()
    {
        if (!plugin.getConfig().getBooleanOption("evolutions.enabled", true)) return;
        if (!PacketTables.register(Packet221Event.ID, Packet221Event.class) || !PacketTables.register(Packet222Ping.ID, Packet222Ping.class))
        {
            System.err.println("[HydraProtocol] Another plugin already uses packets 221 and 222, so it runs the handshake. Oxide clients will not open the Hydra channel");
            return;
        }

        Features.register(ChannelOfferEvent.FEATURE, null, ChannelOfferEvent.TYPE);
        Packet221Event.setReceiver(this::onEvent);
        Packet222Ping.setReceiver(this::onPing);
        available = true;
    }

    public void disable()
    {
        if (!available) return;
        Packet221Event.setReceiver(null);
        Packet222Ping.setReceiver(null);
        clients.clear();
        available = false;
    }

    /**
     * Whether a login's dimension byte says the client speaks the protocol, as Poseidon's bit flags
     * (most significant bit first). The first bit is Poseidon's own and may be either.
     */
    public static boolean speaksEvolutions(boolean[] bitFlags)
    {
        if (bitFlags == null || bitFlags.length != 8) return false;
        int type = 0;
        for (int i = 1; i < 8; i++) type = type << 1 | (bitFlags[i] ? 1 : 0);
        return type == ConnectionType.EVOLUTIONS_PROTOCOL;
    }

    /** A player joined: their client is told this server speaks the protocol too, if it does. */
    public void onJoin(Player player)
    {
        if (!available || !speaksEvolutions(player.getBitFlags())) return;
        clients.put(player, new Client());

        String serverName = plugin.getConfig().getString("server-list.name", "").trim();
        HandshakeInitiationEvent hello = new HandshakeInitiationEvent();
        hello.serverName = serverName.isEmpty() ? plugin.getServer().getServerName() : serverName;
        hello.pluginName = "HydraProtocol";
        hello.pluginVersion = plugin.getDescription().getVersion();
        hello.tablistTopText = hello.serverName;
        hello.tablistBottomText = "";
        hello.playerUuid = player.getUniqueId();
        hello.features = new ArrayList<>();
        hello.features.add(Features.PLAYER_LIST);
        hello.features.add(Features.PING);
        if (plugin.getChannelManager().isOpen()) hello.features.add(ChannelOfferEvent.FEATURE);
        if (plugin.getChannelManager().getTracker().relayVoices().isAvailable()) hello.features.add(Features.VOIP);
        send(player, hello);
    }

    public void onQuit(Player player)
    {
        forget(player);
    }

    private void forget(Player player)
    {
        clients.remove(player);
        plugin.getChannelManager().getTracker().relayVoices().remove(player.getUniqueId());
    }

    private void onEvent(Player player, String json)
    {
        Client client = clients.get(player);
        if (client == null || !client.rate.allow(System.nanoTime())) return;

        JsonEvent event = read(json);
        if (event instanceof HandshakeResponseEvent && client.response == null) onResponse(player, client, (HandshakeResponseEvent) event);
        if (event instanceof PlayerListEvent) sendList(player, client, true);
        if (event instanceof DisconnectEvent) forget(player);
    }

    /**
     * One of the events a client says here, or null for any other and for one that cannot be read.
     * The library's own decode would print a stack trace for each that a client gets wrong.
     */
    static JsonEvent read(String json)
    {
        if (json == null || json.length() > MAX_EVENT_LENGTH) return null;
        try
        {
            JsonObject root = GSON.fromJson(json, JsonObject.class);
            if (root == null || root.get("protocol").getAsInt() != 1) return null;
            String type = root.get("type").getAsString();
            // what is in a list from a client says nothing: it is asking for ours
            if (type.equals(PlayerListEvent.TYPE)) return new PlayerListEvent();
            if (type.equals(DisconnectEvent.TYPE)) return new DisconnectEvent();
            if (!type.equals(HandshakeResponseEvent.TYPE)) return null;
            HandshakeResponseEvent response = new HandshakeResponseEvent();
            response.fromData(root.getAsJsonObject("data"));
            // these are shown to other players
            response.clientType = shortened(response.clientType);
            response.clientVersion = shortened(response.clientVersion);
            response.betaEvolutionsVersion = shortened(response.betaEvolutionsVersion);
            return response;
        } catch (RuntimeException | StackOverflowError ex) {
            return null; // not worth the player's connection; the overflow is from deep nesting
        }
    }

    private static String shortened(String text)
    {
        if (text == null) return null;
        text = text.replace("\u00A7", "");
        return text.length() > ChannelProtocol.MAX_CLIENT_STRING ? text.substring(0, ChannelProtocol.MAX_CLIENT_STRING) : text;
    }

    private void onResponse(Player player, Client client, HandshakeResponseEvent response)
    {
        if (!response.accepted)
        {
            forget(player);
            return;
        }

        client.response = response;
        ChannelManager channel = plugin.getChannelManager();
        client.channelOffered = channel.isOpen() && client.takes(ChannelOfferEvent.TYPE);
        sendPrivileges(player, client);
        offerVoice(player, client);
        ping(player, client);
        if (!client.channelOffered) return;

        // the client opens its channel with this token, which says whose it is
        String token = channel.getTracker().tokens().issue(new BukkitChannelPlayer(player));
        send(player, new ChannelOfferEvent(channel.getHost(), channel.getPort(), ChannelProtocol.VERSION, token));
    }

    // -- privileges

    /** Tells each client what its player may do, if that changed. */
    public void refreshPrivileges()
    {
        for (Map.Entry<Player, Client> entry : clients.entrySet())
        {
            if (entry.getValue().response == null) continue;
            sendPrivileges(entry.getKey(), entry.getValue());
            offerVoice(entry.getKey(), entry.getValue());
        }
    }

    // -- voice chat, for clients without the Hydra channel

    /** Whether the client has voice chat by the relay. */
    private boolean usesRelay(Client client)
    {
        return !client.channelOffered && client.takes(VoipOfferEvent.TYPE)
                && plugin.getChannelManager().getTracker().relayVoices().isAvailable();
    }

    /** Tells the client where the voice relay is and lets it in, unless it was told of this one. */
    private void offerVoice(Player player, Client client)
    {
        if (!usesRelay(client)) return;
        ChannelManager channel = plugin.getChannelManager();
        RelayVoices relay = channel.getTracker().relayVoices();
        boolean known = client.relay == relay;
        if (!known)
        {
            client.voice = relay.admit(player.getUniqueId(), player.getEntityId());
            client.relay = relay;
        }
        relay.setMaySpeak(client.voice, channel.getSync().maySpeak(player));
        if (!known)
            send(player, new VoipOfferEvent(player.getUniqueId(), RelayVoices.codeOf(client.voice), channel.getHost(),
                    channel.getDatagramPort(), RelayProtocol.VERSION));
    }

    private void sendPrivileges(Player player, Client client)
    {
        PermissionSource permissions = plugin.getPermissionSource();
        List<String> everyone = plugin.getConfig().getStringList("evolutions.everyone", new ArrayList<>());
        ClientPrivilegesEvent event = privilegesOf(node -> permissions.has(player, node), everyone)
                .restrictedTo(client.response.privileges);
        // Voice chat goes by the plugin's own rules, the same for every client.
        boolean relay = usesRelay(client);
        if (event.getAllById().containsKey(VOICE)) event.setPrivilege(VOICE, relay);
        if (event.getAllById().containsKey(TALK)) event.setPrivilege(TALK, relay && plugin.getChannelManager().getSync().maySpeak(player));

        Map<String, Boolean> privileges = event.getAllById();
        if (privileges.equals(client.privileges)) return;
        client.privileges = privileges;
        send(player, event);
    }

    /**
     * What a player who holds the nodes `has` says they do may do: a privilege is given by its node,
     * by being listed in `everyone`, or by being on unless told otherwise. Flight is also given by
     * the node Oxide has always asked for.
     */
    static ClientPrivilegesEvent privilegesOf(Predicate<String> has, Collection<String> everyone)
    {
        ClientPrivilegesEvent event = new ClientPrivilegesEvent();
        for (Privileges.Definition privilege : Privileges.all())
        {
            boolean granted = privilege.defaultEnabled || everyone.contains(privilege.id) || has.test(privilege.permissionNode);
            if (!granted && privilege.id.equals(ClientPrivilege.FLY.name())) granted = has.test(OxidePermissions.FLIGHT);
            event.setPrivilege(privilege.id, granted);
        }
        return event;
    }

    // -- the player list

    /** Sends each client without a Hydra channel, which has a list of its own, its list if it changed. */
    public void updateLists()
    {
        for (Map.Entry<Player, Client> entry : clients.entrySet())
            sendList(entry.getKey(), entry.getValue(), false);
    }

    private void sendList(Player viewer, Client client, boolean asked)
    {
        if (!client.takes(PlayerListEvent.TYPE) || !Boolean.TRUE.equals(client.privileges.get(ClientPrivilege.PLAYER_LIST.name()))) return;
        ConnectionTracker tracker = plugin.getChannelManager().getTracker();
        if (tracker.isConnected(viewer.getName())) return;

        List<PlayerListEvent.PlayerEntry> entries = new ArrayList<>();
        for (Player player : plugin.getServer().getOnlinePlayers())
        {
            if (player != viewer && !viewer.canSee(player)) continue;
            Client theirs = clients.get(player);
            HandshakeResponseEvent response = theirs == null ? null : theirs.response;
            String[] ends = plugin.getPermissionSource().prefixAndSuffix(player);
            int ping = pingOf(player);
            entries.add(new PlayerListEvent.PlayerEntry(player.getUniqueId(), player.getName(), player.getDisplayName(),
                    Collections.<String>emptyList(), ends[0], ends[1], null, response != null,
                    response == null ? null : response.getEffectiveClientType(),
                    ping == ChannelProtocol.UNKNOWN_PING ? tracker.playerLists().pingOf(player.getName()) : ping,
                    null, false, false));
        }

        String json = JsonEventRegistry.encode(new PlayerListEvent(entries));
        if (!asked && json.equals(client.list)) return;
        client.list = json;
        send(viewer, json);
    }

    // -- pings

    public void pingAll()
    {
        for (Map.Entry<Player, Client> entry : clients.entrySet()) ping(entry.getKey(), entry.getValue());
    }

    private void ping(Player player, Client client)
    {
        if (!client.has(Features.PING)) return;
        client.pingSentNanos = System.nanoTime();
        ((CraftPlayer) player).getHandle().netServerHandler.sendPacket(new Packet222Ping(client.pingSentNanos));
    }

    private void onPing(Player player, long time)
    {
        Client client = clients.get(player);
        if (client == null || client.pingSentNanos == 0 || time != client.pingSentNanos) return;
        int took = (int) Math.min(ChannelProtocol.MAX_PING, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - time));
        client.pingSentNanos = 0;
        // smoothed as the channel's is (PlayerListRelay)
        client.ping = client.ping < 0 ? took : (client.ping * 3 + took) / 4;
    }

    /** How long the player's client takes to answer, or {@link ChannelProtocol#UNKNOWN_PING}. */
    public int pingOf(Player player)
    {
        Client client = clients.get(player);
        return client == null ? ChannelProtocol.UNKNOWN_PING : client.ping;
    }

    // -- for /hydranet status

    public boolean isAvailable()
    {
        return available;
    }

    /** "name: client version" for each client that finished the handshake. */
    public List<String> describeClients()
    {
        List<String> lines = new ArrayList<>();
        for (Map.Entry<Player, Client> entry : clients.entrySet())
        {
            HandshakeResponseEvent response = entry.getValue().response;
            if (response == null) continue;
            String line = entry.getKey().getName() + ": " + response.getEffectiveClientType() + " " + response.getEffectiveClientVersion();
            RelayClient voice = entry.getValue().voice;
            if (voice != null && usesRelay(entry.getValue()))
            {
                String state = !voice.isConnected() ? "voice off" : voice.maySpeak() ? "voice on" : "voice on, muted";
                if (voice.isConnected() && System.nanoTime() - voice.lastSpokeNanos() < TimeUnit.SECONDS.toNanos(1)) state = "speaking";
                line += " (" + state + ")";
            }
            lines.add(line);
        }
        return lines;
    }

    private static void send(Player player, JsonEvent event)
    {
        send(player, JsonEventRegistry.encode(event));
    }

    private static void send(Player player, String json)
    {
        ((CraftPlayer) player).getHandle().netServerHandler.sendPacket(new Packet221Event(json));
    }
}
