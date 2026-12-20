package net.oldschoolminecraft.hp.protocol;

import net.oldschoolminecraft.hp.data.VoiceSettings;
import net.oldschoolminecraft.hp.handlers.PlayerHandler;
import net.oldschoolminecraft.hp.net.Packet252EstablishConnection;
import net.oldschoolminecraft.hp.testing.ClientMessages;
import net.oldschoolminecraft.hp.testing.Golden;
import net.oldschoolminecraft.hp.util.OxidePermissions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The exact bytes of every message either side of the channel, its datagrams and packet 252 can
 * send, and what the server reads back from each, recorded in {@code golden/wire-format.txt}. The
 * Oxide client speaks the same bytes ({@code crates/oxide-client/src/net/hydra}), so none of them
 * may change without it.
 */
class WireFormatTest
{
    private final StringBuilder out = new StringBuilder();

    private void line(String name, Object value)
    {
        out.append(name).append(' ').append(value).append('\n');
    }

    private void bytes(String name, byte[] value)
    {
        line(name, Golden.hex(value));
    }

    /** A frame too big to read as hex: its length and a digest of its bytes. */
    private void digest(String name, byte[] value) throws NoSuchAlgorithmException
    {
        line(name, value.length + " bytes, sha256 " + Golden.hex(MessageDigest.getInstance("SHA-256").digest(value)));
    }

    private static DataInputStream body(byte[] frame) throws IOException
    {
        return Wire.readFrame(new ByteArrayInputStream(frame), ChannelProtocol.MAX_FRAME).body();
    }

    private static String repeat(String s, int times)
    {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < times; i++) b.append(s);
        return b.toString();
    }

    @Test
    void everyMessageIsWrittenAsRecorded() throws Exception
    {
        int kitten = ChannelProtocol.FLAG_CLASSIC_WALK | ChannelProtocol.FLAG_PET_YOUNG | 5 << ChannelProtocol.PET_SHIFT;
        String clip = "{\"format\":1,\"name\":\"Wävé ✨\",\"length\":10,\"bones\":{}}";

        bytes("hello", ClientMessages.hello("ab"));
        bytes("hello.longest", ClientMessages.hello(repeat("f", ChannelProtocol.MAX_TOKEN)));
        bytes("welcome", ChannelProtocol.welcome());
        bytes("clientStatus", ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.0", ChannelProtocol.FLAG_CLASSIC_WALK));
        bytes("clientStatus.pet", ClientMessages.clientStatus(ChannelProtocol.OXIDE_CLIENT, "1.0", kitten, "Bo"));
        bytes("clientStatus.unicode", ClientMessages.clientStatus("Cliént", "2.0-β", -1, "&cWäldchen ✨"));
        bytes("playerStatus", ChannelProtocol.playerStatus(7, 1, ""));
        bytes("playerStatus.pet", ChannelProtocol.playerStatus(7, kitten, "Bo"));
        bytes("playerStatus.server", ChannelProtocol.playerStatus(-1, ChannelProtocol.FLAG_OXIDE | ChannelProtocol.FLAG_VOICE, ""));
        byte[] state = ClientMessages.petState(32, 0, -64, 64, -3, ChannelProtocol.PET_SITTING | ChannelProtocol.PET_STILL);
        bytes("petState", state);
        bytes("petState.limits", ClientMessages.petState(ChannelProtocol.MAX_PET_OFFSET, -ChannelProtocol.MAX_PET_OFFSET, 0, 255, -128, 31));
        bytes("petStateOf", ChannelProtocol.petStateOf(7, ChannelProtocol.readPetState(body(state))));
        bytes("playerList.empty", ChannelProtocol.playerList(Collections.<ChannelProtocol.Listed>emptyList()));
        bytes("playerList", ChannelProtocol.playerList(Arrays.asList(
                new ChannelProtocol.Listed("Alice", "", ChannelProtocol.FLAG_OXIDE, 12),
                new ChannelProtocol.Listed("Bob", "§cBobby", ChannelProtocol.LISTED_FLAGS, -5),
                new ChannelProtocol.Listed("Carol", "Carol", 0, 99999),
                new ChannelProtocol.Listed("Dave", ""))));
        bytes("playerList.cut", ChannelProtocol.playerList(Collections.singletonList(
                new ChannelProtocol.Listed(repeat("é", 40), repeat("✨", 100), 0, 0))));
        List<ChannelProtocol.Listed> crowd = new ArrayList<>();
        for (int i = 0; i < ChannelProtocol.MAX_LISTED_PLAYERS + 88; i++)
            crowd.add(new ChannelProtocol.Listed("Player" + i, i % 3 == 0 ? "§" + i : "", i & ChannelProtocol.LISTED_FLAGS, i));
        digest("playerList.crowd", ChannelProtocol.playerList(crowd));
        bytes("ping", ChannelProtocol.ping(0x01020304));
        bytes("ping.negative", ChannelProtocol.ping(-1));
        bytes("emotePlay", ClientMessages.emotePlay("wave", clip));
        bytes("emotePlayed", ChannelProtocol.emotePlayed(42, 1500, "wave", clip));
        digest("emotePlayed.largest", ChannelProtocol.emotePlayed(1, 2, repeat("i", ChannelProtocol.MAX_EMOTE_ID),
                repeat("{", ChannelProtocol.MAX_CLIP)));
        bytes("emoteStop", ClientMessages.emoteStop());
        bytes("emoteStopped", ChannelProtocol.emoteStopped(7));
        bytes("permissions.none", ChannelProtocol.permissions(Collections.<String>emptyList()));
        bytes("permissions", ChannelProtocol.permissions(Arrays.asList("oxide.a", "-oxide.b", "oxide.ü")));
        bytes("voiceConfig", ChannelProtocol.voiceConfig(true, true, 48, 32000));
        bytes("voiceConfig.silent", ChannelProtocol.voiceConfig(true, false, 70000, 6000));
        bytes("voiceConfig.off", ChannelProtocol.voiceConfig(false, true, -5, 0));
        bytes("voiceState.on", ClientMessages.voiceState(true));
        bytes("voiceState.off", ClientMessages.voiceState(false));

        bytes("voice.frame", ClientMessages.voiceFrame(300, VoiceProtocol.FRAME_END, new byte[] { 1, 2, 3 }));
        bytes("voice.frame.wraps", ClientMessages.voiceFrame(65536 + 7, 0, new byte[] { (byte) 0xFF }));
        byte[] payload = { 9, 9, 9, 4, 5, 6, 7 };
        bytes("voice.frameOf", VoiceProtocol.frameOf(0x0A0B0C0D, 300, 1, payload, 3, 4));
        bytes("voice.report", ChannelProtocol.voiceReport(100, 93));

        bytes("datagram.offer", ChannelProtocol.datagramOffer(0x0102030405060708L, 25569));
        bytes("datagram.path.up", ClientMessages.datagramPath(true));
        bytes("datagram.path.down", ClientMessages.datagramPath(false));
        // As datagrams: the key, then the message without a length.
        bytes("datagram.probe", ClientMessages.datagram(0x0102030405060708L, ClientMessages.datagramProbe(7)));
        bytes("datagram.voice", ClientMessages.datagram(-2L, ClientMessages.voiceFrame(300, VoiceProtocol.FRAME_END, new byte[] { 1, 2, 3 })));

        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        Packet252EstablishConnection establish = new Packet252EstablishConnection("play.example.org", 25569,
                ChannelProtocol.VERSION, "0123456789abcdef");
        establish.a(new DataOutputStream(packet));
        bytes("packet252", packet.toByteArray());
        line("packet252.size", establish.a());

        Golden.check("wire-format.txt", out.toString());
    }

    @Test
    void everyMessageIsReadAsRecorded() throws Exception
    {
        int kitten = ChannelProtocol.FLAG_CLASSIC_WALK | ChannelProtocol.FLAG_PET_YOUNG | 5 << ChannelProtocol.PET_SHIFT;

        DataInputStream status = body(ClientMessages.clientStatus("Oxide", "1.0", kitten, "  \u0007&cBo§l§ "));
        line("read.clientStatus", Wire.readString(status, ChannelProtocol.MAX_CLIENT_STRING) + "|"
                + Wire.readString(status, ChannelProtocol.MAX_CLIENT_STRING) + "|" + status.readInt() + "|"
                + ChannelProtocol.readPetName(status));
        DataInputStream older = body(new Wire.Writer(ChannelProtocol.CLIENT_STATUS)
                .writeString("Old", 64).writeString("0.9", 64).writeInt(1).toFrame());
        older.skipBytes(2 + 3 + 2 + 3 + 4);
        line("read.petName.absent", "[" + ChannelProtocol.readPetName(older) + "]");
        line("read.petName.long", ChannelProtocol.cleanPetName(repeat("ab", 40)));
        line("read.petName.plain", ChannelProtocol.plainPetName("&cB&lo&&z&R!&"));

        line("read.petState", Golden.hex(ChannelProtocol.readPetState(body(ClientMessages.petState(-512, 512, 0, 1, 2, 3)))));
        line("read.petState.far", ChannelProtocol.readPetState(body(ClientMessages.petState(0, 513, 0, 0, 0, 0))));
        byte[] longer = new Wire.Writer(ChannelProtocol.PET_STATE).writeShort(1).writeShort(2).writeShort(3)
                .writeBytes(new byte[] { 4, 5, 6, 7, 8 }).toFrame();
        line("read.petState.longer", Golden.hex(ChannelProtocol.readPetState(body(longer))));

        line("read.permissions", ClientMessages.readPermissions(body(ChannelProtocol.permissions(Arrays.asList("oxide.a", "-oxide.b")))));
        line("read.playerList", ClientMessages.readPlayerList(body(ChannelProtocol.playerList(Arrays.asList(
                new ChannelProtocol.Listed("Alice", "", 4, 12), new ChannelProtocol.Listed("Bob", "§cB", 12, 70000))))));
        DataInputStream emote = body(ClientMessages.emotePlay("x", "{✨}"));
        line("read.emotePlay", Wire.readString(emote, ChannelProtocol.MAX_EMOTE_ID) + "|"
                + Wire.readText(emote, ChannelProtocol.MAX_CLIP));
        VoiceProtocol.Voice voice = VoiceProtocol.readFrame(Wire.readFrame(
                new ByteArrayInputStream(ClientMessages.voiceFrame(70000, 1, new byte[] { 7, 8 })), ChannelProtocol.MAX_FRAME));
        line("read.voice", voice.seq + "|" + voice.flags + "|" + voice.opusLength() + "|" + Golden.hex(voice.payload));

        Golden.check("wire-read.txt", out.toString());
    }

    @Test
    void everyRuleOnWhatIsSentHoldsAsRecorded() throws Exception
    {
        line("allowedFlags.none", OxidePermissions.allowedFlags(false, false));
        line("allowedFlags.walk", OxidePermissions.allowedFlags(true, false));
        line("allowedFlags.pets", OxidePermissions.allowedFlags(false, true));
        line("allowedFlags.both", OxidePermissions.allowedFlags(true, true));
        line("filter", OxidePermissions.filter(new String[] { "oxide.a", null, "-oxide.b", "bukkit.x", "oxide.a", "oxidex",
                "-x", "-oxide", "oxide." + repeat("n", ChannelProtocol.MAX_PERMISSION) }));
        line("filter.null", OxidePermissions.filter(null));
        String[] many = new String[ChannelProtocol.MAX_PERMISSIONS + 10];
        for (int i = 0; i < many.length; i++) many[i] = "oxide.n" + i;
        List<String> kept = OxidePermissions.filter(many);
        line("filter.many", kept.size() + " " + kept.get(kept.size() - 1));
        line("listed.with", new ChannelProtocol.Listed("A", "").with(4, 40000) + " / "
                + new ChannelProtocol.Listed("A", "", 4, 9).with(4, 9));
        line("hydraBits", PlayerHandler.isHydraClient(new boolean[] { false, false, false, false, false, true, false, true }));
        line("voiceSettings", describe(new VoiceSettings(true, -3, 1)) + " "
                + describe(new VoiceSettings(true, 99999, 99999)) + " "
                + describe(VoiceSettings.OFF));
        line("fit", Wire.fit("aé✨😀b", 6) + "|" + Wire.fit("aé✨😀b", 10));
        line("utf8", new String("✨".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));

        Golden.check("wire-rules.txt", out.toString());
    }

    private static String describe(VoiceSettings voice)
    {
        return voice.enabled + "/" + voice.range + "/" + voice.maxBitrate;
    }
}
