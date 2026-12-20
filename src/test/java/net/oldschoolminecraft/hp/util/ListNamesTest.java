package net.oldschoolminecraft.hp.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ListNamesTest
{
    static final String F = ListNames.DEFAULT_FORMAT;

    @Test
    void theRanksPrefixAndColoursAreListed()
    {
        assertEquals("§c[Admin] §fBob", ListNames.of(F, "Bob", "Bob", "&c[Admin] &f", ""));
        assertEquals("§7[Member] Bob§6*", ListNames.of(F, "Bob", null, "&7[Member] ", "&6*"));
        // A nickname keeps its own colours.
        assertEquals("§c[Admin] §b~Bobby", ListNames.of(F, "Bob", "§b~Bobby", "&c[Admin] ", null));
    }

    @Test
    void justTheNameIsSentAsNone()
    {
        assertEquals("", ListNames.of(F, "Bob", "Bob", "", ""));
        assertEquals("", ListNames.of(F, "Bob", null, null, null));
        assertEquals("~Bobby", ListNames.of(F, "Bob", "~Bobby", null, null));
    }

    @Test
    void aDisplayNameThatHasThePrefixAlreadyIsNotGivenItTwice()
    {
        // Essentials' add-prefix-suffix puts the rank into the display name itself.
        String shown = "§c[Admin] §fBob";
        assertEquals(shown, ListNames.of(F, "Bob", shown, "&c[Admin] &f", ""));
    }

    @Test
    void theFormatIsTheServers()
    {
        assertEquals("§8[§c[Admin]§8] §fBob (Bob)",
                ListNames.of("&8[{prefix}&8] &f{name} ({username})", "Bob", "Bob", "&c[Admin]", ""));
        assertEquals("", ListNames.of("{username}", "Bob", "~Bobby", "&c[Admin] ", ""));
    }

    @Test
    void onlyColourCodesAreTurned()
    {
        assertEquals("Tom & Jerry §a!", ListNames.colors("Tom & Jerry &a!"));
        assertEquals("ab", ListNames.plain("§ca§lb"));
    }
}
