package net.oldschoolminecraft.hp.net;

import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.minecraft.server.NetHandler;
import net.minecraft.server.Packet;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;

/**
 * Server to client only: offers a Hydra client the side channel at host:port, a TCP port
 * ({@link NetServer}). The token is single-use; the client presents it in the channel's HELLO so the
 * server knows which player the connection belongs to. The protocol version is
 * {@link ChannelProtocol#VERSION}; a client that does not speak it opens no channel.
 *
 * Wire layout (after the id byte 252): string16 host (at most 64 chars), int port, int protocol
 * version, string16 token (at most 64 chars).
 */
public class Packet252EstablishConnection extends Packet
{
    public static final int ID = 252;
    public static final int MAX_HOST = 64;

    private String host;
    private int port;
    private int protocolVersion;
    private String token;

    public Packet252EstablishConnection()
    {
        // Packet.a(int) instantiates registered packets reflectively.
    }

    public Packet252EstablishConnection(String host, int port, int protocolVersion, String token)
    {
        this.host = host;
        this.port = port;
        this.protocolVersion = protocolVersion;
        this.token = token;
    }

    @Override
    public void a(DataInputStream dataInputStream) throws IOException
    {
        host = a(dataInputStream, MAX_HOST);
        port = dataInputStream.readInt();
        protocolVersion = dataInputStream.readInt();
        token = a(dataInputStream, ChannelProtocol.MAX_TOKEN);
    }

    @Override
    public void a(DataOutputStream dataOutputStream) throws IOException
    {
        a(host, dataOutputStream);
        dataOutputStream.writeInt(port);
        dataOutputStream.writeInt(protocolVersion);
        a(token, dataOutputStream);
    }

    @Override
    public void a(NetHandler netHandler)
    {
        // Never sent by clients (registered as client-bound only).
    }

    @Override
    public int a()
    {
        return 2 + host.length() * 2 + 4 + 4 + 2 + token.length() * 2;
    }

    /**
     * Puts this packet in the server's packet tables, so it can be sent. After /reload the old class
     * loader's class is still registered under the id, so that entry is replaced.
     */
    public static void register()
    {
        try
        {
            Packet.registerPacket(ID, true, false, Packet252EstablishConnection.class);
            return;
        } catch (IllegalArgumentException duplicate) {
            // Registered by an earlier load of this plugin.
        }
        try
        {
            Map<?, ?> idToClass = (Map<?, ?>) packetTable("packetIdToClassMap");
            Map<?, ?> classToId = (Map<?, ?>) packetTable("packetClassToIdMap");
            Object stale = idToClass.remove(ID);
            if (stale != null) classToId.remove(stale);
            ((Set<?>) packetTable("clientPacketIdList")).remove(ID);
            ((Set<?>) packetTable("serverPacketIdList")).remove(ID);
            Packet.registerPacket(ID, true, false, Packet252EstablishConnection.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("[HydraProtocol] Could not register Packet252EstablishConnection: " + e);
        }
    }

    private static Object packetTable(String name) throws ReflectiveOperationException
    {
        Field field = Packet.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }
}
