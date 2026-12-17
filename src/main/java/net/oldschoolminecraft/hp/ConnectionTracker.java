package net.oldschoolminecraft.hp;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Ties channels to players, and hands what each player's client says to the relay it is for:
 *
 * <ul>
 * <li>{@link TokenIssuer}: the one-time tokens that match a channel to a logged-in player;</li>
 * <li>{@link Visibility}: who can see whom, and so is told of them at all;</li>
 * <li>{@link StatusRelay}: what the others are told of each player, and their permissions;</li>
 * <li>{@link PetRelay}: where each player's pet is, and whether its name may be shown;</li>
 * <li>{@link EmoteRelay}: the emotes players play;</li>
 * <li>{@link PlayerListRelay}: each client's player list and the pings in it;</li>
 * <li>{@link VoiceRelay}: voice chat.</li>
 * </ul>
 *
 * <b>Threads.</b> Each channel's frames are handled on its own connection thread, each voice stream
 * on its own, and the plugin calls in from the server thread and the scheduler's. One lock,
 * {@link #lock}, guards everything the relays keep of each player (each relay's {@code State}, which
 * only that relay can reach) and of the server: a relay takes it to read or change any of it, and
 * holds it while it sends, so that changes reach each client in the order they were decided.
 * Sending never blocks ({@link HydraSession#send}), so the lock is only ever held briefly. Outside
 * the lock: the channels and the tokens, which are in concurrent maps; the listener and checker the
 * plugin sets, which are volatile; and the voice path ({@link VoiceRelay}), which never waits.
 */
public final class ConnectionTracker
{
    /** Guards every relay's state; see the class's notes on threads. */
    final Object lock = new Object();

    /** The open channels, by their player's name in lower case. */
    private final Map<String, HydraSession> sessions = new ConcurrentHashMap<>();
    /** Told of each channel once it is welcomed; runs on that channel's thread. */
    private volatile Consumer<HydraSession> attachListener;

    private final TokenIssuer tokens;
    private final Visibility visibility = new Visibility(this);
    private final StatusRelay statuses = new StatusRelay(this);
    private final PetRelay pets = new PetRelay(this);
    private final EmoteRelay emotes = new EmoteRelay(this);
    private final PlayerListRelay playerLists = new PlayerListRelay(this);
    private final VoiceRelay voice = new VoiceRelay(this);

    public ConnectionTracker(long tokenLifetime, TimeUnit unit)
    {
        tokens = new TokenIssuer(tokenLifetime, unit);
    }

    public TokenIssuer tokens()
    {
        return tokens;
    }

    public Visibility visibility()
    {
        return visibility;
    }

    public StatusRelay statuses()
    {
        return statuses;
    }

    public PetRelay pets()
    {
        return pets;
    }

    public EmoteRelay emotes()
    {
        return emotes;
    }

    public PlayerListRelay playerLists()
    {
        return playerLists;
    }

    public VoiceRelay voice()
    {
        return voice;
    }

    private static String key(String playerName)
    {
        return playerName.toLowerCase(Locale.ROOT);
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
        HydraSession previous = sessions.put(key(session.getPlayer().getName()), session);
        if (previous != null && previous != session)
        {
            end(previous);
            previous.close();
        }
        session.send(ChannelProtocol.welcome());
        long now = System.nanoTime();
        synchronized (lock)
        {
            voice.tellConfig(session);
            for (HydraSession other : sessions.values())
            {
                // Those this player cannot see, or is not yet known to see, are told of when
                // they are named (Visibility#setSeenBy).
                if (other == session || !visibility.sees(session, other)) continue;
                statuses.tellAbout(other, session);
                emotes.tellAbout(other, session, now);
            }
        }
        Consumer<HydraSession> listener = attachListener;
        if (listener != null) listener.accept(session);
    }

    /** Forgets a channel that ended, telling the others its emote is over. */
    public void detach(HydraSession session)
    {
        sessions.remove(key(session.getPlayer().getName()), session);
        end(session);
    }

    /** The player left the game: their tokens and channel go too. */
    public void untrack(String playerName)
    {
        tokens.forget(playerName);
        HydraSession session = sessions.remove(key(playerName));
        if (session == null) return;
        end(session);
        session.close();
    }

    /** A channel no longer speaks for its player: the others are told it plays no emote and has no status. */
    private void end(HydraSession session)
    {
        emotes.stop(session);
        statuses.clear(session);
    }

    public void closeAll()
    {
        tokens.clear();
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

    /** The open channels, live: for the relays, under the lock. */
    Collection<HydraSession> liveSessions()
    {
        return sessions.values();
    }

    /** The channel of the player called `name` (any case), or null. */
    HydraSession session(String name)
    {
        return sessions.get(key(name));
    }

    /** Whether `session` is its player's channel: not replaced, not ended. */
    boolean isCurrent(HydraSession session)
    {
        return session(session.getPlayer().getName()) == session;
    }

    public int sessionCount()
    {
        return sessions.size();
    }

    public boolean isConnected(String playerName)
    {
        HydraSession session = session(playerName);
        return session != null && !session.isClosed();
    }

    /** One frame from `session`'s client. Throws for a malformed frame, which ends the channel. */
    public void handle(HydraSession session, ChannelProtocol.Frame frame) throws IOException
    {
        DataInputStream body = frame.body();
        switch (frame.type)
        {
            case ChannelProtocol.EMOTE_PLAY:
                emotes.onPlay(session, body);
                break;
            case ChannelProtocol.EMOTE_STOP:
                emotes.stop(session);
                break;
            case ChannelProtocol.CLIENT_STATUS:
                statuses.onClientStatus(session, body);
                break;
            case ChannelProtocol.PET_STATE:
                pets.onState(session, body);
                break;
            case ChannelProtocol.VOICE_STATE:
                voice.onState(session, body);
                break;
            case ChannelProtocol.PING:
                playerLists.onPong(session, body.readInt());
                break;
            case ChannelProtocol.HELLO:
                throw new IOException("second HELLO");
            default:
                // A later client's message this server does not know: skipped.
                break;
        }
    }

    /** One frame of `session`'s player's voice, from its voice stream ({@link VoiceRelay#relay}). */
    public void relayVoice(HydraSession session, VoiceProtocol.Voice frame)
    {
        voice.relay(session, frame);
    }
}
