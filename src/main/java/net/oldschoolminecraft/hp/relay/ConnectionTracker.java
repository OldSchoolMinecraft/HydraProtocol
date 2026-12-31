package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.Channels;
import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.net.NetServer;
import net.oldschoolminecraft.hp.net.TokenIssuer;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.VoiceProtocol;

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
 * <li>{@link VoiceRelay}: voice chat;</li>
 * <li>{@link RelayVoices}: voice chat with players who have no channel.</li>
 * </ul>
 *
 * What clients say reaches the relays through {@link Channels}: each message type is registered
 * here with how it must travel and the relay it is for ({@link #registerChannels}).
 *
 * <b>Threads.</b> Every client's messages are handled on the one network thread ({@link NetServer}),
 * and the plugin calls in from the server thread and the scheduler's. One lock,
 * {@link #lock}, guards everything the relays keep of each player (each relay's {@code State}, which
 * only that relay can reach) and of the server: a relay takes it to read or change any of it, and
 * holds it while it sends, so that changes reach each client in the order they were decided.
 * Sending never blocks ({@link HydraSession#send}), so the lock is only ever held briefly. Outside
 * the lock: the channels and the tokens, which are in concurrent maps; the listener and checker the
 * plugin sets, which are volatile; and the voice path ({@link VoiceRelay}), which never waits.
 */
public class ConnectionTracker
{
    /** Guards every relay's state; see the class's notes on threads. */
    final Object lock = new Object();

    /** The open channels, by their player's name in lower case. */
    private final Map<String, HydraSession> sessions = new ConcurrentHashMap<>();
    /** Told of each channel once it is welcomed; runs on the network thread. */
    private volatile Consumer<HydraSession> attachListener;

    private final Channels channels = new Channels();
    private final TokenIssuer tokens;
    private final Visibility visibility = new Visibility(this);
    private final StatusRelay statuses = new StatusRelay(this);
    private final PetRelay pets = new PetRelay(this);
    private final EmoteRelay emotes = new EmoteRelay(this);
    private final PlayerListRelay playerLists = new PlayerListRelay(this);
    private final VoiceRelay voice = new VoiceRelay(this);
    private final RelayVoices relayVoices = new RelayVoices(voice);

    /** The most bytes of a message that holds a few numbers and short strings; a later client's may have grown. */
    private static final int SMALL_MESSAGE = 1024;

    public ConnectionTracker(long tokenLifetime, TimeUnit unit)
    {
        tokens = new TokenIssuer(tokenLifetime, unit);
        registerChannels();
    }

    /**
     * What clients may say, how each message travels, the most bytes it may have, and the relay it
     * goes to. A malformed message throws there, which ends a channel it came reliably on.
     */
    private void registerChannels()
    {
        Channels.Delivery reliable = Channels.Delivery.RELIABLE;
        channels.register(ChannelProtocol.EMOTE_PLAY, reliable, ChannelProtocol.MAX_FRAME - 1,
                (session, message) -> emotes.onPlay(session, message.body()));
        channels.register(ChannelProtocol.EMOTE_STOP, reliable, SMALL_MESSAGE, (session, message) -> emotes.stop(session));
        channels.register(ChannelProtocol.CLIENT_STATUS, reliable, SMALL_MESSAGE,
                (session, message) -> statuses.onClientStatus(session, message.body()));
        channels.register(ChannelProtocol.PET_STATE, reliable, SMALL_MESSAGE,
                (session, message) -> pets.onState(session, message.body()));
        channels.register(ChannelProtocol.VOICE_STATE, reliable, SMALL_MESSAGE,
                (session, message) -> voice.onState(session, message.body()));
        channels.register(ChannelProtocol.PING, reliable, SMALL_MESSAGE,
                (session, message) -> playerLists.onPong(session, message.body().readInt()));
        channels.register(ChannelProtocol.VOICE, Channels.Delivery.REALTIME, VoiceProtocol.MAX_PAYLOAD, voice::onVoice);
    }

    /** The channels clients may speak on; a feature of its own registers its messages here. */
    public Channels channels()
    {
        return channels;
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

    public RelayVoices relayVoices()
    {
        return relayVoices;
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
    public HydraSession session(String name)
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
}
