package net.oldschoolminecraft.hp;

import org.bukkit.util.config.Configuration;

import java.io.File;

public class PluginConfig extends Configuration
{
    /** The placeholder an unedited config has for the advertised host. */
    public static final String UNSET_HOST = "IP_OR_HOST_HERE";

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
        // The local address the channel listens on; 0.0.0.0 for every interface.
        generateConfigOption("settings.bind-address", "0.0.0.0");
        generateConfigOption("settings.version", ChannelProtocol.VERSION);
        // How long a client has to open its channel after joining.
        generateConfigOption("settings.token-lifetime-seconds", 60);
        // How often each connected player's permissions are checked for changes to send their client.
        generateConfigOption("settings.permission-refresh-seconds", 5);
    }

    private void generateConfigOption(String key, Object defaultValue)
    {
        if (this.getProperty(key) == null) this.setProperty(key, defaultValue);
        final Object value = this.getProperty(key);
        this.removeProperty(key);
        this.setProperty(key, value);
    }

    public Object getConfigOption(String key)
    {
        return this.getProperty(key);
    }

    public Object getConfigOption(String key, Object defaultValue)
    {
        Object value = getConfigOption(key);
        if (value == null) value = defaultValue;
        return value;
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
