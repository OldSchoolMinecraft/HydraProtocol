package net.oldschoolminecraft.hp.protocol;

import com.google.gson.JsonObject;
import org.retromc.evolutions.core.events.JsonEvent;

/**
 * Server to client only: offers the side channel at host:port, a TCP port
 * ({@link net.oldschoolminecraft.hp.net.NetServer}). The token is single-use; the client presents it
 * in the channel's HELLO so the server knows which player the connection belongs to. The version is
 * {@link ChannelProtocol#VERSION}; a client that does not speak it opens no channel. Only clients
 * that list {@link #FEATURE} are sent it.
 */
public class ChannelOfferEvent extends JsonEvent
{
    public static final String FEATURE = "oxide:channel";
    public static final String TYPE = "oxide:CHANNEL_OFFER";
    public static final int MAX_HOST = 64;

    private final String host;
    private final int port;
    private final int version;
    private final String token;

    public ChannelOfferEvent(String host, int port, int version, String token)
    {
        this.host = host;
        this.port = port;
        this.version = version;
        this.token = token;
    }

    @Override
    public int getProtocol()
    {
        return 1;
    }

    @Override
    public String getType()
    {
        return TYPE;
    }

    @Override
    public JsonObject toData()
    {
        JsonObject data = new JsonObject();
        data.addProperty("host", host);
        data.addProperty("port", port);
        data.addProperty("version", version);
        data.addProperty("token", token);
        return data;
    }

    @Override
    public void fromData(JsonObject data)
    {
        throw new UnsupportedOperationException("only the server sends it");
    }
}
