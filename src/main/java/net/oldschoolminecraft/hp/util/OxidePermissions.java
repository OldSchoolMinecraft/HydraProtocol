package net.oldschoolminecraft.hp.util;

import net.oldschoolminecraft.hp.protocol.ChannelProtocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Which of a player's permission nodes their Oxide client is told: the ones that start with
 * {@code oxide}, such as {@code oxide.staff.flight}. Kept free of Bukkit types so it can be tested
 * on its own.
 */
public class OxidePermissions
{
    /** What a node has to start with to be sent to the client. */
    public static final String PREFIX = "oxide";
    /** The node that lets a player fly: the client asks for it, or for the Evolutions protocol's FLY. */
    public static final String FLIGHT = "oxide.staff.flight";
    /**
     * The node a player needs for other players to see the classic walking animation their client
     * has turned on. Without it the client's setting is kept to itself.
     */
    public static final String CLASSIC_WALK = "oxide.special.classicwalk";
    /**
     * The node a player needs to have a pet on the server: with it, other players are told which
     * pet the player's client chose and draw it beside them. The client asks for the same node
     * before it shows the player their own pet, so nobody has a pet only they can see.
     */
    public static final String PETS = "oxide.pets";
    /**
     * The node a player needs to be heard in voice chat, where the config asks for one
     * ({@code voice.require-permission}). Without that option everyone may speak.
     */
    public static final String VOICE_SPEAK = "oxide.voice.speak";
    /**
     * The node that lets a player play any emote where {@code emotes.mode} is {@code allowlist}:
     * their emotes are passed on whether or not their clip is listed.
     */
    public static final String EMOTES_ANY = "oxide.emotes.any";

    private OxidePermissions()
    {
    }

    /**
     * The status flags others may be told of a player, given which of the nodes the player holds:
     * {@link #CLASSIC_WALK} for the classic walk and {@link #PETS} for the pet.
     */
    public static int allowedFlags(boolean classicWalk, boolean pets)
    {
        return (classicWalk ? ChannelProtocol.FLAG_CLASSIC_WALK : 0) | (pets ? ChannelProtocol.PET_FLAGS : 0);
    }

    /**
     * The nodes to send, in the order given (PermissionsEx answers with the first node that matches,
     * so the client needs that order). A negated node ({@code -oxide.staff.flight}) is kept with its
     * dash: without it the client would grant what a wildcard such as {@code oxide.*} gives and the
     * negation takes away. Duplicates, and nodes too long for the channel, are left out.
     */
    public static List<String> filter(String[] nodes)
    {
        List<String> kept = new ArrayList<>();
        if (nodes == null) return kept;
        for (String node : nodes)
        {
            if (node == null) continue;
            String name = node.startsWith("-") ? node.substring(1) : node;
            if (!name.startsWith(PREFIX)) continue;
            if (node.getBytes(StandardCharsets.UTF_8).length > ChannelProtocol.MAX_PERMISSION) continue;
            if (kept.contains(node)) continue;
            if (kept.size() == ChannelProtocol.MAX_PERMISSIONS) break;
            kept.add(node);
        }
        return kept;
    }
}
