package net.oldschoolminecraft.hp.util;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

import static org.junit.jupiter.api.Assertions.*;

class ServerListClientTest
{
    /** Pings a list that gives this answer, and checks what it was sent. */
    static ServerListClient.Reply ping(int status, String answer) throws Exception
    {
        String json = ServerListClient.describe("play.example.net", 25565, "Café \"1\"", "", "b1.7.3", 3, 20);
        String[] sent = new String[2];
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/ping", exchange -> {
            sent[0] = exchange.getRequestMethod();
            sent[1] = new Scanner(exchange.getRequestBody(), "UTF-8").useDelimiter("\\A").next();
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try
        {
            ServerListClient.Reply reply = ServerListClient.ping("http://127.0.0.1:" + server.getAddress().getPort() + "/ping", json);
            assertEquals("POST", sent[0]);
            assertEquals(json, sent[1]);
            return reply;
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theAnswerSaysWhereTheServerIsListed() throws Exception
    {
        ServerListClient.Reply reply = ping(200, "{\"success\":true,\"address\":\"play.example.net:25565\",\"pingSeconds\":90}");
        assertTrue(reply.listed);
        assertEquals("play.example.net:25565", reply.detail);
        assertEquals(90, reply.pingSeconds);
    }

    @Test
    void aRefusalSaysWhy() throws Exception
    {
        ServerListClient.Reply reply = ping(422, "{\"success\":false,\"message\":\"Could not connect\"}");
        assertFalse(reply.listed);
        assertEquals("Could not connect", reply.detail);
    }

    @Test
    void anAnswerThatIsNotTheListsIsNoListing() throws Exception
    {
        assertEquals("the server list answered with HTTP 502", ping(502, "<html>Bad gateway</html>").detail);
        assertFalse(ping(200, "[]").listed);
        assertFalse(ServerListClient.ping("not a url", "{}").listed);
        assertFalse(ServerListClient.ping("http://127.0.0.1:1/", "{}").listed);
    }
}
