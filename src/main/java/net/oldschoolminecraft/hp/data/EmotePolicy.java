package net.oldschoolminecraft.hp.data;

import net.oldschoolminecraft.hp.util.EmoteHash;
import net.oldschoolminecraft.hp.util.OxidePermissions;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Which emotes the server passes on, by the fingerprint of their clip ({@link EmoteHash}), so that
 * what decides is the animation itself and not the id a client gives it.
 *
 * <ul>
 * <li>{@link Mode#ALL}: every emote, as before there was a policy.</li>
 * <li>{@link Mode#ALLOWLIST}: only those whose fingerprint is listed in {@code emotes.allowed}, and,
 * with {@code emotes.allow-builtin}, the emotes Oxide ships with in any release
 * ({@code builtin-emotes.txt} in the jar). A player holding {@link OxidePermissions#EMOTES_ANY}
 * may play any.</li>
 * </ul>
 *
 * Immutable: a change makes a new one.
 */
public class EmotePolicy
{
    public enum Mode
    {
        ALL, ALLOWLIST;

        /** The mode a config names, case aside; null for none of them. */
        public static Mode parse(String text)
        {
            if (text == null) return null;
            switch (text.trim().toLowerCase(Locale.ROOT))
            {
                case "all":
                    return ALL;
                case "allowlist":
                case "whitelist":
                    return ALLOWLIST;
                default:
                    return null;
            }
        }

        @Override
        public String toString()
        {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** What every emote of an Oxide release hashes to, and its id there; read once. */
    private static final Map<String, String> BUILTIN = readBuiltin();

    public static final EmotePolicy ALLOW_ALL = new EmotePolicy(Mode.ALL, Collections.emptyMap(), true);

    private final Mode mode;
    /** The listed fingerprints, with the label each was listed with (may be empty). */
    private final Map<String, String> allowed;
    private final boolean allowBuiltin;

    public EmotePolicy(Mode mode, Map<String, String> allowed, boolean allowBuiltin)
    {
        this.mode = mode;
        this.allowed = Collections.unmodifiableMap(new LinkedHashMap<>(allowed));
        this.allowBuiltin = allowBuiltin;
    }

    /**
     * A policy from the config's entries: {@code emotes.mode}, {@code emotes.allow-builtin} and the
     * {@code emotes.allowed} list, each entry a fingerprint, optionally followed by a label
     * ({@code "3f2a... wave from the spawn shop"}). Entries that are not fingerprints are skipped
     * and named in `problems`.
     */
    public static EmotePolicy from(String mode, boolean allowBuiltin, Collection<String> entries, Collection<String> problems)
    {
        Mode parsed = Mode.parse(mode);
        if (parsed == null)
        {
            problems.add("emotes.mode \"" + mode + "\" is neither all nor allowlist; using all");
            parsed = Mode.ALL;
        }
        Map<String, String> allowed = new LinkedHashMap<>();
        for (String entry : entries)
        {
            if (entry == null || entry.trim().isEmpty()) continue;
            String[] parts = entry.trim().split("\\s+", 2);
            String hash = parts[0].toLowerCase(Locale.ROOT);
            if (!EmoteHash.looksLikeHash(hash))
            {
                problems.add("emotes.allowed: \"" + entry + "\" does not start with a 64-digit fingerprint");
                continue;
            }
            allowed.put(hash, parts.length > 1 ? parts[1] : "");
        }
        return new EmotePolicy(parsed, allowed, allowBuiltin);
    }

    public Mode mode()
    {
        return mode;
    }

    public boolean allowsBuiltin()
    {
        return allowBuiltin;
    }

    /** The listed fingerprints and their labels, in the config's order. */
    public Map<String, String> allowed()
    {
        return allowed;
    }

    /** Whether an emote whose clip has `hash` is passed on, for a player without {@link OxidePermissions#EMOTES_ANY}. */
    public boolean allows(String hash)
    {
        return mode == Mode.ALL || allowed.containsKey(hash) || (allowBuiltin && BUILTIN.containsKey(hash));
    }

    /** The built-in emote `hash` is, by its id; null for one that is not. */
    public static String builtinId(String hash)
    {
        return BUILTIN.get(hash);
    }

    public static int builtinCount()
    {
        return BUILTIN.size();
    }

    public EmotePolicy withMode(Mode mode)
    {
        return new EmotePolicy(mode, allowed, allowBuiltin);
    }

    public EmotePolicy withAllowed(String hash, String label)
    {
        Map<String, String> next = new LinkedHashMap<>(allowed);
        next.put(hash, label == null ? "" : label);
        return new EmotePolicy(mode, next, allowBuiltin);
    }

    public EmotePolicy without(String hash)
    {
        Map<String, String> next = new LinkedHashMap<>(allowed);
        next.remove(hash);
        return new EmotePolicy(mode, next, allowBuiltin);
    }

    /** The list as the config keeps it: each fingerprint, a space and its label if it has one. */
    public java.util.List<String> configEntries()
    {
        java.util.List<String> entries = new java.util.ArrayList<>(allowed.size());
        for (Map.Entry<String, String> entry : allowed.entrySet())
            entries.add(entry.getValue().isEmpty() ? entry.getKey() : entry.getKey() + " " + entry.getValue());
        return entries;
    }

    /** {@code builtin-emotes.txt}: a fingerprint and an id a line; {@code #} starts a comment. */
    private static Map<String, String> readBuiltin()
    {
        Map<String, String> builtin = new LinkedHashMap<>();
        try (InputStream in = EmotePolicy.class.getResourceAsStream("/builtin-emotes.txt"))
        {
            if (in == null) return builtin;
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null)
            {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\s+", 2);
                if (EmoteHash.looksLikeHash(parts[0]))
                    builtin.putIfAbsent(parts[0].toLowerCase(Locale.ROOT), parts.length > 1 ? parts[1] : "");
            }
        } catch (IOException e) {
            System.err.println("[HydraProtocol] Could not read the built-in emotes: " + e);
        }
        return builtin;
    }
}
