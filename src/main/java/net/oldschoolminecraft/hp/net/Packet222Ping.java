package net.oldschoolminecraft.hp.net;

import net.minecraft.server.NetHandler;
import net.minecraft.server.NetServerHandler;
import net.minecraft.server.Packet;
import org.bukkit.entity.Player;
import org.retromc.evolutions.core.protocol.PingPacketCodec;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.function.BiConsumer;

/** The Evolutions protocol's ping: the server's clock, which the client sends straight back. */
public class Packet222Ping extends Packet
{
    public static final int ID = 222;

    /** Given each time a player's client sends back, on the server thread. */
    private static volatile BiConsumer<Player, Long> receiver;

    private long time;

    public Packet222Ping()
    {
        // Packet.a(int) instantiates registered packets reflectively.
    }

    public Packet222Ping(long time)
    {
        this.time = time;
    }

    public static void setReceiver(BiConsumer<Player, Long> receiver)
    {
        Packet222Ping.receiver = receiver;
    }

    @Override
    public void a(DataInputStream in) throws IOException
    {
        time = PingPacketCodec.read(in);
    }

    @Override
    public void a(DataOutputStream out) throws IOException
    {
        PingPacketCodec.write(out, time);
    }

    @Override
    public void a(NetHandler handler)
    {
        BiConsumer<Player, Long> receiver = Packet222Ping.receiver;
        if (receiver != null && handler instanceof NetServerHandler)
            receiver.accept(((NetServerHandler) handler).getPlayer(), time);
    }

    @Override
    public int a()
    {
        return PingPacketCodec.SIZE;
    }
}
