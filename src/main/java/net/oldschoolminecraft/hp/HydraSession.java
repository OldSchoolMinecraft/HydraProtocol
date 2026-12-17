package net.oldschoolminecraft.hp;

import net.oldschoolminecraft.tcpmodem.SocketMultiplexer;
import net.oldschoolminecraft.tcpmodem.VirtualStream;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One player's open channel: the multiplexer, the stream the protocol runs on, and a writer thread
 * so that a slow client can never stall the thread that relays to it.
 */
public final class HydraSession
{
    /** Frames waiting for a client that stopped reading; past this it is dropped. */
    private static final int OUTBOX_LIMIT = 256;
    private static final byte[] SHUTDOWN = new byte[0];
    static final HydraSession[] NOBODY = new HydraSession[0];

    private final ChannelPlayer player;
    private final SocketMultiplexer multiplexer;
    private final VirtualStream stream;
    /** What waits to be written: a frame, or the key of one in `latest`. */
    private final LinkedBlockingQueue<Object> outbox = new LinkedBlockingQueue<>();
    /** Frames of which only the newest matters ({@link #sendLatest}), by their key. */
    private final ConcurrentHashMap<Integer, byte[]> latest = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Thread writer;

    /** The flags this client's CLIENT_STATUS asked for; guarded by the tracker. */
    int requestedFlags;
    /** The flags this player's permissions let others be told; none until they are checked. Guarded by the tracker. */
    int allowedFlags;
    /** What the others were last told: the requested flags that are allowed. Guarded by the tracker. */
    int publicFlags;
    /** The pet name this client's CLIENT_STATUS gave, cleaned; empty for none. Guarded by the tracker. */
    String requestedPetName = "";
    /** The pet name the chat filter last let by; null when the last one was blocked or none was checked. Guarded by the tracker. */
    String approvedPetName;
    /** The pet name the others were last told; empty for none. Guarded by the tracker. */
    String publicPetName = "";
    /** A check of the requested pet name is waiting for the server thread. Guarded by the tracker. */
    boolean petNameCheckQueued;
    /** The blocked pet name its player was last told of, so they are told once. Server thread only. */
    String warnedPetName;
    /** Where this client last said its pet is ({@link ChannelProtocol#readPetState}); null for nowhere. Guarded by the tracker. */
    byte[] petState;
    /**
     * The channels whose players can see this one, and so are told of this player's status and
     * emotes; null until they are named. Guarded by the tracker.
     */
    HydraSession[] seenBy;
    /** The channels that are told where this player's pet is. Guarded by the tracker. */
    HydraSession[] petViewers = NOBODY;
    /** When the second began in which this client's pet states are counted, and how many it has sent in it. Guarded by the tracker. */
    long petStateWindowNanos;
    int petStatesInWindow;
    /** This client's CLIENT_STATUS named it Oxide ({@link ChannelProtocol#OXIDE_CLIENT}). Guarded by the tracker. */
    boolean oxide;
    /** What the client said it is, for /hydranet status; null until its CLIENT_STATUS. */
    volatile String client;
    /** The permission nodes this client was last sent; null before the first. Guarded by the tracker. */
    List<String> permissions;
    /** The player list this client was last sent; null before the first. Guarded by the tracker. */
    List<ChannelProtocol.Listed> listedPlayers;
    /** The PING this client was last sent and when, 0 once answered. Guarded by the tracker. */
    int pingId;
    long pingSentNanos;
    /** How long this client takes to answer a PING, smoothed, in milliseconds; unknown before its first answer. Guarded by the tracker. */
    int ping = ChannelProtocol.UNKNOWN_PING;
    /** The emote this player is playing, guarded by the tracker. */
    ActiveEmote activeEmote;
    /** When this player last started an emote, for the rate limit; guarded by the tracker. */
    long lastPlayNanos;

    /** The client has voice chat on (its VOICE_STATE), so it is sent the voices near it. */
    volatile boolean voiceListening;
    /** This player's voice is passed on: the plugin's word, from the config, permissions and mutes. */
    volatile boolean maySpeak;
    /** What this client's VOICE_CONFIG last said it may do; null before the first. Guarded by the tracker. */
    Boolean toldMaySpeak;
    /** The channels near enough to hear this player, named by the plugin. */
    volatile HydraSession[] voiceListeners = NOBODY;
    /** When the second began in which this client's voice frames are counted, and how many it sent in it. Voice reader only. */
    long voiceWindowNanos;
    int voiceFramesInWindow;
    /** The voice frames this player was not sent because its connection fell behind. */
    final java.util.concurrent.atomic.AtomicLong voiceDropped = new java.util.concurrent.atomic.AtomicLong();
    /** When this player's voice was last passed on, for /hydranet status. */
    volatile long lastSpokeNanos;
    /** The voice stream's writer, once the client opened one. */
    private volatile VoiceOut voice;

    /** Frames of voices waiting for this client: about a third of a second of two voices. Older ones go first. */
    static final int VOICE_OUTBOX = 32;

    /** The voice stream and its writer, which never lets voices wait long behind one another. */
    private final class VoiceOut
    {
        final VirtualStream stream;
        final ArrayBlockingQueue<byte[]> outbox = new ArrayBlockingQueue<>(VOICE_OUTBOX);
        final Thread writer;
        volatile boolean closed;

        VoiceOut(VirtualStream stream)
        {
            this.stream = stream;
            this.writer = new Thread(this::writeLoop, "hydra-voice-writer-" + player.getName());
            this.writer.setDaemon(true);
        }

        void send(byte[] frame)
        {
            while (!outbox.offer(frame))
            {
                // Late voices are worse than lost ones: the oldest goes.
                if (outbox.poll() != null) voiceDropped.incrementAndGet();
            }
        }

        private void writeLoop()
        {
            OutputStream out = stream.getOutputStream();
            try
            {
                while (!closed)
                {
                    byte[] frame = outbox.take();
                    if (frame == SHUTDOWN) break;
                    out.write(frame);
                    if (outbox.isEmpty()) out.flush();
                }
            } catch (IOException | InterruptedException e) {
                // The stream went; the channel may go on without voice.
            }
            close();
        }

        void close()
        {
            if (closed) return;
            closed = true;
            outbox.clear();
            outbox.offer(SHUTDOWN);
            stream.close();
        }
    }

    static final class ActiveEmote
    {
        final String id;
        final String clip;
        final long startedNanos;

        ActiveEmote(String id, String clip, long startedNanos)
        {
            this.id = id;
            this.clip = clip;
            this.startedNanos = startedNanos;
        }
    }

    HydraSession(ChannelPlayer player, SocketMultiplexer multiplexer, VirtualStream stream)
    {
        this.player = player;
        this.multiplexer = multiplexer;
        this.stream = stream;
        this.writer = new Thread(this::writeLoop, "hydra-writer-" + player.getName());
        this.writer.setDaemon(true);
    }

    void start()
    {
        writer.start();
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

    public boolean isClosed()
    {
        return closed.get();
    }

    /** Queues a frame for the client. Never blocks; a client that falls far behind is dropped. */
    public void send(byte[] frame)
    {
        if (closed.get()) return;
        if (outbox.size() >= OUTBOX_LIMIT)
        {
            System.err.println("[HydraProtocol] " + player.getName() + " is not reading its channel; closing it");
            close();
            return;
        }
        outbox.add(frame);
    }

    /**
     * Queues a frame of which only the newest matters, such as where a pet is: one that is still
     * waiting under the same `key` is replaced, and is written when that one would have been. So a
     * client that reads slowly is sent fewer of them, and is never dropped for them.
     */
    public void sendLatest(int key, byte[] frame)
    {
        if (closed.get()) return;
        if (latest.put(key, frame) == null) outbox.add(key);
    }

    /** Forgets the frame waiting under `key`, so that one sent after this is written after what is queued now. */
    public void dropLatest(int key)
    {
        latest.remove(key);
    }

    /**
     * The client opened its voice stream ({@link VoiceProtocol}): voices are written to it from now
     * on. One it opened before is closed.
     */
    void attachVoice(VirtualStream voiceStream)
    {
        VoiceOut next = new VoiceOut(voiceStream);
        VoiceOut previous;
        synchronized (this)
        {
            if (closed.get())
            {
                voiceStream.close();
                return;
            }
            previous = voice;
            voice = next;
        }
        if (previous != null) previous.close();
        next.writer.start();
    }

    /** Whether the client has a voice stream open to be sent voices on. */
    public boolean hasVoice()
    {
        VoiceOut out = voice;
        return out != null && !out.closed;
    }

    /** Queues another player's voice frame; never blocks, and drops the oldest when behind. */
    public void sendVoice(byte[] frame)
    {
        VoiceOut out = voice;
        if (out != null && !out.closed && !closed.get()) out.send(frame);
    }

    private void writeLoop()
    {
        OutputStream out = stream.getOutputStream();
        try
        {
            while (true)
            {
                Object next = outbox.take();
                if (next == SHUTDOWN) break;
                byte[] frame = next instanceof Integer ? latest.remove(next) : (byte[]) next;
                // Dropped while it waited.
                if (frame == null) continue;
                out.write(frame);
                if (outbox.isEmpty()) out.flush();
            }
        } catch (IOException | InterruptedException e) {
            close();
        }
    }

    /**
     * Ends the channel. It never blocks: TCPModem's close waits up to a second for the peer, so that
     * runs on its own thread (this can be called from the server thread when a player quits).
     */
    public void close()
    {
        if (!closed.compareAndSet(false, true)) return;
        VoiceOut voiceOut;
        synchronized (this)
        {
            voiceOut = voice;
        }
        if (voiceOut != null) voiceOut.close();
        outbox.clear();
        latest.clear();
        outbox.add(SHUTDOWN);
        Thread closer = new Thread(() -> {
            try
            {
                writer.join(TimeUnit.SECONDS.toMillis(1));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            multiplexer.close();
        }, "hydra-close-" + player.getName());
        closer.setDaemon(true);
        closer.start();
    }
}
