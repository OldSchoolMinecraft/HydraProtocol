package net.oldschoolminecraft.hp.net;

import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;

import java.io.IOException;

/**
 * The channels clients may speak on. A channel is one message type (the {@code u8 type} every
 * message starts with, see {@link Wire}), registered with how its messages must travel and who is
 * handed them:
 *
 * <pre>
 *   channels.register(ChannelProtocol.EMOTE_STOP, Delivery.RELIABLE, 0, (session, message) -&gt; ...);
 *   channels.register(ChannelProtocol.VOICE, Delivery.REALTIME, VoiceProtocol.MAX_PAYLOAD, ...);
 * </pre>
 *
 * That is all a feature says of the network. Which transport carries a message is the network
 * layer's business ({@link NetServer}): a {@link Delivery#RELIABLE} channel's messages come over the
 * session's TCP connection, a {@link Delivery#REALTIME} channel's as UDP datagrams where the client
 * proved it can be reached by them, and over the TCP connection where it cannot. The handler is
 * given the same message either way. What a session is sent goes the same two ways:
 * {@link HydraSession#send} and {@link HydraSession#sendRealtime}.
 *
 * A message on a channel nobody registered is skipped, so a later client can say things this server
 * does not know. Handlers run on the network thread and must not block; one that throws ends a
 * session whose message came reliably, and only loses a message that came as a datagram.
 *
 * Thread-safe: channels may be registered and removed while the server runs.
 */
public class Channels
{
    /** How a channel's messages must travel. */
    public enum Delivery
    {
        /** Every message arrives, in the order sent: TCP. */
        RELIABLE,
        /**
         * A message arrives at once or not at all, and never waits behind an older one: UDP, or TCP
         * for a client that datagrams do not reach. For what is worthless late, such as voice.
         */
        REALTIME
    }

    /** Takes a channel's messages, on the network thread. */
    public interface Handler
    {
        void handle(HydraSession session, Wire.Frame message) throws IOException;
    }

    /**
     * The largest payload a realtime channel may carry: with the datagram's header it stays under
     * every network's packet size, so that it is never sent in fragments.
     */
    public static final int MAX_REALTIME_PAYLOAD = 1100;

    /** One registered channel. */
    static final class Channel
    {
        final int id;
        final Delivery delivery;
        /** The largest payload accepted; a larger message is the client's mistake. */
        final int maxPayload;
        final Handler handler;

        Channel(int id, Delivery delivery, int maxPayload, Handler handler)
        {
            this.id = id;
            this.delivery = delivery;
            this.maxPayload = maxPayload;
            this.handler = handler;
        }
    }

    /** By id. Replaced whole on a change, so the network thread reads it without a lock. */
    private volatile Channel[] table = new Channel[256];

    /**
     * Opens channel `id`: its messages, of at most `maxPayload` bytes after the type, are handed to
     * `handler`. An id can be registered once.
     */
    public synchronized void register(int id, Delivery delivery, int maxPayload, Handler handler)
    {
        if (id < 0 || id > 0xFF) throw new IllegalArgumentException("channel " + id + " is not a byte");
        if (ChannelProtocol.isTransportMessage(id))
            throw new IllegalArgumentException("channel " + id + " is the transport's own");
        if (maxPayload < 0 || maxPayload > ChannelProtocol.MAX_FRAME - 1)
            throw new IllegalArgumentException("channel " + id + " cannot carry " + maxPayload + " bytes");
        if (delivery == Delivery.REALTIME && maxPayload > MAX_REALTIME_PAYLOAD)
            throw new IllegalArgumentException("realtime channel " + id + " cannot carry " + maxPayload + " bytes");
        if (table[id] != null) throw new IllegalStateException("channel " + id + " is already registered");
        Channel[] next = table.clone();
        next[id] = new Channel(id, delivery, maxPayload, handler);
        table = next;
    }

    /** Closes channel `id`: its messages are skipped from now on. */
    public synchronized void unregister(int id)
    {
        Channel[] next = table.clone();
        next[id & 0xFF] = null;
        table = next;
    }

    /** The channel registered as `id`, or null. */
    Channel get(int id)
    {
        return table[id & 0xFF];
    }
}
