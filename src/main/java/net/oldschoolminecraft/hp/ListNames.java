package net.oldschoolminecraft.hp;

/**
 * The name a player is listed by in the Oxide tab list (PLAYER_LIST's display name): their rank's
 * prefix, the name chat shows for them and the suffix, laid out by {@code player-list.format}, as
 * a chat plugin lays out a chat line. Kept free of Bukkit types so it can be tested on its own.
 *
 * <p>Beta's chat plugins put the prefix into each chat line, not into {@code getDisplayName()}, so
 * the display name alone lists everyone without their rank. Prefixes are usually written with
 * {@code &} colour codes; those become the game's {@code §} codes here. A display name that a
 * plugin (Essentials' {@code add-prefix-suffix}, say) already starts with the prefix, or ends
 * with the suffix, is not given it twice.
 */
public final class ListNames
{
    /** What {@code player-list.format} is unless the config says otherwise. */
    public static final String DEFAULT_FORMAT = "{prefix}{name}{suffix}";
    private static final String CODES = "0123456789abcdefklmnor";

    private ListNames()
    {
    }

    /**
     * The listed name, or empty where it would be just the player's own name (which the client
     * shows when the display name is empty, as an older server sends it).
     *
     * @param format      {@code {prefix}}, {@code {name}} (the display name, or the name where there
     *                    is none), {@code {username}} (always the name) and {@code {suffix}}, among any
     *                    text and colour codes
     * @param name        the player's name
     * @param displayName the name chat shows for them; null or empty for none
     * @param prefix      their rank's prefix, null or empty for none
     * @param suffix      their rank's suffix, null or empty for none
     */
    public static String of(String format, String name, String displayName, String prefix, String suffix)
    {
        String shown = displayName == null || displayName.isEmpty() ? name : colors(displayName);
        String before = colors(prefix == null ? "" : prefix);
        String after = colors(suffix == null ? "" : suffix);
        String plainShown = plain(shown);
        if (!plain(before).trim().isEmpty() && plainShown.startsWith(plain(before).trim())) before = "";
        if (!plain(after).trim().isEmpty() && plainShown.endsWith(plain(after).trim())) after = "";
        String listed = colors(format == null || format.isEmpty() ? DEFAULT_FORMAT : format)
                .replace("{prefix}", before)
                .replace("{suffix}", after)
                .replace("{username}", name)
                .replace("{name}", shown);
        return listed.equals(name) ? "" : listed;
    }

    /** `text` with each {@code &} before a colour or format code turned into the game's {@code §}. */
    public static String colors(String text)
    {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++)
        {
            char c = text.charAt(i);
            if (c == '&' && i + 1 < text.length() && CODES.indexOf(Character.toLowerCase(text.charAt(i + 1))) >= 0)
                out.append('§');
            else
                out.append(c);
        }
        return out.toString();
    }

    /** `text` as it reads: without its {@code §} codes. */
    public static String plain(String text)
    {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++)
        {
            char c = text.charAt(i);
            if (c == '§')
            {
                i++;
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }
}
