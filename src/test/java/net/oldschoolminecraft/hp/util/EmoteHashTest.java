package net.oldschoolminecraft.hp.util;

import net.oldschoolminecraft.hp.data.EmotePolicy;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EmoteHashTest
{
    /** The same vector Oxide's `emote_fingerprints_match_the_plugin` checks on the client's side. */
    static final String EXPECTED = "6469ab72c760d651e13393c9749200490f5975c1c9e89b0c1aa50b73c4f63555";

    @Test
    void layoutDoesNotChangeTheFingerprint()
    {
        String packed = "{\"name\":\"Big Wave\",\"length\":[1,2]}";
        String laidOut = "﻿{\r\n  \"name\": \"Big Wave\",\r\n  \"length\": [1, 2]\r\n}\n";
        assertEquals(EXPECTED, EmoteHash.of(packed));
        assertEquals(EXPECTED, EmoteHash.of(laidOut));
        // Whitespace inside a string is part of the clip, and an escaped quote does not end one.
        assertNotEquals(EmoteHash.of("{\"a\":\"x y\"}"), EmoteHash.of("{\"a\":\"xy\"}"));
        assertEquals("{\"a\":\"x\\\" y\"}", EmoteHash.canonical("{ \"a\" : \"x\\\" y\" }"));
        assertTrue(EmoteHash.looksLikeHash(EXPECTED));
        assertFalse(EmoteHash.looksLikeHash("wave"));
    }

    @Test
    void theAllowlistDecidesByFingerprint()
    {
        String wave = EmoteHash.of("{\"wave\":1}");
        List<String> problems = new ArrayList<>();
        EmotePolicy policy = EmotePolicy.from("allowlist", false,
                Arrays.asList(wave.toUpperCase() + " the shop's wave", "not-a-hash", ""), problems);
        assertEquals(EmotePolicy.Mode.ALLOWLIST, policy.mode());
        assertTrue(policy.allows(wave));
        assertFalse(policy.allows(EmoteHash.of("{\"dab\":1}")));
        assertEquals("the shop's wave", policy.allowed().get(wave));
        assertEquals(1, problems.size(), problems.toString());
        assertEquals(Arrays.asList(wave + " the shop's wave"), policy.configEntries());
        assertFalse(policy.without(wave).allows(wave));
        assertTrue(policy.withMode(EmotePolicy.Mode.ALL).allows(EmoteHash.of("{\"dab\":1}")));

        // An unknown mode is all, and said to be wrong.
        problems.clear();
        assertEquals(EmotePolicy.Mode.ALL, EmotePolicy.from("some", true, new ArrayList<>(), problems).mode());
        assertEquals(1, problems.size());
    }

    @Test
    void oxidesOwnEmotesAreKnown()
    {
        assertTrue(EmotePolicy.builtinCount() > 0, "builtin-emotes.txt is in the jar");
        // Oxide's wave as every release so far has sent it.
        String wave = null;
        for (String hash : builtinHashes())
            if ("wave".equals(EmotePolicy.builtinId(hash))) wave = hash;
        assertNotNull(wave);
        EmotePolicy withBuiltin = EmotePolicy.from("allowlist", true, new ArrayList<>(), new ArrayList<>());
        EmotePolicy without = EmotePolicy.from("allowlist", false, new ArrayList<>(), new ArrayList<>());
        assertTrue(withBuiltin.allows(wave));
        assertFalse(without.allows(wave));
    }

    private static List<String> builtinHashes()
    {
        List<String> hashes = new ArrayList<>();
        try (java.util.Scanner in = new java.util.Scanner(EmotePolicy.class.getResourceAsStream("/builtin-emotes.txt"), "UTF-8"))
        {
            while (in.hasNextLine())
            {
                String line = in.nextLine().trim();
                if (!line.isEmpty() && !line.startsWith("#")) hashes.add(line.split("\\s+")[0]);
            }
        }
        return hashes;
    }
}
