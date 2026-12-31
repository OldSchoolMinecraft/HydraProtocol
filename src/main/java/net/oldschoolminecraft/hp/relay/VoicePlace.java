package net.oldschoolminecraft.hp.relay;

import java.util.UUID;

/** Who a voice belongs to and where their eyes are, as of the plugin's last look. */
public class VoicePlace
{
    public final UUID player;
    public final double x;
    public final double y;
    public final double z;

    public VoicePlace(UUID player, double x, double y, double z)
    {
        this.player = player;
        this.x = x;
        this.y = y;
        this.z = z;
    }
}
