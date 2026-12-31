package net.oldschoolminecraft.hp.util;

import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import org.bukkit.util.config.Configuration;

import java.io.File;

public class PluginConfig extends Configuration
{
    /** The placeholder an unedited config has for the advertised host. */
    public static final String UNSET_HOST = "IP_OR_HOST_HERE";

    /** Where the public server list takes pings. */
    public static final String SERVER_LIST_URL = "https://micro.os-mc.net/servers/ping";

    public PluginConfig(File file)
    {
        super(file);
        reload();
    }

    public void reload()
    {
        load();
        write();
        save();
    }

    private void write()
    {
        // The host and port clients are told to connect to (a public address or hostname).
        generateConfigOption("settings.host", UNSET_HOST);
        generateConfigOption("settings.port", 25569);
        // The UDP port voices travel by where a client can be reached by it (it falls back to the
        // TCP port where not); the same number as the port unless set otherwise, and 0 for none.
        generateConfigOption("settings.udp-port", getIntOption("settings.port", 25569));
        // The local address the channel listens on; 0.0.0.0 for every interface.
        generateConfigOption("settings.bind-address", "0.0.0.0");
        generateConfigOption("settings.version", ChannelProtocol.VERSION);
        // How long a client has to open its channel after joining.
        generateConfigOption("settings.token-lifetime-seconds", 60);
        // How often each connected player's permissions are checked for changes to send their client.
        generateConfigOption("settings.permission-refresh-seconds", 5);
        // Proximity voice chat between Oxide players (see VoiceProtocol).
        generateConfigOption("voice.enabled", true);
        // How far a voice carries, in blocks; 0 for the whole world.
        generateConfigOption("voice.range", 48);
        // The most bits a second a client may code its voice with (6000 to 64000).
        generateConfigOption("voice.max-bitrate", 32000);
        // Whether a player needs oxide.voice.speak to be heard; without it everyone may speak.
        generateConfigOption("voice.require-permission", false);
        // Players muted with /hydranet mute, by name.
        generateConfigOption("voice.muted", new java.util.ArrayList<String>());
        // How Oxide's tab list names each player: {prefix} and {suffix} are their rank's from
        // PermissionsEx, {name} the name chat shows for them (a nickname, or their name), and
        // {username} always their name. & colour codes work here and in prefixes.
        generateConfigOption("player-list.format", ListNames.DEFAULT_FORMAT);
        // Speaks the Evolutions protocol with clients that know it (Oxide, Beta Evolutions). The
        // Hydra channel is offered through it. Read when the plugin starts.
        generateConfigOption("evolutions.enabled", true);
        // The protocol's privileges every player has; the rest are given by their permission
        // nodes, such as evolutions.client.fullbright.
        generateConfigOption("evolutions.everyone", java.util.Collections.singletonList("PLAYER_LIST"));
        // Which emotes are passed on to other players: "all", or "allowlist" for only the clips
        // whose fingerprint is listed below (and Oxide's own, with allow-builtin). A clip's
        // fingerprint is SHA-256 of its JSON; /hydranet emotes recent shows the last ones played,
        // and /hydranet emotes allow <player> lists the one a player just played. Players with
        // oxide.emotes.any may play any emote.
        generateConfigOption("emotes.mode", "all");
        generateConfigOption("emotes.allow-builtin", true);
        // Fingerprints, each optionally followed by a space and a label of your own.
        generateConfigOption("emotes.allowed", new java.util.ArrayList<String>());
        // Whether this server is shown to everyone in Oxide's multiplayer list while it is running.
        generateConfigOption("server-list.enabled", false);
        // The address players join by, with :port if it is not the server's own. It has to lead to
        // this machine. Blank for settings.host.
        generateConfigOption("server-list.address", "");
        // Blank for server-name in server.properties.
        generateConfigOption("server-list.name", "");
        generateConfigOption("server-list.description", "");
        generateConfigOption("server-list.url", SERVER_LIST_URL);
    }

    /** A true/false option, accepting the quoted words older configs were written with. */
    public boolean getBooleanOption(String key, boolean defaultValue)
    {
        Object value = getProperty(key);
        if (value instanceof Boolean) return (Boolean) value;
        if (value != null)
        {
            String text = value.toString().trim();
            if (text.equalsIgnoreCase("true")) return true;
            if (text.equalsIgnoreCase("false")) return false;
        }
        return defaultValue;
    }

    private void generateConfigOption(String key, Object defaultValue)
    {
        if (this.getProperty(key) == null) this.setProperty(key, defaultValue);
        final Object value = this.getProperty(key);
        this.removeProperty(key);
        this.setProperty(key, value);
    }

    /** An integer option, accepting the quoted numbers older configs were written with. */
    public int getIntOption(String key, int defaultValue)
    {
        Object value = getProperty(key);
        if (value instanceof Number) return ((Number) value).intValue();
        if (value != null)
        {
            try
            {
                return Integer.parseInt(value.toString().trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return defaultValue;
    }
}
