package net.oldschoolminecraft.hp.testing;

import net.oldschoolminecraft.hp.net.NetServer;
import net.oldschoolminecraft.hp.protocol.ChannelProtocol;
import net.oldschoolminecraft.hp.protocol.VoiceProtocol;
import net.oldschoolminecraft.hp.protocol.Wire;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The client's side of the protocol, which the server never needs: the messages a client writes
 * ({@link ChannelProtocol} and {@link VoiceProtocol} for their layout), and reading the ones it is
 * sent that the server only writes. The tests speak as Oxide does with these; Oxide's own are in
 * {@code crates/oxide-client/src/net/hydra}.
 */
public class ClientMessages
{
    private ClientMessages()
    {
    }

    public static byte[] hello(String token)
    {
        return new Wire.Writer(ChannelProtocol.HELLO).writeString(token, ChannelProtocol.MAX_TOKEN).toFrame();
    }

    public static byte[] emotePlay(String id, String clip)
    {
        return new Wire.Writer(ChannelProtocol.EMOTE_PLAY).writeString(id, ChannelProtocol.MAX_EMOTE_ID).writeText(clip, ChannelProtocol.MAX_CLIP).toFrame();
    }

    public static byte[] emoteStop()
    {
        return new Wire.Writer(ChannelProtocol.EMOTE_STOP).toFrame();
    }

    public static byte[] clientStatus(String client, String version, int flags)
    {
        return clientStatus(client, version, flags, "");
    }

    public static byte[] clientStatus(String client, String version, int flags, String petName)
    {
        return new Wire.Writer(ChannelProtocol.CLIENT_STATUS)
                .writeString(client, ChannelProtocol.MAX_CLIENT_STRING)
                .writeString(version, ChannelProtocol.MAX_CLIENT_STRING)
                .writeInt(flags)
                .writeString(petName, ChannelProtocol.MAX_PET_NAME)
                .toFrame();
    }

    /** A client's pet state: offsets in 32nds of a block, yaw and pitch in 256ths of a turn. */
    public static byte[] petState(int x, int y, int z, int yaw, int pitch, int bits)
    {
        return new Wire.Writer(ChannelProtocol.PET_STATE).writeShort(x).writeShort(y).writeShort(z)
                .writeByte(yaw).writeByte(pitch).writeByte(bits).toFrame();
    }

    public static byte[] voiceState(boolean listening)
    {
        return new Wire.Writer(ChannelProtocol.VOICE_STATE).writeByte(listening ? ChannelProtocol.VOICE_LISTENING : 0).toFrame();
    }

    public static List<String> readPermissions(DataInputStream in) throws IOException
    {
        int count = in.readUnsignedShort();
        if (count > ChannelProtocol.MAX_PERMISSIONS) throw new IOException(count + " permission nodes exceed " + ChannelProtocol.MAX_PERMISSIONS);
        List<String> nodes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) nodes.add(Wire.readString(in, ChannelProtocol.MAX_PERMISSION));
        return nodes;
    }

    public static List<ChannelProtocol.Listed> readPlayerList(DataInputStream in) throws IOException
    {
        int count = in.readUnsignedShort();
        if (count > ChannelProtocol.MAX_LISTED_PLAYERS) throw new IOException(count + " listed players exceed " + ChannelProtocol.MAX_LISTED_PLAYERS);
        List<ChannelProtocol.Listed> players = new ArrayList<>(count);
        for (int i = 0; i < count; i++)
            players.add(new ChannelProtocol.Listed(Wire.readString(in, ChannelProtocol.MAX_PLAYER_NAME), Wire.readString(in, ChannelProtocol.MAX_DISPLAY_NAME), in.readInt(),
                    in.readShort()));
        return players;
    }

    /** A client's voice frame. */
    public static byte[] voiceFrame(int seq, int flags, byte[] opus)
    {
        return new Wire.Writer(ChannelProtocol.VOICE).writeShort(seq).writeByte(flags)
                .writeBytes(opus).toFrame();
    }

    /** Whether the server's datagrams reach this client. */
    public static byte[] datagramPath(boolean reached)
    {
        return new Wire.Writer(ChannelProtocol.DATAGRAM_PATH)
                .writeByte(reached ? ChannelProtocol.PATH_DATAGRAMS : ChannelProtocol.PATH_STREAM).toFrame();
    }

    /**
     * A message as a datagram: the session's key, then the frame without its length
     * ({@link NetServer}).
     */
    public static byte[] datagram(long key, byte[] frame)
    {
        byte[] datagram = new byte[8 + frame.length - 4];
        for (int i = 0; i < 8; i++) datagram[i] = (byte) (key >>> (56 - 8 * i));
        System.arraycopy(frame, 4, datagram, 8, frame.length - 4);
        return datagram;
    }

    /** A DATAGRAM_PROBE, to be sent as a {@link #datagram}. */
    public static byte[] datagramProbe(int id)
    {
        return new Wire.Writer(ChannelProtocol.DATAGRAM_PROBE).writeInt(id).toFrame();
    }
}
