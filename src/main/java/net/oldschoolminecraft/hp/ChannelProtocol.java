package net.oldschoolminecraft.hp;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The Hydra channel protocol (version 1), spoken over one TCPModem stream that the client opens
 * right after the TCPModem handshake, in the frames {@link Wire} describes, of at most
 * {@link #MAX_FRAME} bytes. Frames of unknown types are skipped, so later versions can add messages.
 *
 * <pre>
 *   HELLO         0x01  C→S  string token          the token from Packet252EstablishConnection
 *   WELCOME       0x02  S→C  (empty)               the token was accepted
 *   CLIENT_STATUS 0x03  C→S  string client, string version, i32 flags, string petName
 *                                                  what the client is and how it is set up; sent
 *                                                  once welcomed and again whenever it changes
 *   PLAYER_STATUS 0x04  S→C  i32 entity, i32 flags, string petName
 *                                                  another player's flags: the ones others may see,
 *                                                  and that the player's permissions allow; and
 *                                                  their pet's name, if it may be shown
 *   PET_STATE     0x05  C→S  i16 x, i16 y, i16 z, i8 yaw, i8 pitch, u8 bits
 *                                                  where the sender's pet is and what it is doing;
 *                                                  sent as it changes, ten times a second at most
 *                 0x05  S→C  i32 entity, then the same
 *                                                  another player's pet; only to those who are
 *                                                  near that player and can see them
 *   PLAYER_LIST   0x06  S→C  u16 count, count × (string name, string displayName, i32 flags, i16 ping)
 *                                                  everyone online this player can see, themself
 *                                                  too, in the server's order; the whole list,
 *                                                  sent once welcomed and whenever it changes
 *   PING          0x07  S→C  i32 id                answered at once with the same, for the
 *                 0x07  C→S  i32 id                player's latency; sent every few seconds
 *   EMOTE_PLAY    0x10  C→S  string id, text clip  the sender started an emote (clip is its JSON)
 *                 0x10  S→C  i32 entity, i32 elapsedMillis, string id, text clip
 *   EMOTE_STOP    0x11  C→S  (empty)               the sender's emote ended or was interrupted
 *                 0x11  S→C  i32 entity
 *   PERMISSIONS   0x20  S→C  u16 count, count × string node
 *                                                  this player's permission nodes that start with
 *                                                  "oxide", in PermissionsEx's order; the whole
 *                                                  list, sent once welcomed and whenever it changes
 *   VOICE_CONFIG  0x30  S→C  u8 version, u8 flags, u16 range, i32 maxBitrate, u8 frameMillis
 *                                                  whether this server has voice chat, whether this
 *                                                  player may speak, how far voices carry (0: the
 *                                                  whole world), the most bits a second a voice may
 *                                                  use; sent once welcomed and whenever it changes
 *   VOICE_STATE   0x31  C→S  u8 flags              whether the player has voice chat on and so is
 *                                                  sent the others' voices; sent as it changes
 * </pre>
 *
 * Voice itself does not travel on this stream: see {@link VoiceProtocol}.
 *
 * Status flags: bit 0 ({@link #FLAG_CLASSIC_WALK}) is set when the player turned the classic
 * walking animation on. Other clients are told, and draw that player with it, only while the
 * player holds {@code oxide.special.classicwalk}. Bits 8 to 15 ({@link #PET_MASK}) are the pet
 * the player chose, as a number the client gives each of its pets (0 is no pet; the server does
 * not need to know which is which), and bit 1 ({@link #FLAG_PET_YOUNG}) is set when that pet is
 * a young one. Other clients are told of the pet, and draw it beside that player, only while the
 * player holds {@code oxide.pets}. The pet's name follows the flags, as the player typed it
 * (its {@code &} color codes too) and empty for none; it was added after the flags, so a status
 * from an older client ends before it. Others are told the name with the pet, and only once the
 * server's chat filter has let it by.
 *
 * Bit 2 ({@link #FLAG_OXIDE}) is the server's own: it is set in a PLAYER_STATUS while the player's
 * client is Oxide, as its CLIENT_STATUS named itself ({@link #OXIDE_CLIENT}), so that other Oxide
 * clients can mark that player as one of theirs. A client cannot ask for it in its flags; the
 * server ignores the bit there. Every Oxide player has it, so each of them is told of, with
 * PLAYER_STATUS, to those who can see them, and told of again with flags 0 when their channel ends.
 * Clients that predate the bit ignore it. A message may grow fields
 * at its end in a later version; readers ignore bytes they do not know.
 *
 * PLAYER_LIST is the server's player list as this player may see it, which Beta has none of:
 * everyone online whom their player can see ({@code Player.canSee}), and themself, so that a
 * vanished player is listed to nobody they are hidden from. {@code name} is the player's name,
 * {@code displayName} the one chat shows where it is not that (a nickname, colour codes and all;
 * empty otherwise), and {@code flags} those of the player's status flags that say what they play
 * with ({@link #LISTED_FLAGS}): an Oxide client draws the list while its player holds a key,
 * completes names in chat from it and marks the Oxide players' lines in chat. {@code ping} is how
 * long the player's connection takes there and back, in milliseconds, as their channel's PING
 * measures it ({@link #UNKNOWN_PING} for a player whose client answers none, which is every
 * player without a channel). It is sent whole, so a client keeps only the latest; at most
 * {@link #MAX_LISTED_PLAYERS} players are in it.
 *
 * PING: the server sends every client one every few seconds ({@code HydraProtocolPlugin.PING_TICKS}), all at once, and
 * the client sends the same id straight back. The time between, smoothed as release 1.6.4 smooths
 * a player's ping, is the player's ping in PLAYER_LIST. A late or unknown answer is ignored.
 *
 * A pet's state: each client moves its own player's pet and says where it is, so that every
 * client draws it in the same place. {@code x}, {@code y} and {@code z} are how far the pet is
 * from where its owner stood a moment before, in 32nds of a block: a place only someone who can
 * see the owner can make anything of. {@code yaw} and {@code pitch} are where it looks, in 256ths
 * of a turn; the bits are {@link #PET_SITTING} and the rest. The server does not move pets. It
 * passes a state on, while the player's pet is one the others are told of, to the players the
 * plugin names ({@code PetRelay.setViewers}): those near the owner who can see them,
 * so not to anyone a vanished owner is hidden from. A state further than
 * {@link #MAX_PET_OFFSET} from the owner is dropped, and so are more than
 * {@code PetRelay.MAX_STATES_PER_SECOND} a second.
 *
 * This class is kept free of Bukkit types so it can be tested on its own; the Rust client mirrors
 * it in {@code crates/oxide-client/src/net/hydra/channel.rs}.
 */
public final class ChannelProtocol
{
    public static final int VERSION = 1;

    public static final int HELLO = 0x01;
    public static final int WELCOME = 0x02;
    public static final int CLIENT_STATUS = 0x03;
    public static final int PLAYER_STATUS = 0x04;
    public static final int PET_STATE = 0x05;
    public static final int PLAYER_LIST = 0x06;
    public static final int PING = 0x07;
    public static final int EMOTE_PLAY = 0x10;
    public static final int EMOTE_STOP = 0x11;
    public static final int PERMISSIONS = 0x20;
    public static final int VOICE_CONFIG = 0x30;
    public static final int VOICE_STATE = 0x31;

    /** The player walks with the classic animation. */
    public static final int FLAG_CLASSIC_WALK = 1;
    /** The player's pet is a young one. Means nothing without a pet. */
    public static final int FLAG_PET_YOUNG = 2;
    /**
     * The player's client is Oxide. Set by the server, never taken from a client's flags: it is
     * what the client's CLIENT_STATUS named itself ({@link #OXIDE_CLIENT}).
     */
    public static final int FLAG_OXIDE = 4;
    /**
     * The player has voice chat on. Set by the server, never taken from a client's flags: the
     * player's client said so in its VOICE_STATE, and the server has voice chat.
     */
    public static final int FLAG_VOICE = 8;
    /** What an Oxide client calls itself in its CLIENT_STATUS. */
    public static final String OXIDE_CLIENT = "Oxide";
    /** The bits that hold the player's pet: the client's number for it, 0 for none. */
    public static final int PET_MASK = 0xFF00;
    /** How far up the flags the pet's number is. */
    public static final int PET_SHIFT = 8;
    /** Everything the flags say of the player's pet: which it is and whether it is young. */
    public static final int PET_FLAGS = PET_MASK | FLAG_PET_YOUNG;
    /** The status flags that other players' clients are told. */
    public static final int PUBLIC_FLAGS = FLAG_CLASSIC_WALK | PET_FLAGS;
    /** The status flags a PLAYER_LIST gives each player: what they play with. */
    public static final int LISTED_FLAGS = FLAG_OXIDE | FLAG_VOICE;

    /** A pet state's bits: it sits. */
    public static final int PET_SITTING = 1;
    /** It creeps beside a sneaking owner. */
    public static final int PET_SNEAKING = 2;
    /** It runs. */
    public static final int PET_SPRINTING = 4;
    /** It dances to the music. */
    public static final int PET_DANCING = 8;
    /** It stays where it is: only its owner moved since its last state. */
    public static final int PET_STILL = 16;
    /** A pet state's offsets are in this many parts of a block. */
    public static final int PET_OFFSET_UNIT = 32;
    /** The furthest a pet may be from its owner along each axis, in those parts: 16 blocks. */
    public static final int MAX_PET_OFFSET = 16 * PET_OFFSET_UNIT;
    /** The bytes of a pet state: three offsets, the yaw, the pitch and the bits. */
    public static final int PET_STATE_BYTES = 9;

    /** Longest token, in bytes. */
    public static final int MAX_TOKEN = 64;
    /** Longest emote id, in bytes. */
    public static final int MAX_EMOTE_ID = 64;
    /** Largest clip JSON, in bytes. Emotecraft exports of long dances can be big. */
    public static final int MAX_CLIP = 256 * 1024;
    /** Longest client name or version, in bytes. */
    public static final int MAX_CLIENT_STRING = 64;
    /** Longest pet name, in bytes: {@link #MAX_PET_NAME_CHARS} characters of four bytes each. */
    public static final int MAX_PET_NAME = 128;
    /** Longest pet name, in characters, color codes counted as typed. */
    public static final int MAX_PET_NAME_CHARS = 32;
    /** Longest permission node, in bytes. */
    public static final int MAX_PERMISSION = 128;
    /** Most permission nodes in one PERMISSIONS message. */
    public static final int MAX_PERMISSIONS = 256;
    /** Longest player name in a PLAYER_LIST, in bytes; Beta's are 16 characters. */
    public static final int MAX_PLAYER_NAME = 64;
    /** Longest display name in a PLAYER_LIST, in bytes; a longer one is cut short. */
    public static final int MAX_DISPLAY_NAME = 256;
    /** Most players in one PLAYER_LIST; the rest are left out. The whole list fits a frame. */
    public static final int MAX_LISTED_PLAYERS = 512;
    /** A listed player's ping when nobody knows it. */
    public static final int UNKNOWN_PING = -1;
    /** The longest ping a PLAYER_LIST tells, in milliseconds; a longer one is told as this. */
    public static final int MAX_PING = Short.MAX_VALUE;
    /** Largest frame either side accepts. */
    public static final int MAX_FRAME = MAX_CLIP + 1024;
    /** The largest frame accepted before the HELLO is checked. */
    public static final int MAX_HELLO_FRAME = MAX_TOKEN + 16;

    /** The version of the voice messages this server speaks, in VOICE_CONFIG and VOICE_HELLO. */
    public static final int VOICE_VERSION = 1;
    /** VOICE_CONFIG's flags: the server relays voices. */
    public static final int VOICE_AVAILABLE = 1;
    /** VOICE_CONFIG's flags: this player's voice is passed on. */
    public static final int VOICE_MAY_SPEAK = 2;
    /** VOICE_STATE's flags: the player has voice chat on, and hears the others. */
    public static final int VOICE_LISTENING = 1;

    private ChannelProtocol()
    {
    }

    public static byte[] hello(String token)
    {
        return new Wire.Writer(HELLO).writeString(token, MAX_TOKEN).toFrame();
    }

    public static byte[] welcome()
    {
        return new Wire.Writer(WELCOME).toFrame();
    }

    public static byte[] emotePlay(String id, String clip)
    {
        return new Wire.Writer(EMOTE_PLAY).writeString(id, MAX_EMOTE_ID).writeText(clip, MAX_CLIP).toFrame();
    }

    public static byte[] emotePlayed(int entityId, int elapsedMillis, String id, String clip)
    {
        return new Wire.Writer(EMOTE_PLAY)
                .writeInt(entityId)
                .writeInt(elapsedMillis)
                .writeString(id, MAX_EMOTE_ID)
                .writeText(clip, MAX_CLIP)
                .toFrame();
    }

    public static byte[] emoteStop()
    {
        return new Wire.Writer(EMOTE_STOP).toFrame();
    }

    public static byte[] emoteStopped(int entityId)
    {
        return new Wire.Writer(EMOTE_STOP).writeInt(entityId).toFrame();
    }

    public static byte[] clientStatus(String client, String version, int flags)
    {
        return clientStatus(client, version, flags, "");
    }

    public static byte[] clientStatus(String client, String version, int flags, String petName)
    {
        return new Wire.Writer(CLIENT_STATUS)
                .writeString(client, MAX_CLIENT_STRING)
                .writeString(version, MAX_CLIENT_STRING)
                .writeInt(flags)
                .writeString(petName, MAX_PET_NAME)
                .toFrame();
    }

    public static byte[] playerStatus(int entityId, int flags)
    {
        return playerStatus(entityId, flags, "");
    }

    public static byte[] playerStatus(int entityId, int flags, String petName)
    {
        return new Wire.Writer(PLAYER_STATUS).writeInt(entityId).writeInt(flags).writeString(petName, MAX_PET_NAME).toFrame();
    }

    /** A client's pet state: offsets in 32nds of a block, yaw and pitch in 256ths of a turn. */
    public static byte[] petState(int x, int y, int z, int yaw, int pitch, int bits)
    {
        return new Wire.Writer(PET_STATE).writeShort(x).writeShort(y).writeShort(z)
                .writeByte(yaw).writeByte(pitch).writeByte(bits).toFrame();
    }

    /** Another player's pet state, as {@link #readPetState} read it from that player's client. */
    public static byte[] petStateOf(int entityId, byte[] state)
    {
        return new Wire.Writer(PET_STATE).writeInt(entityId).writeBytes(state).toFrame();
    }

    /**
     * The state in a client's PET_STATE, as its {@link #PET_STATE_BYTES} bytes; null for a pet
     * further from its owner than {@link #MAX_PET_OFFSET}, which is passed on to nobody. Bytes
     * after the state, a later client's, are left out.
     */
    public static byte[] readPetState(DataInputStream in) throws IOException
    {
        byte[] state = new byte[PET_STATE_BYTES];
        in.readFully(state);
        for (int axis = 0; axis < 3; axis++)
        {
            int offset = (short) ((state[axis * 2] << 8) | (state[axis * 2 + 1] & 0xFF));
            if (offset < -MAX_PET_OFFSET || offset > MAX_PET_OFFSET) return null;
        }
        return state;
    }

    /**
     * The pet's name at the end of a status, cleaned ({@link #cleanPetName}); empty where the
     * message ends before it, as an older client's does.
     */
    public static String readPetName(DataInputStream in) throws IOException
    {
        if (in.available() == 0) return "";
        return cleanPetName(Wire.readString(in, MAX_PET_NAME));
    }

    /**
     * A pet's name as it may be passed on: trimmed, without control characters or the section sign
     * (so it cannot bring formatting of its own), and no longer than {@link #MAX_PET_NAME_CHARS}.
     * The client cleans its own the same way; this is for a client that does not.
     */
    public static String cleanPetName(String name)
    {
        String trimmed = name.trim();
        StringBuilder clean = new StringBuilder(trimmed.length());
        int kept = 0;
        for (int i = 0; i < trimmed.length() && kept < MAX_PET_NAME_CHARS; )
        {
            int c = trimmed.codePointAt(i);
            i += Character.charCount(c);
            if (Character.isISOControl(c) || c == 0xA7) continue;
            clean.appendCodePoint(c);
            kept++;
        }
        return clean.toString();
    }

    /**
     * A pet's name as it reads, for a chat filter: without its color codes ({@code &} before a
     * digit, {@code a} to {@code f} or {@code r}), which could otherwise split a word in two.
     */
    public static String plainPetName(String name)
    {
        StringBuilder plain = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++)
        {
            char c = name.charAt(i);
            if (c == '&' && i + 1 < name.length() && "0123456789abcdefr".indexOf(Character.toLowerCase(name.charAt(i + 1))) >= 0)
            {
                i++;
                continue;
            }
            plain.append(c);
        }
        return plain.toString();
    }

    /** The nodes must already fit the limits ({@link OxidePermissions#filter} sees to that). */
    public static byte[] permissions(List<String> nodes)
    {
        if (nodes.size() > MAX_PERMISSIONS)
            throw new IllegalArgumentException(nodes.size() + " permission nodes exceed " + MAX_PERMISSIONS);
        Wire.Writer writer = new Wire.Writer(PERMISSIONS).writeShort(nodes.size());
        for (String node : nodes) writer.writeString(node, MAX_PERMISSION);
        return writer.toFrame();
    }

    /**
     * What this server's voice chat is for this player: whether it has one at all, whether they
     * may speak in it, how far a voice carries in blocks (0 for the whole world) and the most bits
     * a second a voice may be coded with.
     */
    public static byte[] voiceConfig(boolean available, boolean maySpeak, int range, int maxBitrate)
    {
        int flags = (available ? VOICE_AVAILABLE : 0) | (available && maySpeak ? VOICE_MAY_SPEAK : 0);
        return new Wire.Writer(VOICE_CONFIG)
                .writeByte(VOICE_VERSION)
                .writeByte(flags)
                .writeShort(Math.max(0, Math.min(0xFFFF, range)))
                .writeInt(maxBitrate)
                .writeByte(VoiceProtocol.FRAME_MILLIS)
                .toFrame();
    }

    public static byte[] voiceState(boolean listening)
    {
        return new Wire.Writer(VOICE_STATE).writeByte(listening ? VOICE_LISTENING : 0).toFrame();
    }

    public static List<String> readPermissions(DataInputStream in) throws IOException
    {
        int count = in.readUnsignedShort();
        if (count > MAX_PERMISSIONS) throw new IOException(count + " permission nodes exceed " + MAX_PERMISSIONS);
        List<String> nodes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) nodes.add(Wire.readString(in, MAX_PERMISSION));
        return nodes;
    }

    /** One player in a PLAYER_LIST. */
    public static final class Listed
    {
        public final String name;
        /** The name chat shows for them where it is not {@link #name}; empty otherwise. */
        public final String displayName;
        /** Their status flags that say what they play with ({@link #LISTED_FLAGS}). */
        public final int flags;
        /** Their ping in milliseconds, up to {@link #MAX_PING}; {@link #UNKNOWN_PING} if nobody knows it. */
        public final int ping;

        /** A player whose flags and ping the tracker fills in. */
        public Listed(String name, String displayName)
        {
            this(name, displayName, 0, UNKNOWN_PING);
        }

        public Listed(String name, String displayName, int flags, int ping)
        {
            this.name = name;
            this.displayName = displayName;
            this.flags = flags;
            this.ping = ping < 0 ? UNKNOWN_PING : Math.min(ping, MAX_PING);
        }

        /** The same player with other flags and ping. */
        public Listed with(int flags, int ping)
        {
            Listed other = new Listed(name, displayName, flags, ping);
            return other.equals(this) ? this : other;
        }

        @Override
        public boolean equals(Object other)
        {
            if (!(other instanceof Listed)) return false;
            Listed that = (Listed) other;
            return name.equals(that.name) && displayName.equals(that.displayName) && flags == that.flags
                    && ping == that.ping;
        }

        @Override
        public int hashCode()
        {
            return ((name.hashCode() * 31 + displayName.hashCode()) * 31 + flags) * 31 + ping;
        }

        @Override
        public String toString()
        {
            return name + (displayName.isEmpty() ? "" : " (" + displayName + ")") + " " + flags + " " + ping + "ms";
        }
    }

    /**
     * The players this player may see, in the server's order. Past {@link #MAX_LISTED_PLAYERS} they
     * are left out, and a name too long for the message is cut short at a character.
     */
    public static byte[] playerList(List<Listed> players)
    {
        int count = Math.min(players.size(), MAX_LISTED_PLAYERS);
        Wire.Writer writer = new Wire.Writer(PLAYER_LIST).writeShort(count);
        for (Listed player : players.subList(0, count))
            writer.writeString(Wire.fit(player.name, MAX_PLAYER_NAME), MAX_PLAYER_NAME)
                    .writeString(Wire.fit(player.displayName, MAX_DISPLAY_NAME), MAX_DISPLAY_NAME)
                    .writeInt(player.flags)
                    .writeShort(player.ping);
        return writer.toFrame();
    }

    /** A PING with `id`, which the client sends straight back. */
    public static byte[] ping(int id)
    {
        return new Wire.Writer(PING).writeInt(id).toFrame();
    }

    public static List<Listed> readPlayerList(DataInputStream in) throws IOException
    {
        int count = in.readUnsignedShort();
        if (count > MAX_LISTED_PLAYERS) throw new IOException(count + " listed players exceed " + MAX_LISTED_PLAYERS);
        List<Listed> players = new ArrayList<>(count);
        for (int i = 0; i < count; i++)
            players.add(new Listed(Wire.readString(in, MAX_PLAYER_NAME), Wire.readString(in, MAX_DISPLAY_NAME), in.readInt(),
                    in.readShort()));
        return players;
    }
}
