package net.oldschoolminecraft.hp;

import net.oldschoolminecraft.tcpmodem.VirtualStream;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A client's voice stream and the thread that writes the voices it hears to it. It never lets
 * voices wait long behind one another: past {@link #OUTBOX} frames the oldest goes.
 */
final class VoiceWriter
{
    /** Frames of voices waiting for this client: about a third of a second of two voices. */
    static final int OUTBOX = 32;
    private static final byte[] SHUTDOWN = new byte[0];

    private final VirtualStream stream;
    private final ArrayBlockingQueue<byte[]> outbox = new ArrayBlockingQueue<>(OUTBOX);
    private final Thread writer;
    /** Counts the frames that went unwritten because the client fell behind. */
    private final AtomicLong dropped;
    private volatile boolean closed;

    VoiceWriter(VirtualStream stream, String playerName, AtomicLong dropped)
    {
        this.stream = stream;
        this.dropped = dropped;
        this.writer = new Thread(this::writeLoop, "hydra-voice-writer-" + playerName);
        this.writer.setDaemon(true);
    }

    void start()
    {
        writer.start();
    }

    boolean isClosed()
    {
        return closed;
    }

    /** Queues a frame; never blocks. */
    void send(byte[] frame)
    {
        while (!outbox.offer(frame))
        {
            // Late voices are worse than lost ones: the oldest goes.
            if (outbox.poll() != null) dropped.incrementAndGet();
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
