package net.oldschoolminecraft.hp.net;

import net.minecraft.server.NetHandler;
import net.minecraft.server.NetServerHandler;
import net.minecraft.server.Packet;
import org.bukkit.entity.Player;
import org.retromc.evolutions.core.protocol.JsonEventPacketCodec;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.function.BiConsumer;

/** An event of the Evolutions protocol, as JSON, in either direction. */
public class Packet221Event extends Packet
{
    public static final int ID = 221;

    /** Given each event a player's client sends, on the server thread. */
    private static volatile BiConsumer<Player, String> receiver;

    private String json;

    public Packet221Event()
    {
        // Packet.a(int) instantiates registered packets reflectively.
    }

    public Packet221Event(String json)
    {
        this.json = json;
    }

    public static void setReceiver(BiConsumer<Player, String> receiver)
    {
        Packet221Event.receiver = receiver;
    }

    @Override
    public void a(DataInputStream in) throws IOException
    {
        json = JsonEventPacketCodec.read(in);
    }

    @Override
    public void a(DataOutputStream out) throws IOException
    {
        JsonEventPacketCodec.write(out, json);
    }

    @Override
    public void a(NetHandler handler)
    {
        BiConsumer<Player, String> receiver = Packet221Event.receiver;
        // one from a client still logging in is for nobody
        if (receiver != null && handler instanceof NetServerHandler)
            receiver.accept(((NetServerHandler) handler).getPlayer(), json);
    }

    @Override
    public int a()
    {
        return JsonEventPacketCodec.size(json);
    }
}
