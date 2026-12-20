package net.oldschoolminecraft.hp.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * An emote's fingerprint: SHA-256, in lower-case hex, of its clip's JSON with the whitespace
 * between tokens taken out (and a byte-order mark at its start), so that the same clip saved with
 * other line endings or indentation has the same one. Whitespace inside strings is kept, and
 * nothing else is changed: two clips that differ in any value, or in the order of their keys, have
 * different fingerprints. The emote's id plays no part; it is only a label the client chose.
 *
 * <p>Run as a program it prints each named file's fingerprint, for an operator to list clips
 * before any player plays them: {@code java -cp HydraProtocol.jar net.oldschoolminecraft.hp.util.EmoteHash wave.json}.
 */
public class EmoteHash
{
    private EmoteHash()
    {
    }

    /** The clip's JSON without whitespace between tokens. */
    public static String canonical(String json)
    {
        StringBuilder out = new StringBuilder(json.length());
        boolean inString = false;
        boolean escaped = false;
        int start = !json.isEmpty() && json.charAt(0) == '﻿' ? 1 : 0;
        for (int i = start; i < json.length(); i++)
        {
            char c = json.charAt(i);
            if (inString)
            {
                out.append(c);
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') continue;
            if (c == '"') inString = true;
            out.append(c);
        }
        return out.toString();
    }

    /** The clip's fingerprint. */
    public static String of(String json)
    {
        try
        {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical(json).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java has SHA-256", e);
        }
    }

    /** Whether `text` reads as a fingerprint: 64 hex digits. */
    public static boolean looksLikeHash(String text)
    {
        if (text.length() != 64) return false;
        for (int i = 0; i < text.length(); i++)
            if (Character.digit(text.charAt(i), 16) < 0) return false;
        return true;
    }

    public static void main(String[] args) throws IOException
    {
        if (args.length == 0)
        {
            System.err.println("usage: EmoteHash <clip.json>...");
            System.exit(2);
        }
        for (String file : args)
        {
            String json = new String(Files.readAllBytes(Paths.get(file)), StandardCharsets.UTF_8);
            System.out.println(of(json) + "  " + file);
        }
    }
}
