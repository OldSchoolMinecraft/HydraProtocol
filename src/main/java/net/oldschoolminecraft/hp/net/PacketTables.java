package net.oldschoolminecraft.hp.net;

import net.minecraft.server.Packet;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;

/** Puts the plugin's packets in the server's packet tables, so they can be sent and received. */
public class PacketTables
{
    private PacketTables()
    {
    }

    /**
     * Registers `packet` under `id`, for both directions. After /reload the old class loader's class
     * is still there, so that entry is replaced. False if another plugin has the id.
     */
    public static boolean register(int id, Class<? extends Packet> packet)
    {
        try
        {
            Map<?, ?> idToClass = (Map<?, ?>) table("packetIdToClassMap");
            Class<?> registered = (Class<?>) idToClass.get(id);
            if (registered == packet) return true;
            if (registered != null)
            {
                if (!registered.getName().equals(packet.getName())) return false;
                idToClass.remove(id);
                ((Map<?, ?>) table("packetClassToIdMap")).remove(registered);
                ((Set<?>) table("clientPacketIdList")).remove(id);
                ((Set<?>) table("serverPacketIdList")).remove(id);
            }
            Packet.registerPacket(id, true, true, packet);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.err.println("[HydraProtocol] Could not register packet " + id + ": " + e);
            return false;
        }
    }

    private static Object table(String name) throws ReflectiveOperationException
    {
        Field field = Packet.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }
}
