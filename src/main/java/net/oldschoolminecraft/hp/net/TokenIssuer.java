package net.oldschoolminecraft.hp.net;

import net.oldschoolminecraft.hp.data.ChannelPlayer;

import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The one-time tokens that match an incoming channel to a logged-in player. A player who joins with
 * the Hydra login marker is given one in Packet252EstablishConnection, and the client presents it in
 * the channel's HELLO. Tokens expire, are single-use, and a newer one replaces an older one.
 *
 * Thread-safe without the tracker's lock: the tokens are in a concurrent map.
 */
public class TokenIssuer
{
    private static final SecureRandom RANDOM = new SecureRandom();

    private final long lifetimeNanos;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    private static final class Pending
    {
        final ChannelPlayer player;
        final long expiresNanos;

        Pending(ChannelPlayer player, long expiresNanos)
        {
            this.player = player;
            this.expiresNanos = expiresNanos;
        }

        boolean isStale(long now)
        {
            return now - expiresNanos > 0 || !player.isOnline();
        }
    }

    public TokenIssuer(long lifetime, TimeUnit unit)
    {
        this.lifetimeNanos = unit.toNanos(lifetime);
    }

    /** A fresh token for `player`; any earlier one stops working. */
    public String issue(ChannelPlayer player)
    {
        forget(player.getName());
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder token = new StringBuilder(32);
        for (byte b : bytes) token.append(String.format("%02x", b & 0xFF));
        pending.put(token.toString(), new Pending(player, System.nanoTime() + lifetimeNanos));
        return token.toString();
    }

    /** The player a token was issued to, if it is valid; the token is used up either way. */
    public ChannelPlayer claim(String token)
    {
        Pending entry = pending.remove(token);
        return entry == null || entry.isStale(System.nanoTime()) ? null : entry.player;
    }

    /** Drops `name`'s tokens, any case. */
    public void forget(String name)
    {
        pending.values().removeIf(p -> p.player.getName().equalsIgnoreCase(name));
    }

    /** Drops expired tokens; called now and then so abandoned ones do not pile up. */
    public void sweep()
    {
        long now = System.nanoTime();
        pending.values().removeIf(p -> p.isStale(now));
    }

    public void clear()
    {
        pending.clear();
    }
}
