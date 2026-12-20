package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;
import net.oldschoolminecraft.hp.util.OxidePermissions;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * What the others are told of each player (PLAYER_STATUS), and what the player's permissions allow
 * of it. A client asks for flags in its CLIENT_STATUS; the others are told those its player's
 * permissions allow ({@link #setAllowedFlags}), the server's own flags (Oxide, voice chat) and its
 * pet's name once the chat filter has let it by. Also sends each client its own permission nodes
 * (PERMISSIONS), which decide the same.
 */
public class StatusRelay
{
    /** One player's status. Guarded by the tracker's lock. */
    public static class State
    {
        /** The flags this client's CLIENT_STATUS asked for. */
        private int requestedFlags;
        /** The flags this player's permissions let others be told; none until they are checked. */
        private int allowedFlags;
        /** This client's CLIENT_STATUS named it Oxide ({@link ChannelProtocol#OXIDE_CLIENT}). */
        private boolean oxide;
        /** What the others were last told: the flags, and the pet's name (empty for none). */
        private int publicFlags;
        private String publicPetName = "";
        /** The permission nodes this client was last sent; null before the first. */
        private List<String> permissions;
    }

    private final ConnectionTracker tracker;

    StatusRelay(ConnectionTracker tracker)
    {
        this.tracker = tracker;
    }

    /** A client's CLIENT_STATUS: what it is, the flags it asks for and its pet's name. */
    void onClientStatus(HydraSession session, DataInputStream body) throws IOException
    {
        String client = Wire.readString(body, ChannelProtocol.MAX_CLIENT_STRING);
        String version = Wire.readString(body, ChannelProtocol.MAX_CLIENT_STRING);
        int flags = body.readInt();
        String petName = ChannelProtocol.readPetName(body);
        session.setClient((client + " " + version).trim());
        boolean checkName;
        synchronized (tracker.lock)
        {
            session.status.requestedFlags = flags;
            session.status.oxide = ChannelProtocol.OXIDE_CLIENT.equalsIgnoreCase(client.trim());
            // A pet that was put away is nowhere.
            if ((flags & ChannelProtocol.PET_MASK) == 0) tracker.pets().putAway(session);
            checkName = tracker.pets().requestName(session, petName);
            publish(session);
        }
        if (checkName) tracker.pets().queueNameCheck(session);
    }

    /**
     * Which of the flags a client asks for its player's permissions allow others to be told
     * ({@link OxidePermissions#allowedFlags}): {@link ChannelProtocol#FLAG_CLASSIC_WALK} for a player
     * with {@link OxidePermissions#CLASSIC_WALK}, {@link ChannelProtocol#PET_FLAGS} for one with
     * {@link OxidePermissions#PETS}. Nothing is allowed until this is called; taking a flag away
     * tells the others at once.
     */
    public void setAllowedFlags(HydraSession session, int allowedFlags)
    {
        synchronized (tracker.lock)
        {
            session.status.allowedFlags = allowedFlags;
            publish(session);
        }
    }

    /**
     * Sends `session` its player's permission nodes, unless they are the ones it was last sent.
     * The nodes are the whole list, already filtered by {@link OxidePermissions#filter}.
     */
    public void sendPermissions(HydraSession session, List<String> nodes)
    {
        synchronized (tracker.lock)
        {
            if (nodes.equals(session.status.permissions)) return;
            session.status.permissions = new ArrayList<>(nodes);
            // Under the lock, so two updates reach the client in the order they were decided.
            session.send(ChannelProtocol.permissions(nodes));
        }
    }

    /** Whether the others are told `session`'s player has a pet, so that there is one to place. */
    public boolean sharesPet(HydraSession session)
    {
        synchronized (tracker.lock)
        {
            return (session.status.publicFlags & ChannelProtocol.PET_MASK) != 0;
        }
    }

    /** The flags a PLAYER_LIST gives `session`'s player ({@link ChannelProtocol#LISTED_FLAGS}). Holds the lock. */
    int listedFlags(HydraSession session)
    {
        return session.status.publicFlags & ChannelProtocol.LISTED_FLAGS;
    }

    /** Tells `viewer`, who can newly see `owner`'s player, the status the others know. Holds the lock. */
    void tellAbout(HydraSession owner, HydraSession viewer)
    {
        State status = owner.status;
        if (status.publicFlags != 0)
            viewer.send(ChannelProtocol.playerStatus(owner.getPlayer().getEntityId(), status.publicFlags, status.publicPetName));
    }

    /** Tells `viewer`, who can no longer see `owner`'s player, that it has no status. Holds the lock. */
    void forgetFor(HydraSession owner, HydraSession viewer)
    {
        if (owner.status.publicFlags == 0) return;
        int entity = owner.getPlayer().getEntityId();
        viewer.dropLatest(entity);
        viewer.send(ChannelProtocol.playerStatus(entity, 0, ""));
    }

    /**
     * Works out what the others are told about `session`'s player (the flags its client asked for
     * that its permissions allow, {@link ChannelProtocol#FLAG_OXIDE} for an Oxide client, and its
     * pet's name if that was let by) and tells those who can see the player if that changed. Holds
     * the lock, so changes reach each client in the order they were decided; sending never blocks.
     */
    void publish(HydraSession session)
    {
        synchronized (tracker.lock)
        {
            State status = session.status;
            int flags = publicFlags(session);
            // The name goes with the pet, once it has been checked and let by.
            String name = (flags & ChannelProtocol.PET_MASK) != 0 ? tracker.pets().approvedName(session) : "";
            if (status.publicFlags == flags && status.publicPetName.equals(name)) return;
            boolean petChanged = ((status.publicFlags ^ flags) & ChannelProtocol.PET_MASK) != 0;
            status.publicFlags = flags;
            status.publicPetName = name;
            int entity = session.getPlayer().getEntityId();
            byte[] frame = ChannelProtocol.playerStatus(entity, flags, name);
            for (HydraSession viewer : tracker.visibility().viewersOf(session))
            {
                // Where the pet before this one was is not where this one is: a state that still
                // waits to be written goes, and the next is written after this status.
                if (petChanged) viewer.dropLatest(entity);
                viewer.send(frame);
            }
            // A pet the others are now told of: where it is, if its client has said.
            if (petChanged) tracker.pets().tellViewers(session);
        }
    }

    /** The flags the others are to be told of `session`'s player. Holds the lock. */
    private int publicFlags(HydraSession session)
    {
        State status = session.status;
        // A channel that was replaced or has ended no longer speaks for its player.
        if (!tracker.isCurrent(session)) return 0;
        int flags = status.requestedFlags & status.allowedFlags & ChannelProtocol.PUBLIC_FLAGS;
        // Without a pet there is none to be young.
        if ((flags & ChannelProtocol.PET_MASK) == 0) flags &= ~ChannelProtocol.FLAG_PET_YOUNG;
        // The server's own word, whatever the client asked for: its player plays on Oxide.
        if (status.oxide) flags |= ChannelProtocol.FLAG_OXIDE;
        // Also the server's own: the player has voice chat on, on a server that has it.
        if (status.oxide && tracker.voice().isOn(session)) flags |= ChannelProtocol.FLAG_VOICE;
        return flags;
    }

    /** The channel is gone: the others draw its player as any other again. */
    void clear(HydraSession session)
    {
        synchronized (tracker.lock)
        {
            session.status.requestedFlags = 0;
            session.status.oxide = false;
            tracker.voice().clear(session);
            tracker.pets().clear(session);
            publish(session);
        }
    }
}
