package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.RelayProtocol;
import net.oldschoolminecraft.hp.util.RateLimit;

import java.net.SocketAddress;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * A player who hears and speaks by the voice relay ({@link RelayVoices}), as they have no Hydra
 * channel. Offered a code by the plugin, and there once a datagram brought it.
 */
public class RelayClient
{
    static final RelayClient[] NOBODY = new RelayClient[0];
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(RelayProtocol.TIMEOUT_SECONDS);
    /** A pause this long is one between bursts of speech. */
    private static final long PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long FRAME_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    /** How far a burst's numbers begin past the last one's: past what a client made up after its end. */
    private static final int PAUSE_FRAMES = 10;
    /** How many frames behind the clock a speaker may fall before the ones missing count as lost. */
    private static final int LATE_FRAMES = 3;

    public final UUID player;
    public final int entityId;
    final String code;

    /** Where their datagrams last came from, and when. */
    private volatile SocketAddress address;
    private volatile long lastPacketNanos;
    /** What {@link VoiceRelay.State} has of a channel's player. */
    volatile boolean maySpeak;
    volatile long lastSpokeNanos;
    volatile HydraSession[] listeners = HydraSession.NOBODY;
    volatile RelayClient[] relayListeners = NOBODY;
    volatile VoicePlace place;
    /** The network thread's alone, as the rest is. */
    final RateLimit rate = new RateLimit(VoiceRelay.MAX_FRAMES_PER_SECOND);
    private int seq;
    private long burstNanos;
    private int burstFrames;
    private long lastFrameNanos;

    RelayClient(UUID player, int entityId, String code)
    {
        this.player = player;
        this.entityId = entityId;
        this.code = code;
    }

    void heardFrom(SocketAddress from, long now)
    {
        lastPacketNanos = now;
        address = from;
    }

    /** Where they are sent voices, or null while they are not there. */
    SocketAddress address(long now)
    {
        return now - lastPacketNanos < TIMEOUT_NANOS ? address : null;
    }

    /** Whether their client has come to the relay, and is still there. */
    public boolean isConnected()
    {
        return address(System.nanoTime()) != null;
    }

    public boolean maySpeak()
    {
        return maySpeak;
    }

    public long lastSpokeNanos()
    {
        return lastSpokeNanos;
    }

    /**
     * The number of the frame that came at `now`. Theirs have none, and the clients of the Hydra
     * channel drop one that comes after its turn: so a pause, and a frame that seems to have been
     * lost, must leave a gap.
     */
    int number(long now)
    {
        if (lastFrameNanos == 0 || now - lastFrameNanos >= PAUSE_NANOS)
        {
            seq += PAUSE_FRAMES;
            burstNanos = now;
            burstFrames = 0;
        } else {
            seq++;
            burstFrames++;
            int behind = (int) ((now - burstNanos) / FRAME_NANOS) - burstFrames;
            if (behind >= LATE_FRAMES)
            {
                seq += behind;
                burstFrames += behind;
            }
        }
        lastFrameNanos = now;
        return seq & 0xFFFF;
    }
}
