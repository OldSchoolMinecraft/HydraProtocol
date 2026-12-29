package net.oldschoolminecraft.hp.managers;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ServerListManagerTest
{
    @Test
    void theAddressIsTheListsOrTheChannels()
    {
        assertEquals("play.example.net:25566", ServerListManager.addressOf(" play.example.net:25566 ", "hydra.example.net"));
        assertEquals("hydra.example.net", ServerListManager.addressOf("", "hydra.example.net"));
        assertEquals("", ServerListManager.addressOf("", "IP_OR_HOST_HERE"));
        assertEquals("", ServerListManager.addressOf(null, null));
    }

    @Test
    void theNameIsTheListsOrTheServers()
    {
        assertEquals("Listed", ServerListManager.nameOf("Listed", "Server"));
        assertEquals("Server", ServerListManager.nameOf(" ", "Server"));
        assertEquals("", ServerListManager.nameOf("", "Unknown Server"));
    }
}
