package net.oldschoolminecraft.hp.net;

import net.oldschoolminecraft.hp.data.ChannelPlayer;
import net.oldschoolminecraft.hp.relay.ConnectionTracker;
import net.oldschoolminecraft.hp.relay.EmoteRelay;
import net.oldschoolminecraft.hp.relay.PetRelay;
import net.oldschoolminecraft.hp.relay.PlayerListRelay;
import net.oldschoolminecraft.hp.relay.StatusRelay;
import net.oldschoolminecraft.hp.relay.Visibility;
import net.oldschoolminecraft.hp.relay.VoiceRelay;
import net.oldschoolminecraft.hp.util.RateLimit;

import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One player's open channel: what waits to be sent to their client, and what each relay keeps of
 * them. It has no thread and no socket of its own; {@link NetServer} writes what is queued here
 * when the client's connection takes it, so a slow client can never stall whoever relays to it.
 *
 * A message is sent one of two ways, as its channel is registered ({@link Channels}):
 * {@link #send} for what must arrive, and {@link #sendRealtime} for what is worthless late.
 */
public class HydraSession
{
    /** Frames waiting for a client that stopped reading; past this, or {@link #OUTBOX_BYTES}, it is dropped. */
    private static final int OUTBOX_LIMIT = 1024;
    private static final long OUTBOX_BYTES = 16L << 20;
    /**
     * Realtime frames waiting for a client that is sent them over TCP: about a third of a second
     * of two voices. Past this the oldest goes.
     */
    static final int REALTIME_LIMIT = 32;
    public static final HydraSession[] NOBODY = new HydraSession[0];

    private final ChannelPlayer player;
    private final NetServer net;
    /** The client's TCP connection. */
    final Link link;
    /** The key the client's datagrams bring, and those it is sent; 0 without UDP. */
    final long datagramKey;

    /** Guards the three queues below. */
    private final Object queues = new Object();
    /** What waits to be written: a frame, or the key of one in `latest`. */
    private final ArrayDeque<Object> outbox = new ArrayDeque<>();
    /** Frames of which only the newest matters ({@link #sendLatest}), by their key. */
    private final HashMap<Integer, byte[]> latest = new HashMap<>();
    private long outboxBytes;
    /** Realtime frames that go over TCP, written before anything in the outbox. */
    private final ArrayDeque<byte[]> realtime = new ArrayDeque<>();

    private final AtomicBoolean closed = new AtomicBoolean();
    /** The network thread has been asked to see to this session ({@link NetServer#wake}). */
    final AtomicBoolean scheduled = new AtomicBoolean();

    /** Where the client's datagrams last came from, once one did. */
    private volatile SocketAddress datagramAddress;
    /** The client said datagrams reach it (its DATAGRAM_PATH). */
    private volatile boolean datagramPath;
    /** The client's DATAGRAM_PROBEs. The network thread's alone. */
    final RateLimit probes = new RateLimit(NetServer.MAX_PROBES_PER_SECOND);

    /** What each relay keeps of this player; see {@link ConnectionTracker} on who guards what. */
    public final Visibility.State visibility = new Visibility.State();
    public final StatusRelay.State status = new StatusRelay.State();
    public final PetRelay.State pet = new PetRelay.State();
    public final EmoteRelay.State emote = new EmoteRelay.State();
    public final PlayerListRelay.State list = new PlayerListRelay.State();
    public final VoiceRelay.State voice = new VoiceRelay.State();

    /** What the client said it is, for /hydranet status; null until its CLIENT_STATUS. */
    private volatile String client;
    /** The realtime frames this player was not sent because its connection fell behind. */
    private final AtomicLong realtimeDropped = new AtomicLong();

    HydraSession(ChannelPlayer player, NetServer net, Link link, long datagramKey)
    {
        this.player = player;
        this.net = net;
        this.link = link;
        this.datagramKey = datagramKey;
    }

    public ChannelPlayer getPlayer()
    {
        return player;
    }

    /** The client's name and version as it reported them, or null if it has not. */
    public String getClient()
    {
        return client;
    }

    public void setClient(String client)
    {
        this.client = client;
    }

    /** The realtime frames (voices) this player was not sent because its connection fell behind. */
    public long realtimeFramesDropped()
    {
        return realtimeDropped.get();
    }

    public boolean isClosed()
    {
        return closed.get();
    }

    /** Queues a frame for the client. Never blocks; a client that falls far behind is dropped. */
    public void send(byte[] frame)
    {
        if (closed.get()) return;
        synchronized (queues)
        {
            if (outbox.size() < OUTBOX_LIMIT && outboxBytes <= OUTBOX_BYTES)
            {
                outbox.add(frame);
                outboxBytes += frame.length;
                frame = null;
            }
        }
        if (frame != null)
        {
            System.err.println("[HydraProtocol] " + player.getName() + " is not reading its channel; closing it");
            close();
            return;
        }
        net.wake(this);
    }

    /**
     * Queues a frame of which only the newest matters, such as where a pet is: one that is still
     * waiting under the same `key` is replaced, and is written when that one would have been. So a
     * client that reads slowly is sent fewer of them, and is never dropped for them.
     */
    public void sendLatest(int key, byte[] frame)
    {
        if (closed.get()) return;
        synchronized (queues)
        {
            byte[] waiting = latest.put(key, frame);
            outboxBytes += frame.length;
            if (waiting == null) outbox.add(key);
            else outboxBytes -= waiting.length;
        }
        net.wake(this);
    }

    /** Forgets the frame waiting under `key`, so that one sent after this is written after what is queued now. */
    public void dropLatest(int key)
    {
        synchronized (queues)
        {
            byte[] waiting = latest.remove(key);
            if (waiting != null) outboxBytes -= waiting.length;
        }
    }

    /**
     * Sends a frame of a realtime channel: as a datagram if the client said datagrams reach it, and
     * otherwise over its TCP connection ahead of everything else that waits there. Never blocks
     * and never lets such frames pile up: what cannot go at once is lost, the oldest first.
     */
    public void sendRealtime(byte[] frame)
    {
        if (closed.get()) return;
        SocketAddress to = datagramPath ? datagramAddress : null;
        if (to != null)
        {
            if (!net.sendDatagram(datagramKey, frame, to)) realtimeDropped.incrementAndGet();
            return;
        }
        synchronized (queues)
        {
            if (realtime.size() >= REALTIME_LIMIT)
            {
                // Late voices are worse than lost ones: the oldest goes.
                realtime.poll();
                realtimeDropped.incrementAndGet();
            }
            realtime.add(frame);
        }
        net.wake(this);
    }

    /** Whether the client is sent realtime frames as datagrams (true) or over TCP. */
    public boolean usesDatagrams()
    {
        return datagramPath && datagramAddress != null;
    }

    /** A good datagram came from `from`: that is where the client's are sent. */
    void setDatagramAddress(SocketAddress from)
    {
        if (!from.equals(datagramAddress)) datagramAddress = from;
    }

    /** The client's DATAGRAM_PATH: whether the server's datagrams reach it. */
    void setDatagramPath(boolean reached)
    {
        datagramPath = reached;
    }

    /** The next frame to write to the client's connection, or null. The network thread's. */
    byte[] nextFrame()
    {
        synchronized (queues)
        {
            byte[] urgent = realtime.poll();
            if (urgent != null) return urgent;
            for (Object next; (next = outbox.poll()) != null; )
            {
                byte[] frame = next instanceof Integer ? latest.remove(next) : (byte[]) next;
                // Dropped while it waited.
                if (frame == null) continue;
                outboxBytes -= frame.length;
                return frame;
            }
            return null;
        }
    }

    /** Ends the channel: its connection closes at once. Never blocks, and any thread may call. */
    public void close()
    {
        if (!closed.compareAndSet(false, true)) return;
        synchronized (queues)
        {
            outbox.clear();
            latest.clear();
            realtime.clear();
            outboxBytes = 0;
        }
        net.forget(this);
    }
}
