package net.oldschoolminecraft.hp.hooks;

import io.github.aleksandarharalanov.chatguard.core.config.FilterConfig;
import io.github.aleksandarharalanov.chatguard.core.security.common.ContentHandler;
import io.github.aleksandarharalanov.chatguard.core.security.filter.FilterDetector;
import io.github.aleksandarharalanov.chatguard.util.auth.AccessUtil;
import org.bukkit.entity.Player;

/**
 * Asks ChatGuard whether a piece of text passes its filter. The only class that names ChatGuard's
 * types, so the plugin loads without it: use it only once {@link PetNameFilter#usesChatGuard} says
 * ChatGuard is there.
 */
public class ChatGuardFilter
{
    private ChatGuardFilter()
    {
    }

    /**
     * Whether ChatGuard's rules let `text` by: its whitelist is taken out first, then its blocked
     * terms and patterns are looked for, as it does for chat and signs. A player with
     * {@code chatguard.bypass} (or an operator) is not filtered, as in chat.
     *
     * This only asks. ChatGuard's own handling of a blocked message (the strike, the mute, its
     * logs) is for what a player says, and is left out.
     */
    public static boolean allows(Player player, String text)
    {
        if (AccessUtil.senderHasPermission(player, "chatguard.bypass")) return true;
        String sanitized = ContentHandler.sanitize(text, FilterConfig.getTermsWhitelist(), FilterConfig.getRegexWhitelist());
        return FilterDetector.detect(sanitized) == null;
    }
}
