package net.oldschoolminecraft.hp;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Voice chat: what each client is told of it (VOICE_CONFIG), whether it has it on (VOICE_STATE), and
 * passing each player's voice to the ones who hear them ({@link VoiceProtocol}).
 *
 * Voices are relayed on each speaker's voice stream thread without the tracker's lock, so a voice
 * never waits behind anything else: what that path reads is volatile, and a speaker's rate limit is
 * their voice thread's alone.
 */
public final class VoiceRelay
{
    /**
     * The most voice frames passed on from one player in a second. A client sends fifty; the rest
     * is room for a burst after its connection stalled.
     */
    static final int MAX_FRAMES_PER_SECOND = 75;

    /** One player's voice chat. */
    static final class State
    {
        /** The client has voice chat on (its VOICE_STATE), so it is sent the voices near it. */
        private volatile boolean listening;
        /** This player's voice is passed on: the plugin's word, from the config, permissions and mutes. */
        private volatile boolean maySpeak;
        /** The channels near enough to hear this player, named by the plugin. */
        private volatile HydraSession[] listeners = HydraSession.NOBODY;
        /** When this player's voice was last passed on, for /hydranet status. */
        private volatile long lastSpokeNanos;
        /** What this client's VOICE_CONFIG last said it may do; null before the first. Guarded by the tracker's lock. */
        private Boolean toldMaySpeak;
        /** This player's voice frames. The voice stream thread's alone. */
        private final RateLimit rate = new RateLimit(MAX_FRAMES_PER_SECOND);
    }

    private final ConnectionTracker tracker;
    private volatile VoiceSettings settings = VoiceSettings.OFF;

    VoiceRelay(ConnectionTracker tracker)
    {
        this.tracker = tracker;
    }

    /** Voice chat as the server has it now. */
    public VoiceSettings settings()
    {
        return settings;
    }

    /**
     * Sets voice chat up, and tells every client what it now is: one that was told voice chat is on
     * is told it is off. With it off, nothing more is passed on; a client is sent no VOICE_CONFIG at
     * all while it has always been off.
     */
    public void setSettings(VoiceSettings settings)
    {
        synchronized (tracker.lock)
        {
            this.settings = settings;
            for (HydraSession session : tracker.liveSessions())
            {
                // The range or bitrate may be what changed: told again even if it may still speak.
                tellConfig(session, true);
                tracker.statuses().publish(session);
            }
        }
    }

    /**
     * Whether `session`'s player's voice is passed on: the plugin's word, from the config, the
     * player's permissions and the server's mutes. Nobody's is until this is called. The client
     * is told when it changes.
     */
    public void setMaySpeak(HydraSession session, boolean maySpeak)
    {
        synchronized (tracker.lock)
        {
            session.voice.maySpeak = maySpeak;
            tellConfig(session);
        }
    }

    /** Sends `session` its VOICE_CONFIG if it says something new. Holds the lock. */
    void tellConfig(HydraSession session)
    {
        tellConfig(session, false);
    }

    /**
     * Sends `session` its VOICE_CONFIG, if voice chat is on or the client was told it was, and if
     * the client may now do other than it was told or `always`. Holds the lock.
     */
    private void tellConfig(HydraSession session, boolean always)
    {
        VoiceSettings settings = this.settings;
        State voice = session.voice;
        boolean maySpeak = settings.enabled && voice.maySpeak;
        if (!settings.enabled && voice.toldMaySpeak == null) return;
        if (!always && voice.toldMaySpeak != null && voice.toldMaySpeak == maySpeak) return;
        voice.toldMaySpeak = maySpeak;
        session.send(ChannelProtocol.voiceConfig(settings.enabled, maySpeak, settings.range, settings.maxBitrate));
    }

    /** A client's VOICE_STATE: whether it has voice chat on, which the others' status shows. */
    void onState(HydraSession session, DataInputStream body) throws IOException
    {
        boolean listening = (body.readUnsignedByte() & ChannelProtocol.VOICE_LISTENING) != 0;
        synchronized (tracker.lock)
        {
            session.voice.listening = listening;
            tracker.statuses().publish(session);
        }
    }

    /** Whether `session`'s player has voice chat on, on a server that has it. */
    boolean isOn(HydraSession session)
    {
        return session.voice.listening && settings.enabled;
    }

    /** Whether `session`'s client has voice chat on, whether or not the server has it. */
    public boolean isListening(HydraSession session)
    {
        return session.voice.listening;
    }

    /** Whether `session`'s player's voice is passed on ({@link #setMaySpeak}). */
    public boolean maySpeak(HydraSession session)
    {
        return session.voice.maySpeak;
    }

    /** When `session`'s player's voice was last passed on ({@link System#nanoTime}), 0 for never. */
    public long lastSpokeNanos(HydraSession session)
    {
        return session.voice.lastSpokeNanos;
    }

    /** The channel is gone: it hears nobody, and nobody hears it. Holds the lock. */
    void clear(HydraSession session)
    {
        session.voice.listening = false;
        session.voice.listeners = HydraSession.NOBODY;
    }

    /**
     * Who hears `session`'s player, from now on: the plugin names the players in the same world,
     * within the range and able to see them, and names them again whenever that may have changed.
     * Of those, only the ones with voice chat on are sent the voice. Nobody is until this is called.
     */
    public void setListeners(HydraSession session, Collection<HydraSession> listeners)
    {
        List<HydraSession> others = new ArrayList<>(listeners);
        others.remove(session);
        session.voice.listeners = others.toArray(HydraSession.NOBODY);
    }

    /** The players who hear `session`'s now; for tests and /hydranet status. */
    public List<HydraSession> listeners(HydraSession session)
    {
        return Arrays.asList(session.voice.listeners);
    }

    /**
     * One frame of `session`'s player's voice, from its voice stream: passed on, at once and as it
     * came, to the ones who hear them and have voice chat on, if the server has voice chat, the
     * player may speak and has it on themselves. More than {@link #MAX_FRAMES_PER_SECOND} a second
     * are dropped. Runs on the speaker's voice stream thread and never blocks.
     */
    void relay(HydraSession session, VoiceProtocol.Voice frame)
    {
        State voice = session.voice;
        if (!settings.enabled || !voice.maySpeak || !voice.listening || session.isClosed()) return;
        long now = System.nanoTime();
        if (!voice.rate.allow(now)) return;
        voice.lastSpokeNanos = now;
        byte[] out = null;
        for (HydraSession listener : voice.listeners)
        {
            if (listener == session || !listener.voice.listening || listener.isClosed() || !listener.hasVoice()) continue;
            if (out == null)
                out = VoiceProtocol.frameOf(session.getPlayer().getEntityId(), frame.seq, frame.flags,
                        frame.payload, VoiceProtocol.OPUS_OFFSET, frame.opusLength());
            listener.sendVoice(out);
        }
    }
}
