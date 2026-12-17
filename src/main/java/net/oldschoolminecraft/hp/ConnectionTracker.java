package net.oldschoolminecraft.hp;

import java.io.DataInputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Ties channels to players and relays what one player's client says to the others'.
 *
 * What a player's client says (their status, their emotes, where their pet is) goes only to the
 * players who can see that player ({@link #setSeenBy}), so that nothing of a hidden player, a
 * vanished one, reaches anyone they are hidden from.
 *
 * A player who joins with the Hydra login marker is given a one-time token in
 * Packet252EstablishConnection. The client presents it in the channel's HELLO, which is how an
 * incoming TCPModem connection is matched to a logged-in player. Tokens expire and are single-use.
 */
public final class ConnectionTracker
{
    /** The shortest gap between two emotes from one player; faster ones are dropped. */
    static final long MIN_PLAY_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    /** The most pet states passed on from one player in a second; a client sends ten at most. */
    static final int MAX_PET_STATES_PER_SECOND = 20;

    /**
     * The most voice frames passed on from one player in a second. A client sends fifty; the rest
     * is room for a burst after its connection stalled.
     */
    static final int MAX_VOICE_FRAMES_PER_SECOND = 75;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Voice chat as the server has it set up. */
    public static final class VoiceSettings
    {
        /** No voice chat: clients are sent no VOICE_CONFIG and voices are passed on to nobody. */
        public static final VoiceSettings OFF = new VoiceSettings(false, 0, 0);

        public final boolean enabled;
        /** How far a voice carries, in blocks; 0 for the whole world. */
        public final int range;
        /** The most bits a second a client may code its voice with. */
        public final int maxBitrate;

        public VoiceSettings(boolean enabled, int range, int maxBitrate)
        {
            this.enabled = enabled;
            this.range = Math.max(0, Math.min(0xFFFF, range));
            this.maxBitrate = Math.max(6000, Math.min(64000, maxBitrate));
        }
    }

    private volatile VoiceSettings voice = VoiceSettings.OFF;

    private final long tokenLifetimeNanos;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, HydraSession> sessions = new ConcurrentHashMap<>();
    /** Guards every session's emote, status and permission state, so relays and snapshots are consistent. */
    private final Object stateLock = new Object();
    /** Told of each channel once it is welcomed; runs on that channel's thread. */
    private volatile Consumer<HydraSession> attachListener;
    /** The id of the last PING sent ({@link #pingAll}). Guarded by the state lock. */
    private int nextPing;
    /** Whether a player nobody has named the viewers of yet is seen by everyone, or by nobody. */
    private volatile boolean seenByDefault = true;
    /** Told when a channel's pet name is to be checked; runs on that channel's thread. */
    private volatile Consumer<HydraSession> petNameChecker;

    private static final class Pending
    {
        final ChannelPlayer player;
        final long expiresNanos;

        Pending(ChannelPlayer player, long expiresNanos)
        {
            this.player = player;
            this.expiresNanos = expiresNanos;
        }
    }

    public ConnectionTracker(long tokenLifetime, TimeUnit unit)
    {
        this.tokenLifetimeNanos = unit.toNanos(tokenLifetime);
    }

    private static String key(ChannelPlayer player)
    {
        return player.getName().toLowerCase(Locale.ROOT);
    }

    /** A fresh token for `player`; any earlier one stops working. */
    public String issueToken(ChannelPlayer player)
    {
        forgetTokens(player.getName());
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder token = new StringBuilder(32);
        for (byte b : bytes) token.append(String.format("%02x", b & 0xFF));
        pending.put(token.toString(), new Pending(player, System.nanoTime() + tokenLifetimeNanos));
        return token.toString();
    }

    /** The player a token was issued to, if it is valid; the token is used up either way. */
    public ChannelPlayer claim(String token)
    {
        Pending entry = pending.remove(token);
        if (entry == null || System.nanoTime() - entry.expiresNanos > 0 || !entry.player.isOnline())
            return null;
        return entry.player;
    }

    private void forgetTokens(String name)
    {
        pending.values().removeIf(p -> p.player.getName().equalsIgnoreCase(name));
    }

    /** Drops expired tokens; called now and then so abandoned ones do not pile up. */
    public void sweep()
    {
        long now = System.nanoTime();
        pending.values().removeIf(p -> now - p.expiresNanos > 0 || !p.player.isOnline());
    }

    /** Who to tell when a channel has been welcomed, so its player's permissions can be sent. */
    public void setAttachListener(Consumer<HydraSession> listener)
    {
        attachListener = listener;
    }

    /**
     * Takes over a newly authenticated channel: welcomes it and shows it the other players' status
     * and the emotes already playing. A player's older channel is closed.
     */
    public void attach(HydraSession session)
    {
        session.start();
        HydraSession previous = sessions.put(key(session.getPlayer()), session);
        if (previous != null && previous != session)
        {
            stopEmote(previous);
            clearStatus(previous);
            previous.close();
        }
        session.send(ChannelProtocol.welcome());
        long now = System.nanoTime();
        synchronized (stateLock)
        {
            tellVoiceConfig(session);
            for (HydraSession other : sessions.values())
            {
                // Those this player cannot see, or is not yet known to see, are told of when
                // they are named ({@link #setSeenBy}).
                if (other == session || !sees(session, other)) continue;
                if (other.publicFlags != 0)
                    session.send(ChannelProtocol.playerStatus(other.getPlayer().getEntityId(), other.publicFlags,
                            other.publicPetName));
                HydraSession.ActiveEmote emote = other.activeEmote;
                if (emote == null) continue;
                session.send(ChannelProtocol.emotePlayed(other.getPlayer().getEntityId(),
                        elapsedMillis(emote, now), emote.id, emote.clip));
            }
        }
        Consumer<HydraSession> listener = attachListener;
        if (listener != null) listener.accept(session);
    }

    /** Forgets a channel that ended, telling the others its emote is over. */
    public void detach(HydraSession session)
    {
        sessions.remove(key(session.getPlayer()), session);
        stopEmote(session);
        clearStatus(session);
    }

    /** The player left the game: their tokens and channel go too. */
    public void untrack(String playerName)
    {
        forgetTokens(playerName);
        HydraSession session = sessions.remove(playerName.toLowerCase(Locale.ROOT));
        if (session != null)
        {
            stopEmote(session);
            clearStatus(session);
            session.close();
        }
    }

    public void closeAll()
    {
        pending.clear();
        for (Iterator<HydraSession> it = sessions.values().iterator(); it.hasNext(); )
        {
            HydraSession session = it.next();
            it.remove();
            session.close();
        }
    }

    /** The open channels, as they are now. */
    public List<HydraSession> sessions()
    {
        return new ArrayList<>(sessions.values());
    }

    /**
     * Sends `session` its player's permission nodes, unless they are the ones it was last sent.
     * The nodes are the whole list, already filtered by {@link OxidePermissions#filter}.
     */
    public void sendPermissions(HydraSession session, List<String> nodes)
    {
        synchronized (stateLock)
        {
            if (nodes.equals(session.permissions)) return;
            session.permissions = new ArrayList<>(nodes);
            // Under the lock, so two updates reach the client in the order they were decided.
            session.send(ChannelProtocol.permissions(nodes));
        }
    }

    /**
     * The players `viewer`'s client lists ({@link ChannelProtocol#PLAYER_LIST}), from now on: the
     * plugin names everyone online the viewer's player can see, themself among them, and names
     * them again whenever that may have changed. Each is listed with those of the flags the others
     * are told of them that say what they play with ({@link ChannelProtocol#LISTED_FLAGS}), so a
     * player whose channel ends is listed without them, and with the ping their channel measured
     * ({@link #pingAll}). The client is sent the list only when it is not the one it was last sent.
     */
    public void setPlayerList(HydraSession viewer, List<ChannelProtocol.Listed> players)
    {
        synchronized (stateLock)
        {
            int count = Math.min(players.size(), ChannelProtocol.MAX_LISTED_PLAYERS);
            List<ChannelProtocol.Listed> listed = new ArrayList<>(count);
            for (ChannelProtocol.Listed player : players.subList(0, count))
            {
                HydraSession session = sessions.get(player.name.toLowerCase(Locale.ROOT));
                if (session == null)
                    listed.add(player.with(0, ChannelProtocol.UNKNOWN_PING));
                else
                    listed.add(player.with(session.publicFlags & ChannelProtocol.LISTED_FLAGS, session.ping));
            }
            if (listed.equals(viewer.listedPlayers)) return;
            viewer.listedPlayers = listed;
            // Under the lock, so two lists reach the client in the order they were made.
            viewer.send(ChannelProtocol.playerList(listed));
        }
    }

    /**
     * Sends every client a PING, all at once, so that the pings in the player lists change
     * together. A client that has not answered the last one yet is sent another all the same: the
     * late answer no longer counts.
     */
    public void pingAll()
    {
        long now = System.nanoTime();
        synchronized (stateLock)
        {
            nextPing++;
            for (HydraSession session : sessions.values())
            {
                session.pingId = nextPing;
                session.pingSentNanos = now;
                session.send(ChannelProtocol.ping(nextPing));
            }
        }
    }

    /**
     * `session`'s client answered the PING `id`. Its ping takes the time since, as release
     * 1.6.4's NetServerHandler does a keep-alive's: a quarter of the new time and three quarters
     * of the old.
     */
    private void ponged(HydraSession session, int id)
    {
        long now = System.nanoTime();
        synchronized (stateLock)
        {
            if (id != session.pingId || session.pingSentNanos == 0) return;
            int took = (int) Math.min(ChannelProtocol.MAX_PING, TimeUnit.NANOSECONDS.toMillis(now - session.pingSentNanos));
            session.pingSentNanos = 0;
            session.ping = session.ping < 0 ? took : (session.ping * 3 + took) / 4;
        }
    }

    /** `name`'s ping as their channel measured it, for tests and /hydranet status. */
    public int pingOf(String name)
    {
        HydraSession session = sessions.get(name.toLowerCase(Locale.ROOT));
        if (session == null) return ChannelProtocol.UNKNOWN_PING;
        synchronized (stateLock)
        {
            return session.ping;
        }
    }

    public int sessionCount()
    {
        return sessions.size();
    }

    public boolean isConnected(String playerName)
    {
        HydraSession session = sessions.get(playerName.toLowerCase(Locale.ROOT));
        return session != null && !session.isClosed();
    }

    /** One frame from `session`'s client. Throws for a malformed frame, which ends the channel. */
    public void handle(HydraSession session, ChannelProtocol.Frame frame) throws IOException
    {
        DataInputStream body = frame.body();
        switch (frame.type)
        {
            case ChannelProtocol.EMOTE_PLAY:
            {
                String id = ChannelProtocol.readString(body, ChannelProtocol.MAX_EMOTE_ID);
                String clip = ChannelProtocol.readText(body, ChannelProtocol.MAX_CLIP);
                if (id.isEmpty() || clip.isEmpty()) throw new IOException("empty emote");
                playEmote(session, id, clip);
                break;
            }
            case ChannelProtocol.EMOTE_STOP:
                stopEmote(session);
                break;
            case ChannelProtocol.CLIENT_STATUS:
            {
                String client = ChannelProtocol.readString(body, ChannelProtocol.MAX_CLIENT_STRING);
                String version = ChannelProtocol.readString(body, ChannelProtocol.MAX_CLIENT_STRING);
                int flags = body.readInt();
                String petName = ChannelProtocol.readPetName(body);
                session.client = (client + " " + version).trim();
                boolean check;
                synchronized (stateLock)
                {
                    session.requestedFlags = flags;
                    session.oxide = ChannelProtocol.OXIDE_CLIENT.equalsIgnoreCase(client.trim());
                    // A pet that was put away is nowhere.
                    if ((flags & ChannelProtocol.PET_MASK) == 0) session.petState = null;
                    check = requestPetName(session, petName);
                    publishStatus(session);
                }
                Consumer<HydraSession> checker = petNameChecker;
                if (check && checker != null) checker.accept(session);
                break;
            }
            case ChannelProtocol.PET_STATE:
            {
                byte[] state = ChannelProtocol.readPetState(body);
                // Further from its owner than a pet goes: passed on to nobody.
                if (state != null) petMoved(session, state);
                break;
            }
            case ChannelProtocol.VOICE_STATE:
            {
                boolean listening = (body.readUnsignedByte() & ChannelProtocol.VOICE_LISTENING) != 0;
                synchronized (stateLock)
                {
                    session.voiceListening = listening;
                    publishStatus(session);
                }
                break;
            }
            case ChannelProtocol.PING:
                ponged(session, body.readInt());
                break;
            case ChannelProtocol.HELLO:
                throw new IOException("second HELLO");
            default:
                // A later client's message this server does not know: skipped.
                break;
        }
    }

    private void playEmote(HydraSession session, String id, String clip)
    {
        long now = System.nanoTime();
        synchronized (stateLock)
        {
            if (session.lastPlayNanos != 0 && now - session.lastPlayNanos < MIN_PLAY_INTERVAL_NANOS) return;
            session.lastPlayNanos = now;
            session.activeEmote = new HydraSession.ActiveEmote(id, clip, now);
            // Under the lock, as a status is: who sees the player may be changing meanwhile.
            byte[] frame = ChannelProtocol.emotePlayed(session.getPlayer().getEntityId(), 0, id, clip);
            for (HydraSession viewer : viewersOf(session)) viewer.send(frame);
        }
    }

    private void stopEmote(HydraSession session)
    {
        synchronized (stateLock)
        {
            if (session.activeEmote == null) return;
            session.activeEmote = null;
            byte[] frame = ChannelProtocol.emoteStopped(session.getPlayer().getEntityId());
            for (HydraSession viewer : viewersOf(session)) viewer.send(frame);
        }
    }

    /**
     * Whether a player nobody has named the viewers of ({@link #setSeenBy}) is seen by everyone.
     * It is so to begin with. The plugin turns it off, so that a player who is hidden as they join
     * is told of to nobody in the moment before it has named who sees them.
     */
    public void setSeenByDefault(boolean seen)
    {
        seenByDefault = seen;
    }

    /** Whether `viewer`'s player can see `owner`'s, and so is told of them. Holds the state lock. */
    private boolean sees(HydraSession viewer, HydraSession owner)
    {
        HydraSession[] seenBy = owner.seenBy;
        if (seenBy == null) return seenByDefault;
        for (HydraSession named : seenBy)
            if (named == viewer) return true;
        return false;
    }

    /** The open channels whose players can see `session`'s. Holds the state lock. */
    private List<HydraSession> viewersOf(HydraSession session)
    {
        List<HydraSession> viewers = new ArrayList<>(sessions.size());
        for (HydraSession other : sessions.values())
            if (other != session && sees(other, session)) viewers.add(other);
        return viewers;
    }

    /**
     * Who can see `session`'s player, from now on: the plugin names them (Bukkit's
     * {@code Player.canSee}) and names them again whenever that may have changed. Only they are
     * told of the player's status (the classic walk, the pet and its name), emotes and pet's place.
     *
     * One who can newly see the player is told what the others already know: the status, the emote
     * being played, and where the pet is if they are among those told that. One who no longer can
     * is told the player has no status and plays no emote, which is what a client knows of a player
     * it never heard of; it learns nothing from that it did not learn from the player vanishing.
     */
    public void setSeenBy(HydraSession session, Collection<HydraSession> viewers)
    {
        HydraSession[] named = viewers.toArray(HydraSession.NOBODY);
        synchronized (stateLock)
        {
            // The same as before, which is what it nearly always is.
            if (session.seenBy != null && Arrays.equals(session.seenBy, named)) return;
            List<HydraSession> before = viewersOf(session);
            session.seenBy = named;
            List<HydraSession> after = viewersOf(session);
            int entity = session.getPlayer().getEntityId();
            HydraSession.ActiveEmote emote = session.activeEmote;
            for (HydraSession viewer : after)
            {
                if (before.contains(viewer)) continue;
                if (session.publicFlags != 0)
                    viewer.send(ChannelProtocol.playerStatus(entity, session.publicFlags, session.publicPetName));
                if (emote != null)
                    viewer.send(ChannelProtocol.emotePlayed(entity, elapsedMillis(emote, System.nanoTime()), emote.id, emote.clip));
                for (HydraSession petViewer : session.petViewers)
                    if (petViewer == viewer) tellPetState(session, new HydraSession[] { viewer }, HydraSession.NOBODY);
            }
            for (HydraSession viewer : before)
            {
                if (after.contains(viewer)) continue;
                if (session.publicFlags != 0)
                {
                    viewer.dropLatest(entity);
                    viewer.send(ChannelProtocol.playerStatus(entity, 0, ""));
                }
                if (emote != null) viewer.send(ChannelProtocol.emoteStopped(entity));
            }
        }
    }

    /**
     * A client said where its pet is. The state is kept, and passed on at once to the players who
     * are told of this pet ({@link #setPetViewers}) if it is one the others are told of at all.
     * More than {@link #MAX_PET_STATES_PER_SECOND} a second are dropped.
     */
    private void petMoved(HydraSession session, byte[] state)
    {
        long now = System.nanoTime();
        synchronized (stateLock)
        {
            if (session.petStatesInWindow == 0 || now - session.petStateWindowNanos >= TimeUnit.SECONDS.toNanos(1))
            {
                session.petStateWindowNanos = now;
                session.petStatesInWindow = 0;
            }
            if (++session.petStatesInWindow > MAX_PET_STATES_PER_SECOND) return;
            session.petState = state;
            tellPetState(session, session.petViewers, HydraSession.NOBODY);
        }
    }

    /**
     * Tells each of `viewers` that is not among `told` where `session`'s pet is, if it has said so
     * and the pet is one others are told of. Holds the state lock.
     */
    private void tellPetState(HydraSession session, HydraSession[] viewers, HydraSession[] told)
    {
        if (session.petState == null || (session.publicFlags & ChannelProtocol.PET_MASK) == 0) return;
        int entity = session.getPlayer().getEntityId();
        byte[] frame = null;
        for (HydraSession viewer : viewers)
        {
            boolean knows = false;
            for (HydraSession other : told) knows |= other == viewer;
            // One the owner is hidden from is told nothing, whoever named them near.
            if (knows || !sees(viewer, session)) continue;
            if (frame == null) frame = ChannelProtocol.petStateOf(entity, session.petState);
            // Only the newest matters: a viewer that reads slowly skips the ones between.
            viewer.sendLatest(entity, frame);
        }
    }

    /**
     * Who is told where `session`'s player's pet is, from now on: the plugin names the players near
     * enough to draw it, and names them again whenever that may have changed. Of those, only the
     * ones who can see the owner ({@link #setSeenBy}) are told, so a player an owner is hidden from
     * (a vanished one) learns nothing of where the pet, and so the owner, is. One who is newly
     * among them is told where the pet is now. Nobody is told until this is called.
     */
    public void setPetViewers(HydraSession session, Collection<HydraSession> viewers)
    {
        List<HydraSession> others = new ArrayList<>(viewers);
        others.remove(session);
        HydraSession[] named = others.toArray(HydraSession.NOBODY);
        synchronized (stateLock)
        {
            HydraSession[] before = session.petViewers;
            if (Arrays.equals(before, named)) return;
            session.petViewers = named;
            tellPetState(session, named, before);
        }
    }

    /** Whether the others are told `session`'s player has a pet, so that there is one to place. */
    public boolean sharesPet(HydraSession session)
    {
        synchronized (stateLock)
        {
            return (session.publicFlags & ChannelProtocol.PET_MASK) != 0;
        }
    }

    /**
     * Which of the flags a client asks for its player's permissions allow others to be told
     * ({@link OxidePermissions#allowedFlags}): {@link ChannelProtocol#FLAG_CLASSIC_WALK} for a player
     * with {@link OxidePermissions#CLASSIC_WALK}, {@link ChannelProtocol#PET_FLAGS} for one with
     * {@link OxidePermissions#PETS}.
     * Nothing is allowed until this is called; taking a flag away tells the others at once.
     */
    public void setAllowedFlags(HydraSession session, int allowedFlags)
    {
        synchronized (stateLock)
        {
            session.allowedFlags = allowedFlags;
            publishStatus(session);
        }
    }

    /**
     * Who checks pet names, such as against the server's chat filter. It is told, on a channel's
     * thread, each time that channel's client gives a name that has not been checked, and answers by
     * calling {@link #checkPetName} when it can (the plugin does on the server thread). A name is
     * shown to nobody until it has been checked. Without a checker every name is let by.
     */
    public void setPetNameChecker(Consumer<HydraSession> checker)
    {
        petNameChecker = checker;
    }

    /**
     * Takes the pet name a client gave. True when it has to be checked and no check is waiting
     * already. Holds the state lock.
     */
    private boolean requestPetName(HydraSession session, String name)
    {
        if (name.equals(session.requestedPetName)) return false;
        session.requestedPetName = name;
        // No name needs no check, and neither does any name when nobody checks them.
        if (name.isEmpty() || petNameChecker == null)
        {
            session.approvedPetName = name;
            return false;
        }
        if (session.petNameCheckQueued) return false;
        session.petNameCheckQueued = true;
        return true;
    }

    /**
     * Checks the pet name `session`'s client gave, now: `allowed` says whether others may see it. A
     * name that is let by is shown with the pet from here on; one that is not is shown to nobody.
     * Call it again whenever the answer may have changed (the filter's rules, the player's standing).
     * `allowed` runs on the caller's thread, outside the tracker's lock.
     */
    public void checkPetName(HydraSession session, Predicate<String> allowed)
    {
        String name;
        synchronized (stateLock)
        {
            session.petNameCheckQueued = false;
            name = session.requestedPetName;
        }
        if (name.isEmpty()) return;
        boolean ok = allowed.test(name);
        synchronized (stateLock)
        {
            // The client gave another meanwhile: that one has a check of its own coming.
            if (!name.equals(session.requestedPetName)) return;
            session.approvedPetName = ok ? name : null;
            publishStatus(session);
        }
    }

    /**
     * Works out what the others are told about `session`'s player (the flags its client asked for
     * that its permissions allow, {@link ChannelProtocol#FLAG_OXIDE} for an Oxide client, and its
     * pet's name if that was let by) and tells those who can see
     * the player if that changed. Holds the state lock, so changes
     * reach each client in the order they were decided; sending never blocks.
     */
    private void publishStatus(HydraSession session)
    {
        synchronized (stateLock)
        {
            int flags = session.requestedFlags & session.allowedFlags & ChannelProtocol.PUBLIC_FLAGS;
            // Without a pet there is none to be young.
            if ((flags & ChannelProtocol.PET_MASK) == 0) flags &= ~ChannelProtocol.FLAG_PET_YOUNG;
            // The server's own word, whatever the client asked for: its player plays on Oxide.
            if (session.oxide) flags |= ChannelProtocol.FLAG_OXIDE;
            // Also the server's own: the player has voice chat on, on a server that has it.
            if (session.oxide && session.voiceListening && voice.enabled) flags |= ChannelProtocol.FLAG_VOICE;
            // A channel that was replaced or has ended no longer speaks for its player.
            if (sessions.get(key(session.getPlayer())) != session) flags = 0;
            // The name goes with the pet, once it has been checked and let by.
            String name = (flags & ChannelProtocol.PET_MASK) != 0
                    && session.requestedPetName.equals(session.approvedPetName) ? session.requestedPetName : "";
            if (session.publicFlags == flags && session.publicPetName.equals(name)) return;
            boolean petChanged = ((session.publicFlags ^ flags) & ChannelProtocol.PET_MASK) != 0;
            session.publicFlags = flags;
            session.publicPetName = name;
            int entity = session.getPlayer().getEntityId();
            byte[] frame = ChannelProtocol.playerStatus(entity, flags, name);
            for (HydraSession viewer : viewersOf(session))
            {
                // Where the pet before this one was is not where this one is: a state that still
                // waits to be written goes, and the next is written after this status.
                if (petChanged) viewer.dropLatest(entity);
                viewer.send(frame);
            }
            // A pet the others are now told of: where it is, if its client has said.
            if (petChanged) tellPetState(session, session.petViewers, HydraSession.NOBODY);
        }
    }

    /** The channel is gone: the others draw its player as any other again. */
    private void clearStatus(HydraSession session)
    {
        synchronized (stateLock)
        {
            session.requestedFlags = 0;
            session.oxide = false;
            session.voiceListening = false;
            session.voiceListeners = HydraSession.NOBODY;
            session.petState = null;
            session.requestedPetName = "";
            session.approvedPetName = "";
            publishStatus(session);
        }
    }

    /** Voice chat as the server has it now. */
    public VoiceSettings voiceSettings()
    {
        return voice;
    }

    /**
     * Sets voice chat up, and tells every client what it now is. With it off, nothing more is
     * passed on; a client is sent no VOICE_CONFIG at all while it has always been off.
     */
    public void setVoiceSettings(VoiceSettings settings)
    {
        synchronized (stateLock)
        {
            voice = settings;
            for (HydraSession session : sessions.values())
            {
                session.toldMaySpeak = null;
                tellVoiceConfig(session);
                publishStatus(session);
            }
        }
    }

    /**
     * Whether `session`'s player's voice is passed on: the plugin's word, from the config, the
     * player's permissions and the server's mutes. Nobody's is until this is called. The client
     * is told when it changes.
     */
    public void setMaySpeak(HydraSession session, boolean maySpeak)
    {
        synchronized (stateLock)
        {
            session.maySpeak = maySpeak;
            tellVoiceConfig(session);
        }
    }

    /** Sends `session` its VOICE_CONFIG if voice chat is on and it says something new. Holds the state lock. */
    private void tellVoiceConfig(HydraSession session)
    {
        VoiceSettings settings = voice;
        boolean maySpeak = settings.enabled && session.maySpeak;
        if (!settings.enabled && session.toldMaySpeak == null) return;
        if (session.toldMaySpeak != null && session.toldMaySpeak == maySpeak) return;
        session.toldMaySpeak = maySpeak;
        session.send(ChannelProtocol.voiceConfig(settings.enabled, maySpeak, settings.range, settings.maxBitrate));
    }

    /**
     * Who hears `session`'s player, from now on: the plugin names the players in the same world,
     * within the range and able to see them, and names them again whenever that may have changed.
     * Of those, only the ones with voice chat on are sent the voice. Nobody is until this is called.
     */
    public void setVoiceListeners(HydraSession session, Collection<HydraSession> listeners)
    {
        List<HydraSession> others = new ArrayList<>(listeners);
        others.remove(session);
        session.voiceListeners = others.toArray(HydraSession.NOBODY);
    }

    /** The players who hear `session`'s now; for tests and /hydranet status. */
    public List<HydraSession> voiceListeners(HydraSession session)
    {
        return Arrays.asList(session.voiceListeners);
    }

    /**
     * One frame of `session`'s player's voice, from its voice stream: passed on, at once and as it
     * came, to the ones who hear them and have voice chat on, if the server has voice chat, the
     * player may speak and has it on themselves. More than {@link #MAX_VOICE_FRAMES_PER_SECOND} a
     * second are dropped. Runs on the speaker's voice stream thread and never blocks.
     */
    public void relayVoice(HydraSession session, VoiceProtocol.Voice frame)
    {
        if (!voice.enabled || !session.maySpeak || !session.voiceListening || session.isClosed()) return;
        long now = System.nanoTime();
        if (session.voiceFramesInWindow == 0 || now - session.voiceWindowNanos >= TimeUnit.SECONDS.toNanos(1))
        {
            session.voiceWindowNanos = now;
            session.voiceFramesInWindow = 0;
        }
        if (++session.voiceFramesInWindow > MAX_VOICE_FRAMES_PER_SECOND) return;
        session.lastSpokeNanos = now;
        byte[] out = null;
        for (HydraSession listener : session.voiceListeners)
        {
            if (listener == session || !listener.voiceListening || listener.isClosed() || !listener.hasVoice()) continue;
            if (out == null)
                out = VoiceProtocol.frameOf(session.getPlayer().getEntityId(), frame.seq, frame.flags,
                        frame.payload, VoiceProtocol.OPUS_OFFSET, frame.opusLength());
            listener.sendVoice(out);
        }
    }

    private static int elapsedMillis(HydraSession.ActiveEmote emote, long now)
    {
        return (int) Math.min(Integer.MAX_VALUE, TimeUnit.NANOSECONDS.toMillis(now - emote.startedNanos));
    }
}
