package net.oldschoolminecraft.hp;

import net.oldschoolminecraft.tcpmodem.SocketMultiplexer;
import net.oldschoolminecraft.tcpmodem.VirtualStream;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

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

    /** What each relay keeps of this player; see {@link ConnectionTracker} on who guards what. */
    final Visibility.State visibility = new Visibility.State();
    final StatusRelay.State status = new StatusRelay.State();
    final PetRelay.State pet = new PetRelay.State();
    final EmoteRelay.State emote = new EmoteRelay.State();
    final PlayerListRelay.State list = new PlayerListRelay.State();
    final VoiceRelay.State voice = new VoiceRelay.State();

    /** What the client said it is, for /hydranet status; null until its CLIENT_STATUS. */
    private volatile String client;
    /** The voice frames this player was not sent because its connection fell behind. */
    private final AtomicLong voiceDropped = new AtomicLong();
    /** The voice stream's writer, once the client opened one. */
    private volatile VoiceOut voiceOut;

    /** Frames of voices waiting for this client: about a third of a second of two voices. Older ones go first. */
    static final int VOICE_OUTBOX = 32;

    /** The voice stream and its writer, which never lets voices wait long behind one another. */
    private final class VoiceOut
    {
        final VirtualStream stream;
        final ArrayBlockingQueue<byte[]> outbox = new ArrayBlockingQueue<>(VOICE_OUTBOX);
        final Thread writer;
        private volatile boolean closed;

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

    void setClient(String client)
    {
        this.client = client;
    }

    /** The voice frames this player was not sent because its connection fell behind. */
    public long voiceFramesDropped()
    {
        return voiceDropped.get();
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
            previous = voiceOut;
            voiceOut = next;
        }
        if (previous != null) previous.close();
        next.writer.start();
    }

    /** Whether the client has a voice stream open to be sent voices on. */
    public boolean hasVoice()
    {
        VoiceOut out = voiceOut;
        return out != null && !out.closed;
    }

    /** Queues another player's voice frame; never blocks, and drops the oldest when behind. */
    public void sendVoice(byte[] frame)
    {
        VoiceOut out = voiceOut;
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
            voiceOut = this.voiceOut;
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
