package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.util.RateLimit;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Players' pets: where each is (PET_STATE), who is told so, and whether its name may be shown.
 *
 * Each client moves its own player's pet and says where it is; the state is passed on to the players
 * the plugin names as near enough to draw it ({@link #setViewers}), of those only the ones who can see
 * the owner, and only while the pet is one the others are told of at all ({@link StatusRelay}).
 *
 * A pet's name is shown to nobody until whoever checks names ({@link #setNameChecker}, the chat filter)
 * has let it by ({@link #checkName}).
 */
public class PetRelay
{
    /** The most pet states passed on from one player in a second; a client sends ten at most. */
    static final int MAX_STATES_PER_SECOND = 20;

    /** One player's pet. Guarded by the tracker's lock. */
    public static class State
    {
        /** Where this client last said its pet is ({@link ChannelProtocol#readPetState}); null for nowhere. */
        private byte[] position;
        /** The channels that are told where this player's pet is. */
        private HydraSession[] viewers = HydraSession.NOBODY;
        private final RateLimit rate = new RateLimit(MAX_STATES_PER_SECOND);
        /** The name this client's CLIENT_STATUS gave, cleaned; empty for none. */
        private String requestedName = "";
        /** The name the checker last let by; null when the last one was blocked or none was checked. */
        private String approvedName;
        /** A check of the requested name is waiting for the checker. */
        private boolean checkQueued;
    }

    private final ConnectionTracker tracker;
    /** Told when a channel's pet name is to be checked; runs on the network thread. */
    private volatile Consumer<HydraSession> nameChecker;

    PetRelay(ConnectionTracker tracker)
    {
        this.tracker = tracker;
    }

    /**
     * A client's PET_STATE. The state is kept, and passed on at once to the players who are told of
     * this pet, if it is one the others are told of at all. One further from its owner than a pet
     * goes is passed on to nobody, and more than {@link #MAX_STATES_PER_SECOND} a second are dropped.
     */
    void onState(HydraSession session, DataInputStream body) throws IOException
    {
        byte[] position = ChannelProtocol.readPetState(body);
        if (position == null) return;
        long now = System.nanoTime();
        synchronized (tracker.lock)
        {
            State pet = session.pet;
            if (!pet.rate.allow(now)) return;
            pet.position = position;
            tell(session, pet.viewers, HydraSession.NOBODY);
        }
    }

    /**
     * Who is told where `session`'s player's pet is, from now on: the plugin names the players near
     * enough to draw it, and names them again whenever that may have changed. Of those, only the
     * ones who can see the owner ({@link Visibility#setSeenBy}) are told, so a player an owner is
     * hidden from (a vanished one) learns nothing of where the pet, and so the owner, is. One who is
     * newly among them is told where the pet is now. Nobody is told until this is called.
     */
    public void setViewers(HydraSession session, Collection<HydraSession> viewers)
    {
        List<HydraSession> others = new ArrayList<>(viewers);
        others.remove(session);
        HydraSession[] named = others.toArray(HydraSession.NOBODY);
        synchronized (tracker.lock)
        {
            HydraSession[] before = session.pet.viewers;
            if (Arrays.equals(before, named)) return;
            session.pet.viewers = named;
            tell(session, named, before);
        }
    }

    /** Tells `viewer`, who can newly see `owner`'s player, where the pet is if they are near it. Holds the lock. */
    void tellAbout(HydraSession owner, HydraSession viewer)
    {
        for (HydraSession near : owner.pet.viewers)
            if (near == viewer) tell(owner, new HydraSession[] { viewer }, HydraSession.NOBODY);
    }

    /** Tells everyone near `owner`'s pet where it is. Holds the lock. */
    void tellViewers(HydraSession owner)
    {
        tell(owner, owner.pet.viewers, HydraSession.NOBODY);
    }

    /**
     * Tells each of `viewers` that is not among `told` where `owner`'s pet is, if it has said so and
     * the pet is one others are told of. Holds the lock.
     */
    private void tell(HydraSession owner, HydraSession[] viewers, HydraSession[] told)
    {
        if (owner.pet.position == null || !tracker.statuses().sharesPet(owner)) return;
        int entity = owner.getPlayer().getEntityId();
        byte[] frame = null;
        for (HydraSession viewer : viewers)
        {
            // One the owner is hidden from is told nothing, whoever named them near.
            if (contains(told, viewer) || !tracker.visibility().sees(viewer, owner)) continue;
            if (frame == null) frame = ChannelProtocol.petStateOf(entity, owner.pet.position);
            // Only the newest matters: a viewer that reads slowly skips the ones between.
            viewer.sendLatest(entity, frame);
        }
    }

    private static boolean contains(HydraSession[] sessions, HydraSession session)
    {
        for (HydraSession other : sessions)
            if (other == session) return true;
        return false;
    }

    /** The pet was put away, so it is nowhere. Holds the lock. */
    void putAway(HydraSession session)
    {
        session.pet.position = null;
    }

    /** The channel is gone, and its pet and name with it. Holds the lock. */
    void clear(HydraSession session)
    {
        session.pet.position = null;
        session.pet.requestedName = "";
        session.pet.approvedName = "";
    }

    /**
     * Who checks pet names, such as against the server's chat filter. It is told, on a channel's
     * thread, each time that channel's client gives a name that has not been checked, and answers by
     * calling {@link #checkName} when it can (the plugin does on the server thread). A name is shown
     * to nobody until it has been checked. Without a checker every name is let by.
     */
    public void setNameChecker(Consumer<HydraSession> checker)
    {
        nameChecker = checker;
    }

    /**
     * Takes the pet name a client gave. True when it has to be checked and no check is waiting
     * already; then call {@link #queueNameCheck} once the lock is let go. Holds the lock.
     */
    boolean requestName(HydraSession session, String name)
    {
        State pet = session.pet;
        if (name.equals(pet.requestedName)) return false;
        pet.requestedName = name;
        // No name needs no check, and neither does any name when nobody checks them.
        if (name.isEmpty() || nameChecker == null)
        {
            pet.approvedName = name;
            return false;
        }
        if (pet.checkQueued) return false;
        pet.checkQueued = true;
        return true;
    }

    /** Hands `session`'s pet name to the checker. Not under the lock: the checker may take its time. */
    void queueNameCheck(HydraSession session)
    {
        Consumer<HydraSession> checker = nameChecker;
        if (checker != null) checker.accept(session);
    }

    /**
     * Checks the pet name `session`'s client gave, now: `allowed` says whether others may see it. A
     * name that is let by is shown with the pet from here on; one that is not is shown to nobody.
     * Call it again whenever the answer may have changed (the filter's rules, the player's standing).
     * `allowed` runs on the caller's thread, outside the tracker's lock.
     */
    public void checkName(HydraSession session, Predicate<String> allowed)
    {
        String name;
        synchronized (tracker.lock)
        {
            session.pet.checkQueued = false;
            name = session.pet.requestedName;
        }
        if (name.isEmpty()) return;
        boolean ok = allowed.test(name);
        synchronized (tracker.lock)
        {
            // The client gave another meanwhile: that one has a check of its own coming.
            if (!name.equals(session.pet.requestedName)) return;
            session.pet.approvedName = ok ? name : null;
            tracker.statuses().publish(session);
        }
    }

    /** The pet's name as the others may be told it: the one given, if it was let by; empty otherwise. Holds the lock. */
    String approvedName(HydraSession session)
    {
        State pet = session.pet;
        return pet.requestedName.equals(pet.approvedName) ? pet.requestedName : "";
    }
}
