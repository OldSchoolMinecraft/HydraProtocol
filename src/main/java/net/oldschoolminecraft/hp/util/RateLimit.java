package net.oldschoolminecraft.hp.util;

import java.util.concurrent.TimeUnit;

/**
 * Counts one sender's messages in windows of a second, and refuses those past a limit until the
 * next window begins. Not thread-safe: each belongs to whoever guards the state it is part of.
 */
public class RateLimit
{
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final int perSecond;
    private long windowStartNanos;
    private int countInWindow;

    public RateLimit(int perSecond)
    {
        this.perSecond = perSecond;
    }

    /** Counts a message that came at `now` and says whether it is within the limit. */
    public boolean allow(long now)
    {
        if (countInWindow == 0 || now - windowStartNanos >= WINDOW_NANOS)
        {
            windowStartNanos = now;
            countInWindow = 0;
        }
        return ++countInWindow <= perSecond;
    }
}
