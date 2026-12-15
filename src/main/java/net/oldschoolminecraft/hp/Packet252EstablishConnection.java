package net.oldschoolminecraft.hp;

import net.minecraft.server.NetHandler;
import net.minecraft.server.Packet;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Server to client only: offers a Hydra client the TCPModem side channel at host:port. The token is
 * single-use; the client presents it in the channel's HELLO so the server knows which player the
 * connection belongs to.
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
}
