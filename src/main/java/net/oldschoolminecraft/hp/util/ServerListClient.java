package net.oldschoolminecraft.hp.util;

import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Sends one ping to the public server list and reads its answer. This blocks: not for the server thread. */
public final class ServerListClient
{
    private static final int TIMEOUT_MILLIS = 10000;
    private static final int MAX_REPLY = 16384;

    /** The list's answer to a ping. */
    public static final class Reply
    {
        public final boolean listed;
        /** The address the server is listed by, or why it is not listed. */
        public final String detail;
        /** How long the list asks to wait before the next ping; 0 if it did not say. */
        public final int pingSeconds;

        public Reply(boolean listed, String detail, int pingSeconds)
        {
            this.listed = listed;
            this.detail = detail;
            this.pingSeconds = pingSeconds;
        }
    }

    private ServerListClient()
    {
    }

    /** What a ping says of the server. */
    @SuppressWarnings("unchecked")
    public static String describe(String address, int port, String name, String description, String version, int online, int max)
    {
        JSONObject ping = new JSONObject();
        ping.put("address", address);
        ping.put("port", port);
        ping.put("name", name);
        ping.put("description", description);
        ping.put("version", version);
        ping.put("online", online);
        ping.put("max", max);
        return ping.toJSONString();
    }

    /** Never throws: a list that can't be reached is an answer too. */
    public static Reply ping(String url, String json)
    {
        HttpURLConnection connection = null;
        try
        {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(TIMEOUT_MILLIS);
            connection.setReadTimeout(TIMEOUT_MILLIS);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("User-Agent", "HydraProtocol");
            connection.setDoOutput(true);
            try (OutputStream out = connection.getOutputStream())
            {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            }

            int status = connection.getResponseCode();
            try (InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream())
            {
                return read(status, in == null ? "" : text(in));
            }
        } catch (IOException | RuntimeException ex) {
            return new Reply(false, "the server list could not be reached (" + ex + ")", 0);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static Reply read(int status, String body)
    {
        try
        {
            JSONObject reply = (JSONObject) new JSONParser().parse(body);
            if (status == 200 && Boolean.TRUE.equals(reply.get("success")))
            {
                Object seconds = reply.get("pingSeconds");
                return new Reply(true, String.valueOf(reply.get("address")), seconds instanceof Number ? ((Number) seconds).intValue() : 0);
            }
            if (reply.get("message") != null) return new Reply(false, reply.get("message").toString(), 0);
        } catch (Exception ignored) {
            // a proxy's error page, or the rate limiter's plain text
        }
        return new Reply(false, "the server list answered with HTTP " + status, 0);
    }

    private static String text(InputStream in) throws IOException
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        int read;
        while (out.size() < MAX_REPLY && (read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
