package net.oldschoolminecraft.hp;

/** Voice chat as the server has it set up. */
public final class VoiceSettings
{
    /** No voice chat: clients are sent no VOICE_CONFIG and voices are passed on to nobody. */
    public static final VoiceSettings OFF = new VoiceSettings(false, 0, 0);

    public final boolean enabled;
    /** How far a voice carries, in blocks; 0 for the whole world. */
    public final int range;
    /** The most bits a second a client may code its voice with. */
    public final int maxBitrate;

    public VoiceSettings(boolean enabled, int range, int maxBitrate)
    {
        this.enabled = enabled;
        this.range = Math.max(0, Math.min(0xFFFF, range));
        this.maxBitrate = Math.max(6000, Math.min(64000, maxBitrate));
    }
}
