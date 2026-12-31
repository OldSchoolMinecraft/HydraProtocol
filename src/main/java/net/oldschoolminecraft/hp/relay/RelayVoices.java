package net.oldschoolminecraft.hp.relay;

import net.oldschoolminecraft.hp.net.HydraSession;
import net.oldschoolminecraft.hp.protocol.RelayProtocol;
import net.oldschoolminecraft.hp.protocol.VoiceProtocol;

import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Voice chat for players whose client speaks the Evolutions relay's protocol ({@link RelayProtocol})
 * and has no Hydra channel, such as Beta Evolutions. It shares the channel's UDP port and
 * {@link VoiceRelay}'s rules, and the two pass voices to each other, so everyone hears everyone:
 * within the server's range, whoever can see them, while they may speak.
 *
 * As there, voices are relayed on the network thread and never wait: what that path reads is
 * volatile or in a concurrent map.
 */
public class RelayVoices
{
    /** Sends datagrams from the channel's UDP port. */
    public interface Outlet
    {
        void send(ByteBuffer datagram, SocketAddress to);
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final VoiceRelay voices;
    private final Map<UUID, RelayClient> clients = new ConcurrentHashMap<>();
    private volatile Outlet outlet;

    RelayVoices(VoiceRelay voices)
    {
        this.voices = voices;
    }

    /** Set while there is a UDP port, null after. */
    public void setOutlet(Outlet outlet)
    {
        this.outlet = outlet;
    }

    /** Whether there is voice chat, and a UDP port to have it by. */
    public boolean isAvailable()
    {
        return outlet != null && voices.settings().enabled;
    }

    /** Lets a player's client in by the code this returns, a new one each time; an older one ends. */
    public RelayClient admit(UUID player, int entityId)
    {
        StringBuilder code = new StringBuilder();
        byte[] random = new byte[16];
        RANDOM.nextBytes(random);
        for (byte b : random) code.append(String.format("%02x", b & 0xFF));
        RelayClient client = new RelayClient(player, entityId, code.toString());
        clients.put(player, client);
        return client;
    }

    /** What the client is to bring in each datagram. A secret between it and the server. */
    public static String codeOf(RelayClient client)
    {
        return client.code;
    }

    public void remove(UUID player)
    {
        clients.remove(player);
    }

    /** The client let in for `player`, or null. */
    public RelayClient get(UUID player)
    {
        return clients.get(player);
    }

    /** As {@link VoiceRelay#setMaySpeak} for a channel's player. */
    public void setMaySpeak(RelayClient client, boolean maySpeak)
    {
        client.maySpeak = maySpeak;
    }

    /** Where `client`'s player is, and who hears them, as {@link VoiceRelay#setListeners}. */
    public void setListeners(RelayClient client, VoicePlace place, Collection<HydraSession> listeners, Collection<RelayClient> relayListeners)
    {
        client.place = place;
        client.listeners = listeners.toArray(HydraSession.NOBODY);
        client.relayListeners = withoutSelf(relayListeners, client);
    }

    /** The same for the part of a channel's player that is this class's. */
    public void setListeners(HydraSession session, VoicePlace place, Collection<RelayClient> relayListeners)
    {
        session.voice.place = place;
        session.voice.relayListeners = relayListeners.toArray(RelayClient.NOBODY);
    }

    private static RelayClient[] withoutSelf(Collection<RelayClient> listeners, RelayClient client)
    {
        List<RelayClient> others = new ArrayList<>(listeners);
        others.remove(client);
        return others.toArray(RelayClient.NOBODY);
    }

    /** A datagram that is no channel's: dropped without a word unless it brings a client's code. */
    public void receive(SocketAddress from, ByteBuffer datagram)
    {
        RelayProtocol.Packet packet = RelayProtocol.read(datagram);
        if (packet == null || !voices.settings().enabled) return;
        RelayClient client = clients.get(packet.player);
        if (client == null || !MessageDigest.isEqual(client.code.getBytes(StandardCharsets.UTF_8), packet.code.getBytes(StandardCharsets.UTF_8))) return;
        long now = System.nanoTime();
        client.heardFrom(from, now);
        if (packet.opus == null || !client.maySpeak || !client.rate.allow(now)) return;

        client.lastSpokeNanos = now;
        int seq = client.number(now);
        byte[] out = null;
        for (HydraSession listener : client.listeners)
        {
            if (!voices.isListening(listener) || listener.isClosed()) continue;
            if (out == null) out = VoiceProtocol.frameOf(client.entityId, seq, 0, packet.opus, 0, packet.opus.length);
            listener.sendRealtime(out);
        }
        pass(client.place, client.relayListeners, packet.opus, 0, packet.opus.length, now);
    }

    /** Sends a voice from `speaker` to the relay's `listeners`. */
    void pass(VoicePlace speaker, RelayClient[] listeners, byte[] opus, int offset, int length, long now)
    {
        Outlet outlet = this.outlet;
        if (speaker == null || outlet == null) return;
        int range = voices.settings().range;
        for (RelayClient listener : listeners)
        {
            SocketAddress to = listener.address(now);
            VoicePlace ear = listener.place;
            if (to == null || ear == null) continue;
            double[] at = placeFor(speaker, ear, range);
            outlet.send(RelayProtocol.voiceOf(speaker.player, at[0], at[1], at[2], opus, offset, length), to);
        }
    }

    /**
     * Where a listener is told a speaker is: the way they are, but as far as makes the voice as loud
     * as it is here. Their client fades every voice evenly over {@link RelayProtocol#RANGE} blocks,
     * whatever this server's range is.
     */
    static double[] placeFor(VoicePlace speaker, VoicePlace ear, int range)
    {
        double x = speaker.x - ear.x, y = speaker.y - ear.y, z = speaker.z - ear.z;
        double distance = Math.sqrt(x * x + y * y + z * z);
        double told = (1 - loudness(distance, range)) * RelayProtocol.RANGE;
        double scale = distance == 0 ? 0 : told / distance;
        return new double[] { ear.x + x * scale, ear.y + y * scale, ear.z + z * scale };
    }

    /** How loud an Oxide client plays a voice (`distance_gain` in its audio/voice.rs), 0 to 1. */
    static double loudness(double distance, int range)
    {
        if (range == 0) return 1;
        double near = range * 0.15;
        if (distance <= near) return 1;
        return Math.pow(Math.max(0, (range - distance) / (range - near)), 1.5);
    }
}
