package net.oldschoolminecraft.hp.managers;

import net.oldschoolminecraft.hp.protocol.ChannelOfferEvent;
import org.junit.jupiter.api.Test;
import org.retromc.evolutions.core.events.JsonEventRegistry;
import org.retromc.evolutions.core.events.v1.HandshakeResponseEvent;
import org.retromc.evolutions.core.events.v1.PlayerListEvent;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EvolutionsManagerTest
{
    /** As Poseidon gives a login's dimension byte. */
    private static boolean[] bits(int value)
    {
        boolean[] bits = new boolean[8];
        for (int i = 0; i < 8; i++) bits[i] = (value >> (7 - i) & 1) != 0;
        return bits;
    }

    @Test
    void onlyTheEvolutionsConnectionTypeIsAnswered()
    {
        assertTrue(EvolutionsManager.speaksEvolutions(bits(41)));
        assertTrue(EvolutionsManager.speaksEvolutions(bits(41 | 0x80)), "the top bit is Poseidon's");
        // Released Oxide versions send 5 and would disconnect on packet 221.
        for (int other : new int[] { 0, 5, 40, 42, 255 }) assertFalse(EvolutionsManager.speaksEvolutions(bits(other)), "" + other);
        assertFalse(EvolutionsManager.speaksEvolutions(null));
    }

    @Test
    void privilegesComeFromNodesTheConfigAndTheirDefaults()
    {
        Map<String, Boolean> nobody = EvolutionsManager.privilegesOf(node -> false, Collections.singletonList("PLAYER_LIST")).getAllById();
        assertTrue(nobody.get("PLAYER_LIST"));
        assertTrue(nobody.get("QUICK_MINE"), "on unless told otherwise");
        assertFalse(nobody.get("FLY"));
        assertFalse(nobody.get("XRAY"));

        for (String node : new String[] { "evolutions.client.fly", "oxide.staff.flight" })
        {
            Map<String, Boolean> staff = EvolutionsManager.privilegesOf(node::equals, Collections.emptyList()).getAllById();
            assertTrue(staff.get("FLY"), node);
            assertFalse(staff.get("PLAYER_LIST"));
            assertFalse(staff.get("XRAY"));
        }
    }

    @Test
    void whatAClientGetsWrongIsPassedOver()
    {
        StringBuilder deep = new StringBuilder("{\"protocol\":1,\"data\":");
        for (int i = 0; i < 30000; i++) deep.append('[');
        for (String json : new String[] { null, "", "{x}", "[]", "3", "{}", "{\"protocol\":1}", "{\"protocol\":[],\"type\":\"DISCONNECT\"}",
                "{\"protocol\":2,\"type\":\"DISCONNECT\"}", "{\"protocol\":1,\"type\":\"oxide:CHANNEL_OFFER\",\"data\":{}}",
                "{\"protocol\":1,\"type\":\"HANDSHAKE_RESPONSE\",\"data\":3}", deep.toString() })
            assertNull(EvolutionsManager.read(json));

        assertTrue(EvolutionsManager.read("{\"protocol\":1,\"type\":\"PLAYER_LIST\",\"data\":{\"players\":[3]}}") instanceof PlayerListEvent);
        HandshakeResponseEvent response = (HandshakeResponseEvent) EvolutionsManager.read(
                "{\"protocol\":1,\"type\":\"HANDSHAKE_RESPONSE\",\"data\":{\"accepted\":true,\"clientType\":\"OXIDE\",\"features\":[\"oxide:channel\"]}}");
        assertTrue(response.accepted);
        assertEquals("OXIDE", response.getEffectiveClientType());
        assertEquals(Collections.singletonList("oxide:channel"), response.features);
    }

    @Test
    void theChannelOfferIsWhatTheClientReads()
    {
        String json = JsonEventRegistry.encode(new ChannelOfferEvent("play.example.net", 25569, 2, "0123abcd"));
        assertEquals("{\"protocol\":1,\"type\":\"oxide:CHANNEL_OFFER\",\"data\":{\"host\":\"play.example.net\",\"port\":25569,\"version\":2,\"token\":\"0123abcd\"}}", json);
    }
}
