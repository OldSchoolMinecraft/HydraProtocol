package net.oldschoolminecraft.hp.testing;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Compares a test's output with a file recorded from a known-good build, in
 * {@code src/test/resources/golden}. On a difference the output is written to
 * {@code build/golden} beside it, so the two can be compared; copy it over the recording only
 * when the change is meant, since the Oxide client reads the same bytes.
 */
public class Golden
{
    private Golden()
    {
    }

    public static void check(String name, String actual) throws IOException
    {
        String expected = recorded(name);
        if (actual.equals(expected)) return;
        Path out = Paths.get("build", "golden", name);
        Files.createDirectories(out.getParent());
        Files.write(out, actual.getBytes(StandardCharsets.UTF_8));
        if (expected == null) fail("no recording of " + name + "; this run's is in " + out.toAbsolutePath());
        String[] want = expected.split("\n", -1);
        String[] got = actual.split("\n", -1);
        for (int i = 0; i < Math.max(want.length, got.length); i++)
        {
            String w = i < want.length ? want[i] : "<end>";
            String g = i < got.length ? got[i] : "<end>";
            if (!w.equals(g))
                fail(name + " differs at line " + (i + 1) + ":\n  recorded: " + w + "\n  now:      " + g
                        + "\n(this run's is in " + out.toAbsolutePath() + ")");
        }
    }

    private static String recorded(String name) throws IOException
    {
        try (InputStream in = Golden.class.getResourceAsStream("/golden/" + name))
        {
            if (in == null) return null;
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) bytes.write(buffer, 0, n);
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    public static String hex(byte[] bytes)
    {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format("%02x", b & 0xFF));
        return out.toString();
    }
}
